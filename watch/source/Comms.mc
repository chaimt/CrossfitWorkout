//
// Comms.mc
//
// The Toybox.Communications adapter (REQ-SY01/SY04/SY05/SY13). Everything
// protocol-related is in Proto / Inbox / Outbox; this class only moves
// Dictionaries over the link:
//
//   * registerForPhoneAppMessages() in onStart, so every message waiting
//     in the mailbox is delivered when the app opens (REQ-SY05);
//   * process each inbox message on a later timer tick, with plan sizing
//     and admission on separate ticks to bound work per callback;
//   * control messages (acks, hello, sync.ack) go first and bypass the
//     data queue; one transmit is in flight at a time;
//   * data messages come from the Outbox one at a time; SDK onComplete is
//     NOT delivery - only the phone's ack removes an entry;
//   * the same timer pumps retry checks every 5 s when the inbox is idle.
//
import Toybox.Communications;
import Toybox.Lang;
import Toybox.System;
import Toybox.Time;
import Toybox.Timer;

class PhoneLink {

    const PUMP_MS = 5000;
    const RECEIVE_MS = 100;
    const MAX_INCOMING = 4;
    const HELLO_ATTEMPTS = 3;

    private var _kv as Kv;
    private var _control as Array<Dictionary> = [] as Array<Dictionary>;
    private var _incoming as Array<Dictionary> = [] as Array<Dictionary>;
    private var _incomingPlanBytes as Number? = null;
    private var _syncPending as Boolean = false;
    private var _helloPending as Boolean = false;
    private var _helloAttempts as Number = 0;
    private var _helloNext as Number = 0;
    private var _busy as Boolean = false;
    private var _timer as Timer.Timer? = null;
    var lastError as String? = null;
    private var _connection as LinkState;
    var onInbox as Method? = null;

    function initialize(kv as Kv) {
        _kv = kv;
        _connection = new LinkState(kv);
    }

    function start() as Void {
        if (!(Toybox has :Communications)) {
            return;
        }
        _timer = new Timer.Timer();
        Communications.registerForPhoneAppMessages(method(:onPhoneMessage));
        _requestHello();
        _arm(RECEIVE_MS);
    }

    function stop() as Void {
        if (_timer != null) {
            (_timer as Timer.Timer).stop();
            _timer = null;
        }
        _incoming = [] as Array<Dictionary>;
        _incomingPlanBytes = null;
    }

    function _nowSec() as Number {
        return Time.now().value();
    }

    //! Build the newest inventory only when it is ready to send.
    function _requestHello() as Void {
        _helloPending = true;
        _helloAttempts = 0;
        _helloNext = 0;
    }

    //! REQ-SY13: disconnection suspends sending; queued messages wait for the
    //! next pump tick after the phone reconnects instead of failing transmits.
    function _linkUp() as Boolean {
        var connected = _phoneConnected();
        if (_connection.update(connected, _nowSec())) {
            _requestHello();
        }
        if (connected) {
            return true;
        }
        lastError = "Phone not connected";
        return false;
    }

    function _phoneConnected() as Boolean {
        return System.getDeviceSettings().phoneConnected;
    }

    //! Explicit "Sync now" from the home screen.
    function syncNow() as Void {
        _syncPending = true;
        if (_incoming.size() == 0) {
            _arm(RECEIVE_MS);
        }
    }

    //! A new result / session was queued: drain now (REQ-WO02).
    function kick() as Void {
        Outbox.startDrain(_kv, _nowSec(), true);
        pump();
    }

    function onPhoneMessage(msg as Communications.PhoneAppMessage) as Void {
        enqueueIncoming(msg.data);
    }

    //! Registration can deliver a backlog synchronously in onStart. The
    //! callback only queues messages. Excess entries stay unacknowledged.
    function enqueueIncoming(data) as Void {
        if (!(data instanceof Dictionary) || _incoming.size() >= MAX_INCOMING) {
            return;
        }
        _incoming.add(data);
        if (_incoming.size() == 1) {
            _arm(RECEIVE_MS);
        }
    }

    function _arm(delay as Number) as Void {
        var timer = _timer;
        if (timer != null) {
            timer.stop();
            timer.start(method(:onTimer), delay, false);
        }
    }

    function onTimer() as Void {
        if (_incoming.size() == 0) {
            if (_syncPending) {
                _syncPending = false;
                Outbox.startManualDrain(_kv, _nowSec());
                _requestHello();
            }
            _arm(PUMP_MS);
            pump();
            return;
        }
        var msg = _incoming[0];
        // Separate the two expensive stages even for a single plan.
        if (_incomingPlanBytes == null && U.eq(U.str(msg, "t"), "plan.put")) {
            try {
                _incomingPlanBytes = Proto.planMessageBytes(msg);
                _arm(RECEIVE_MS);
                return;
            } catch (e) {
                _finishIncoming();
                lastError = "Invalid plan message";
                return;
            }
        }
        var bytes = _incomingPlanBytes;
        _finishIncoming();
        _handleIncoming(msg, bytes);
    }

    function _finishIncoming() as Void {
        _incoming = _incoming.slice(1, null);
        _incomingPlanBytes = null;
        _arm(_incoming.size() == 0 && !_syncPending ? PUMP_MS : RECEIVE_MS);
    }

    function _handleIncoming(msg as Dictionary, bytes as Number?) as Void {
        var free = bytes != null ? Budget.free(_kv) : 0;
        var res = Proto.handleMeasured(_kv, msg, _nowSec(), free, bytes);
        var out = res["out"] as Array;
        for (var i = 0; i < out.size(); i++) {
            _control.add(out[i] as Dictionary);
        }
        if (res["hello"] as Boolean) {
            _requestHello();
        }
        if ((res["inbox"] as Boolean) && onInbox != null) {
            (onInbox as Method).invoke();
        }
        if (_control.size() > 0 || (res["drain"] as Boolean)) {
            pump();
        }
    }

    //! Sends the next control message, else the next due data message.
    function pump() as Void {
        if (_busy || !_linkUp()) {
            return;
        }
        if (_control.size() > 0) {
            var msg = _control[0];
            _control = _control.slice(1, null);
            _transmit(msg, null);
            return;
        }
        var t = _nowSec();
        if (_helloPending && t >= _helloNext) {
            _helloPending = false;
            _helloAttempts += 1;
            _transmit(Proto.hello(_kv, t, Budget.free(_kv)), null);
            return;
        }
        var e = Outbox.next(_kv, t);
        if (e == null) {
            return;
        }
        var msg = Proto.dataMessage(_kv, e);
        if (msg == null) {
            // The object is gone; drop the entry instead of retrying forever.
            Outbox.onAck(_kv, e[OB_MID] as String, "ok");
            return;
        }
        Outbox.markSent(_kv, e[OB_MID] as String, t);
        _transmit(msg, e[OB_MID] as String);
    }

    function _transmit(msg as Dictionary, dataMid as String?) as Void {
        _busy = true;
        var hello = U.eq(U.str(msg, "t"), "hello");
        try {
            Communications.transmit(msg, null, new TxListener(self, dataMid, hello));
        } catch (e) {
            onSent(dataMid, hello, false);
        }
    }

    //! Transmit finished (success = handed to the phone, not delivered).
    function onSent(dataMid as String?, hello as Boolean, ok as Boolean) as Void {
        _busy = false;
        if (!ok) {
            lastError = "Phone not reachable";
            if (dataMid != null) {
                Outbox.transmitFailed(_kv, dataMid, _nowSec());
            }
            if (hello && !_helloPending && _helloAttempts < HELLO_ATTEMPTS) {
                _helloPending = true;
                _helloNext = _nowSec() + PUMP_MS / 1000;
            }
        } else {
            lastError = null;
        }
        if (_control.size() > 0 || ok) {
            pump();
        }
    }
}

class TxListener extends Communications.ConnectionListener {

    private var _link as PhoneLink;
    private var _mid as String?;
    private var _hello as Boolean;

    function initialize(link as PhoneLink, mid as String?, hello as Boolean) {
        ConnectionListener.initialize();
        _link = link;
        _mid = mid;
        _hello = hello;
    }

    function onComplete() as Void {
        _link.onSent(_mid, _hello, true);
    }

    function onError() as Void {
        _link.onSent(_mid, _hello, false);
    }
}

//! Connection transitions are tracked separately so retry restart is testable.
class LinkState {
    private var _kv as Kv;
    private var _connected as Boolean = false;

    function initialize(kv as Kv) {
        _kv = kv;
    }

    function update(connected as Boolean, nowSec as Number) as Boolean {
        var reconnected = connected && !_connected;
        _connected = connected;
        if (reconnected) {
            Outbox.startDrain(_kv, nowSec, false);
        }
        return reconnected;
    }
}
