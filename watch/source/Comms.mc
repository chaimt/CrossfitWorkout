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

    private var _kv as Kv;
    private var _control as Array<Dictionary> = [] as Array<Dictionary>;
    private var _incoming as Array<Dictionary> = [] as Array<Dictionary>;
    private var _incomingPlanBytes as Number? = null;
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
        _arm(PUMP_MS);
        Communications.registerForPhoneAppMessages(method(:onPhoneMessage));
        sendHello();
        Outbox.startDrain(_kv, _nowSec(), false);
        pump();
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

    //! hello at app start and after sync.req (docs/protocol.md 3.2).
    function sendHello() as Void {
        // Only the newest inventory matters; don't let hellos pile up while offline.
        var kept = [] as Array<Dictionary>;
        for (var i = 0; i < _control.size(); i++) {
            if (!U.eq(U.str(_control[i], "t"), "hello")) {
                kept.add(_control[i]);
            }
        }
        _control = kept;
        _control.add(Proto.hello(_kv, _nowSec(), Budget.free(_kv)));
        _flush();
    }

    //! REQ-SY13: disconnection suspends sending; queued messages wait for the
    //! next pump tick after the phone reconnects instead of failing transmits.
    function _linkUp() as Boolean {
        var connected = System.getDeviceSettings().phoneConnected;
        if (_connection.update(connected, _nowSec())) {
            _control.add(Proto.hello(_kv, _nowSec(), Budget.free(_kv)));
        }
        if (connected) {
            return true;
        }
        lastError = "Phone not connected";
        return false;
    }

    //! Explicit "Sync now" from the home screen.
    function syncNow() as Void {
        var t = _nowSec();
        Outbox.unblockAll(_kv, t);
        Outbox.startDrain(_kv, t, true);
        sendHello();
        pump();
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
        _arm(_incoming.size() == 0 ? PUMP_MS : RECEIVE_MS);
    }

    function _handleIncoming(msg as Dictionary, bytes as Number?) as Void {
        var free = bytes != null ? Budget.free(_kv) : 0;
        var res = Proto.handleMeasured(_kv, msg, _nowSec(), free, bytes);
        var out = res["out"] as Array;
        for (var i = 0; i < out.size(); i++) {
            _control.add(out[i] as Dictionary);
        }
        if (res["hello"] as Boolean) {
            _control.add(Proto.hello(_kv, _nowSec(), Budget.free(_kv)));
        }
        if ((res["inbox"] as Boolean) && onInbox != null) {
            (onInbox as Method).invoke();
        }
        _flush();
        if (res["drain"] as Boolean) {
            pump();
        }
    }

    //! Sends the next control message, else the next due data message.
    function pump() as Void {
        if (_busy || !_linkUp()) {
            return;
        }
        if (_control.size() > 0) {
            _flush();
            return;
        }
        var t = _nowSec();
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

    function _flush() as Void {
        if (_busy || _control.size() == 0 || !_linkUp()) {
            return;
        }
        var msg = _control[0];
        _control = _control.slice(1, null);
        _transmit(msg, null);
    }

    function _transmit(msg as Dictionary, dataMid as String?) as Void {
        _busy = true;
        try {
            Communications.transmit(msg, null, new TxListener(self, dataMid));
        } catch (e) {
            onSent(dataMid, false);
        }
    }

    //! Transmit finished (success = handed to the phone, not delivered).
    function onSent(dataMid as String?, ok as Boolean) as Void {
        _busy = false;
        if (!ok) {
            lastError = "Phone not reachable";
            if (dataMid != null) {
                Outbox.transmitFailed(_kv, dataMid, _nowSec());
            }
        } else {
            lastError = null;
        }
        if (_control.size() > 0) {
            _flush();
        } else if (ok) {
            pump();
        }
    }
}

class TxListener extends Communications.ConnectionListener {

    private var _link as PhoneLink;
    private var _mid as String?;

    function initialize(link as PhoneLink, mid as String?) {
        ConnectionListener.initialize();
        _link = link;
        _mid = mid;
    }

    function onComplete() as Void {
        _link.onSent(_mid, true);
    }

    function onError() as Void {
        _link.onSent(_mid, false);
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
