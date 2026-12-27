//
// CoachApp.mc
//
// Application entry point for WOD Coach - the watch half of CrossfitWorkout
// (REQUIREMENTS.md section 6). "Phone thinks, watch executes" (D2): plans
// arrive pre-compiled from WOD Capture; the watch validates, runs, records
// and reports results back.
//
// onStart: recover any session that did not finish (REQ-WO06), register
// for phone messages and send hello (REQ-SY05). onStop: a session that is
// still open is checkpointed, its FIT saved and finalized as interrupted
// (REQ-WN07) - never left only in memory.
//
import Toybox.Application;
import Toybox.Lang;
import Toybox.WatchUi;

class CoachApp extends Application.AppBase {

    var kv as Kv = new Kv();
    var link as PhoneLink? = null;
    var session as Session? = null;
    //! Set when onStart recovered an interrupted session (shown on Home).
    var recovered as Dictionary? = null;
    //! Launch failure message: shown on the error screen instead of an IQ crash (REQ-WO05).
    var launchError as String? = null;
    private var _home as HomeMenu? = null;

    function initialize() {
        AppBase.initialize();
    }

    static function instance() as CoachApp {
        return Application.getApp() as CoachApp;
    }

    function onStart(state as Dictionary?) as Void {
        Settings.setStore(kv);
        try {
            recovered = Recovery.run(kv, "unknown");
        } catch (e) {
            // A poisoned checkpoint must never block the app: drop it and start clean.
            _dropCheckpoint();
            launchError = "Recovery: " + _err(e);
        }
        try {
            var l = new PhoneLink(kv);
            l.onInbox = method(:onInboxChanged);
            link = l;
            l.start();
        } catch (e) {
            link = null;
            var msg = "Phone link: " + _err(e);
            launchError = launchError == null ? msg : (launchError as String) + "; " + msg;
        }
    }

    function onStop(state as Dictionary?) as Void {
        var s = session;
        if (s != null) {
            s.onAppStop();
            session = null;
        }
        if (link != null) {
            (link as PhoneLink).stop();
        }
    }

    function getInitialView() as [WatchUi.Views] or [WatchUi.Views, WatchUi.InputDelegates] {
        // If anything on the menu path throws (e.g. stored data an older
        // build stranded), show the message instead of an IQ crash so the
        // owner can report it (REQ-WO05).
        if (launchError == null) {
            try {
                var home = new HomeMenu();
                _home = home;
                return [home, new HomeDelegate(home)];
            } catch (e) {
                launchError = "Menu: " + _err(e);
            }
        }
        var err = new WatchUi.Menu2({:title => "WOD Coach"});
        err.addItem(new WatchUi.MenuItem("Startup failed", null, :err, null));
        var msg = launchError == null ? "unknown" : launchError;
        err.addItem(new WatchUi.MenuItem(msg.substring(0, msg.length() < 60 ? msg.length() : 60), null, :err, null));
        if (msg.length() > 60) {
            var tail = msg.substring(60, msg.length());
            err.addItem(new WatchUi.MenuItem(tail.substring(0, tail.length() < 60 ? tail.length() : 60), null, :err, null));
        }
        err.addItem(new WatchUi.MenuItem("Select: clear data", null, :wipe, null));
        return [err, new LaunchErrorDelegate(err, self)];
    }

    //! Best-effort drop of a poisoned checkpoint + snapshot.
    function _dropCheckpoint() as Void {
        try {
            Checkpoint.clear(kv);
            kv.del("snap");
        } catch (ignored) {
        }
    }

    //! Best-effort message from anything throwable.
    function _err(e) as String {
        try {
            var m = e.getErrorMessage();
            return m == null ? "error" : m;
        } catch (ignored) {
            return "error";
        }
    }

    //! Clears every stored key so a poisoned store can never block launch.
    function wipeAll() as Void {
        for (var i = 0; i < WIPE_KEYS.size(); i++) {
            try {
                kv.del(WIPE_KEYS[i]);
            } catch (ignored) {
            }
        }
        launchError = null;
        recovered = null;
    }

    const WIPE_KEYS = ["ix", "tb", "gen", "hx", "ob", "obd", "prof", "ovr", "ck0", "ck1", "ckp",
        "snap", "weights"] as Array<String>;

    //! Plans changed (plan.put / plan.del applied): refresh menus.
    function onInboxChanged() as Void {
        if (_home != null) {
            (_home as HomeMenu).refresh();
        }
        WatchUi.requestUpdate();
    }

    //! A finalized result was queued: retry delivery now (REQ-WO02).
    function onResultQueued() as Void {
        if (link != null) {
            (link as PhoneLink).kick();
        }
    }

    function onSessionClosed() as Void {
        session = null;
        if (link != null) {
            (link as PhoneLink).kick();
        }
        onInboxChanged();
    }
}

//! Delegate for the launch-error screen: selecting "clear data" wipes the
//! stored keys and rebuilds the home menu (REQ-WO05).
class LaunchErrorDelegate extends WatchUi.Menu2InputDelegate {
    private var _menu as WatchUi.Menu2;
    private var _app as CoachApp;

    function initialize(menu as WatchUi.Menu2, app as CoachApp) {
        Menu2InputDelegate.initialize();
        _menu = menu;
        _app = app;
    }

    function onSelect(item as WatchUi.MenuItem) as Void {
        if (item.getId() == :wipe) {
            _app.wipeAll();
            try {
                var home = new HomeMenu();
                WatchUi.switchToView(home, new HomeDelegate(home), WatchUi.SLIDE_IMMEDIATE);
            } catch (e) {
                item.setSubLabel("Still failing");
                WatchUi.requestUpdate();
            }
        }
    }
}
