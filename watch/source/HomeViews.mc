//
// HomeViews.mc
//
// Home (Today / Future / History / Settings / Sync, REQ-WN01), the future
// list, the workout preview with its part list, Run all and Delete
// (REQ-WN02/WN04), and the part screen with Start and the pre-start timer
// edits (REQ-WN03, WOD Timer's setup-menu + ValuePicker pattern).
// BACK on Home exits the app.
//
import Toybox.Lang;
import Toybox.Graphics;
import Toybox.WatchUi;

class HomeMenu extends WatchUi.Menu2 {

    function initialize() {
        Menu2.initialize({:title => "WOD Coach"});
        var app = CoachApp.instance();
        if (app.recovered != null) {
            addItem(new WatchUi.IconMenuItem("Recovered", "Interrupted - saved", :recovered, new HomeMenuIcon(Rez.Drawables.MenuRecovered), null));
        }
        addItem(new WatchUi.IconMenuItem("Today", _today(), :today, new HomeMenuIcon(Rez.Drawables.MenuToday), null));
        addItem(new WatchUi.IconMenuItem("Future", _future(), :future, new HomeMenuIcon(Rez.Drawables.MenuFuture), null));
        addItem(new WatchUi.IconMenuItem("History", _history(), :history, new HomeMenuIcon(Rez.Drawables.MenuHistory), null));
        addItem(new WatchUi.IconMenuItem("Settings", null, :settings, new HomeMenuIcon(Rez.Drawables.MenuSettings), null));
        addItem(new WatchUi.IconMenuItem("Sync now", _sync(), :sync, new HomeMenuIcon(Rez.Drawables.MenuSync), null));
    }

    function refresh() as Void {
        _setSub(:today, _today());
        _setSub(:future, _future());
        _setSub(:history, _history());
        _setSub(:sync, _sync());
        WatchUi.requestUpdate();
    }

    function _setSub(id as Symbol, text as String) as Void {
        var i = findItemById(id);
        if (i >= 0) {
            var item = getItem(i);
            if (item != null) {
                item.setSubLabel(text);
            }
        }
    }

    function _today() as String {
        var row = Inbox.todayRow(CoachApp.instance().kv, Fmt.today());
        if (row == null) {
            return "No workout";
        }
        var t = row[IX_TITLE];
        return t instanceof String ? t : "Workout";
    }

    function _future() as String {
        var n = Inbox.futureRows(CoachApp.instance().kv, Fmt.today()).size();
        return n == 0 ? "None scheduled" : n.format("%d") + " upcoming";
    }

    function _history() as String {
        var kv = CoachApp.instance().kv;
        var n = History.rows(kv).size();
        var unsent = History.unsent(kv);
        if (n == 0) {
            return "No results yet";
        }
        return n.format("%d") + " saved" + (unsent > 0 ? ", " + unsent.format("%d") + " unsent" : "");
    }

    function _sync() as String {
        var app = CoachApp.instance();
        var n = Outbox.pendingCount(app.kv);
        if (n == 0) {
            return "All sent";
        }
        return n.format("%d") + " pending";
    }
}

class HomeDelegate extends WatchUi.Menu2InputDelegate {

    private var _menu as HomeMenu;

    function initialize(menu as HomeMenu) {
        Menu2InputDelegate.initialize();
        _menu = menu;
    }

    function onSelect(item as WatchUi.MenuItem) as Void {
        var id = item.getId();
        var app = CoachApp.instance();
        if (id == :today) {
            var row = Inbox.todayRow(app.kv, Fmt.today());
            if (row != null) {
                PlanMenu.open(row[IX_ID] as String);
            }
        } else if (id == :future) {
            var f = new FutureMenu();
            WatchUi.pushView(f, new FutureDelegate(), WatchUi.SLIDE_LEFT);
        } else if (id == :history) {
            var h = new HistoryMenu();
            WatchUi.pushView(h, new HistoryDelegate(), WatchUi.SLIDE_LEFT);
        } else if (id == :settings) {
            WatchUi.pushView(new SettingsMenu(), new SettingsDelegate(), WatchUi.SLIDE_LEFT);
        } else if (id == :sync) {
            requestSync(item);
        } else if (id == :recovered) {
            _recovered();
        }
    }

    static function requestSync(item as WatchUi.MenuItem) as Void {
        var link = CoachApp.instance().link;
        if (link != null) { link.syncNow(); }
        item.setSubLabel(link == null ? "Phone unavailable" : "Sync requested");
        WatchUi.requestUpdate();
    }

    //! REQ-WO06: offer View result or Start new attempt after recovery.
    function _recovered() as Void {
        var app = CoachApp.instance();
        var info = app.recovered as Dictionary;
        var menu = new WatchUi.Menu2({:title => "Recovered"});
        menu.addItem(new WatchUi.MenuItem("View result", info["title"] as String, :view, null));
        menu.addItem(new WatchUi.MenuItem("Start new attempt", null, :restart, null));
        menu.addItem(new WatchUi.MenuItem("Dismiss", null, :dismiss, null));
        WatchUi.pushView(menu, new RecoveredDelegate(info), WatchUi.SLIDE_LEFT);
    }

    function onBack() as Void {
        WatchUi.popView(WatchUi.SLIDE_RIGHT);
    }
}

class RecoveredDelegate extends WatchUi.Menu2InputDelegate {

    private var _info as Dictionary;

    function initialize(info as Dictionary) {
        Menu2InputDelegate.initialize();
        _info = info;
    }

    function onSelect(item as WatchUi.MenuItem) as Void {
        var id = item.getId();
        var app = CoachApp.instance();
        if (id == :view) {
            var rid = _info["rid"] as String;
            HistoryDetail.open(rid.length() > 0 ? rid : _info["sid"] as String);
            return;
        }
        if (id == :restart) {
            var kv = app.kv;
            var sum = History.object(kv, _info["sid"] as String);
            var planId = U.str(sum, "pl");
            app.recovered = null;
            if (planId != null && Inbox.plan(kv, planId) != null) {
                WatchUi.popView(WatchUi.SLIDE_IMMEDIATE);
                PlanMenu.openRestart(planId, _info["sid"] as String);
            } else {
                CoachUi.showMessage("Plan gone", ["The plan is no longer", "on the watch."]);
            }
            return;
        }
        app.recovered = null;
        WatchUi.popView(WatchUi.SLIDE_RIGHT);
    }
}

class FutureDelegate extends WatchUi.Menu2InputDelegate {

    function initialize() {
        Menu2InputDelegate.initialize();
    }

    function onSelect(item as WatchUi.MenuItem) as Void {
        var id = item.getId();
        if (id instanceof String) {
            PlanMenu.open(id);
        }
    }
}

//! Future plans, earliest date first (REQ-WN01). Opens the same preview.
class FutureMenu extends WatchUi.Menu2 {

    function initialize() {
        Menu2.initialize({:title => "Future"});
        var rows = Inbox.futureRows(CoachApp.instance().kv, Fmt.today());
        for (var i = 0; i < rows.size(); i++) {
            var r = rows[i] as Array;
            var n = r[IX_PARTS] as Number;
            addItem(new WatchUi.MenuItem(r[IX_TITLE] as String,
                (r[IX_DATE] as String) + " - " + n.format("%d") + (n == 1 ? " part" : " parts"),
                r[IX_ID] as String, null));
        }
        if (rows.size() == 0) {
            addItem(new WatchUi.MenuItem("No future workouts", "Send one from the phone", :none, null));
        }
    }
}

//! Workout preview: parts, Run all, Delete (REQ-WN02/WN04).
class PlanMenu extends WatchUi.Menu2 {

    var planId as String;
    var plan as Dictionary;
    //! Pre-start edits per part index, shared with PartMenu (REQ-WN03).
    var edits as Dictionary = {};
    var restartOf as String? = null;

    static function open(id as String) as Void {
        var plan = Inbox.plan(CoachApp.instance().kv, id);
        if (plan == null) {
            return;
        }
        var m = new PlanMenu(id, plan);
        WatchUi.pushView(m, new PlanDelegate(m), WatchUi.SLIDE_LEFT);
    }

    //! Restart after an interruption: new session linked by rso (REQ-WN07).
    static function openRestart(id as String, previousSession as String) as Void {
        var plan = Inbox.plan(CoachApp.instance().kv, id);
        if (plan == null) {
            return;
        }
        var m = new PlanMenu(id, plan);
        m.restartOf = previousSession;
        WatchUi.pushView(m, new PlanDelegate(m), WatchUi.SLIDE_LEFT);
    }

    function initialize(id as String, p as Dictionary) {
        planId = id;
        plan = p;
        var title = U.str(p, "ti");
        Menu2.initialize({:title => title == null ? "Workout" : title});
        var parts = p["p"] as Array;
        addItem(new WatchUi.IconMenuItem("Run all", parts.size().format("%d") + " parts - "
            + U.str(p, "date") + " " + U.str(p, "tz"), :all, new HomeMenuIcon(Rez.Drawables.MenuPlay), null));
        if (Weights.available(parts)) {
            addItem(new WatchUi.MenuItem("Weights", "Review before Run all", :weights, null));
        }
        for (var i = 0; i < parts.size(); i++) {
            var part = parts[i] as Dictionary;
            addItem(new WatchUi.IconMenuItem(U.str(part, "l") + " - " + U.str(part, "n"), _modeLabel(part), i, new HomeMenuIcon(iconFor(part)), null));
        }
        addItem(new WatchUi.IconMenuItem("Delete plan", null, :delete, new HomeMenuIcon(Rez.Drawables.MenuDelete), null));
    }

    //! Modes and scoring are already on the wire; no label/text parsing is needed.
    static function iconFor(part as Dictionary) as ResourceId {
        if (PlanCodec.isStrength(U.str(part, "mode"))) {
            return Rez.Drawables.MenuWorkouts;
        }
        if (U.eq(U.str(part, "mode"), "manual")) {
            return U.eq(U.str(U.dict(part, "sc"), "ty"), "none")
                ? Rez.Drawables.MenuWarmup : Rez.Drawables.MenuManual;
        }
        return Rez.Drawables.MenuTimer;
    }

    static function _modeLabel(part as Dictionary) as String {
        if (U.flag(part, "fb", false)) {
            return "Manual timer";
        }
        var m = U.str(part, "mode");
        return m == null ? "" : m;
    }

    function allIndices() as Array<Number> {
        var parts = plan["p"] as Array;
        var out = [] as Array<Number>;
        for (var i = 0; i < parts.size(); i++) {
            out.add(i);
        }
        return out;
    }
}

class PlanDelegate extends WatchUi.Menu2InputDelegate {

    private var _menu as PlanMenu;
    private var _deleteArmed as Boolean = false;

    function initialize(menu as PlanMenu) {
        Menu2InputDelegate.initialize();
        _menu = menu;
    }

    function onSelect(item as WatchUi.MenuItem) as Void {
        var id = item.getId();
        if (id == :all) {
            CoachUi.start(_menu.plan, _menu.allIndices(), _menu.edits, _menu.restartOf);
        } else if (id == :weights) {
            WeightMenu.open(_menu.plan, _menu.plan["p"] as Array);
        } else if (id == :delete) {
            // Destructive: second press confirms (REQ-WN06).
            if (!_deleteArmed) {
                _deleteArmed = true;
                item.setSubLabel("Press again to delete");
                WatchUi.requestUpdate();
                return;
            }
            if (!Inbox.deleteLocal(CoachApp.instance().kv, _menu.planId)) {
                item.setSubLabel("Storage error - retry");
                WatchUi.requestUpdate();
                return;
            }
            CoachApp.instance().onInboxChanged();
            WatchUi.popView(WatchUi.SLIDE_RIGHT);
        } else if (id instanceof Number) {
            var pm = new PartMenu(_menu, id);
            WatchUi.pushView(pm, new PartDelegate(pm), WatchUi.SLIDE_LEFT);
        }
    }
}

//! One part: Start, editable timer fields, and its display lines.
class PartMenu extends WatchUi.Menu2 {

    var owner as PlanMenu;
    var index as Number;
    var part as Dictionary;
    var fields as Array<FieldSpec>;

    //! Saved start-station index in `planMenu` run edits (0 = first).
    static function savedStart(planMenu as PlanMenu, i as Number, p as Dictionary) as Number {
        return _savedStart(planMenu, i, p);
    }

    static function _savedStart(planMenu as PlanMenu, i as Number, p as Dictionary) as Number {
        var e = planMenu.edits.get(i);
        if (!(e instanceof Dictionary) || !e.hasKey("mv0")) {
            return 0;
        }
        var mv = U.arr(p, "mv");
        var size = mv == null ? 0 : mv.size();
        var v = U.asNum(e.get("mv0"));
        if (v == null || v < 0 || v >= size) {
            return 0;
        }
        return v;
    }

    //! Short name of station `idx` (0 = first, the default).
    static function _startName(p as Dictionary, idx as Number) as String {
        var mv = U.arr(p, "mv");
        if (mv == null || idx <= 0 || idx >= mv.size()) {
            return "1st";
        }
        return (idx + 1).format("%d") + ": " + U.head(mv[idx] as String, 14);
    }

    function initialize(planMenu as PlanMenu, i as Number) {
        owner = planMenu;
        index = i;
        part = (planMenu.plan["p"] as Array)[i] as Dictionary;
        Menu2.initialize({:title => U.str(part, "l") + " - " + U.str(part, "n")});
        addItem(new WatchUi.IconMenuItem("Start", "START to begin", :start, new HomeMenuIcon(Rez.Drawables.MenuPlay), null));
        if (U.flag(part, "fb", false)) {
            // REQ-DM18 label for reviewed fallbacks.
            addItem(new WatchUi.IconMenuItem("Manual timer", "no automatic movement/interrupt/rest cues", :none, new HomeMenuIcon(PlanMenu.iconFor(part)), null));
        }
        if (Weights.available([part])) {
            addItem(new WatchUi.MenuItem("Weights", "Review before Start", :weights, null));
        }
        fields = Edits.fields(part);
        if (U.eq(U.str(part, "trk"), "mv") && U.arr(part, "mv") != null
                && (U.arr(part, "mv") as Array).size() > 1
                && U.eq(U.str(part, "mode"), "for_time")) {
            // Busy gym: pick the station to start on and loop around
            // (REQ-WM09, owner request 2026-11-29); the athlete's LAP order
            // loops from there while the clock keeps running.
            var startIdx = _savedStart(planMenu, i, part);
            addItem(new WatchUi.IconMenuItem("Start at", _startName(part, startIdx), :startAt,
                new HomeMenuIcon(Rez.Drawables.MenuSettings), null));
        }
        var e = planMenu.edits.get(i);
        for (var f = 0; f < fields.size(); f++) {
            var spec = fields[f];
            if (e instanceof Dictionary && e.hasKey(spec.key)) {
                spec.value = e[spec.key] as Number;
            }
            addItem(new WatchUi.IconMenuItem(spec.label, spec.format(spec.value), f, new HomeMenuIcon(Rez.Drawables.MenuSettings), null));
        }
        var ln = U.arr(part, "ln");
        if (ln != null) {
            for (var l = 0; l < ln.size(); l++) {
                addItem(new WatchUi.MenuItem(ln[l] as String, null, :none, null));
            }
        }
    }

    //! Stores an edited field for this run only.
    function setField(f as Number, value as Number) as Void {
        var spec = fields[f];
        spec.value = value;
        var e = owner.edits.get(index);
        var d = e instanceof Dictionary ? e : {};
        d.put(spec.key, value);
        owner.edits.put(index, d);
        var i = findItemById(f);
        if (i >= 0) {
            var item = getItem(i);
            if (item != null) {
                item.setSubLabel(spec.format(value));
            }
        }
        WatchUi.requestUpdate();
    }

    //! Stores the chosen start station for a movement-mode part (REQ-WM09
    //! `edt.mv0`, owner request 2026-11-29); 0 clears back to the first one.
    //! Returns the short name shown in the row.
    function setStartMove(idx as Number) as String {
        var mv = U.arr(part, "mv");
        var n = mv == null ? 0 : mv.size();
        if (n == 0) {
            return "";
        }
        var e = owner.edits.get(index);
        var d = e instanceof Dictionary ? e : {};
        if (idx <= 0) {
            if (d.hasKey("mv0")) {
                var c = U.copyDict(d);
                c.remove("mv0");
                d = c;
            }
        } else {
            d.put("mv0", idx);
        }
        owner.edits.put(index, d);
        var i = findItemById(:startAt);
        if (i >= 0) {
            var item = getItem(i);
            if (item != null) {
                item.setSubLabel(startName(idx));
            }
        }
        WatchUi.requestUpdate();
        return startName(idx);
    }

    //! Short name of station `idx` (0 = first, the default).
    function startName(idx as Number) as String {
        return PartMenu._startName(part, idx);
    }

    //! Saved start-station index in this run's edits (0 = first).
    function startMove() as Number {
        var e = owner.edits.get(index);
        if (!(e instanceof Dictionary) || !e.hasKey("mv0")) {
            return 0;
        }
        var v = U.asNum(e.get("mv0"));
        var n = U.arr(part, "mv");
        var size = n == null ? 0 : n.size();
        if (v == null || v < 0 || v >= size) {
            return 0;
        }
        return v;
    }
}

class PartDelegate extends WatchUi.Menu2InputDelegate {

    private var _menu as PartMenu;
    private var _field as Number = -1;

    function initialize(menu as PartMenu) {
        Menu2InputDelegate.initialize();
        _menu = menu;
    }

    function onSelect(item as WatchUi.MenuItem) as Void {
        var id = item.getId();
        if (id == :start) {
            CoachUi.start(_menu.owner.plan, [_menu.index] as Array<Number>, _menu.owner.edits,
                _menu.owner.restartOf);
        } else if (id == :weights) {
            WeightMenu.open(_menu.owner.plan, [_menu.part]);
        } else if (id == :startAt) {
            StartStation.open(_menu);
        } else if (id instanceof Number) {
            _field = id;
            var spec = _menu.fields[id];
            var kind = spec.kind == KIND_COUNT ? PK_COUNT : PK_TIME;
            var ps = new PickerSpec(spec.label, kind, spec.min, spec.max, spec.step, spec.step * 4, 0, "");
            if (spec.kind == KIND_CAP) {
                ps.zeroText = "None";
            }
            NumPicker.open(ps, spec.value, method(:onValue));
        }
    }

    function onValue(value as Number) as Void {
        if (_field >= 0) {
            _menu.setField(_field, value);
        }
    }
}

//! Station picker for a movement-mode For Time part (REQ-WM09, owner request
//! 2026-11-29): start mid-list when equipment is busy; LAP order loops from
//! the chosen station while the clock keeps running.
class StartStationMenu extends WatchUi.Menu2 {

    var target as PartMenu;

    function initialize(menu as PartMenu) {
        target = menu;
        Menu2.initialize({:title => "Start at"});
        var mv = U.arr(menu.part, "mv");
        var n = mv == null ? 0 : mv.size();
        for (var i = 0; i < n; i++) {
            var line = (i + 1).format("%d") + ": " + (mv[i] as String);
            addItem(new WatchUi.MenuItem(line, i == 0 ? "default" : null, i, null));
        }
    }
}

class StartStationDelegate extends WatchUi.Menu2InputDelegate {

    private var _menu as StartStationMenu;

    function initialize(menu as StartStationMenu) {
        Menu2InputDelegate.initialize();
        _menu = menu;
    }

    function onSelect(item as WatchUi.MenuItem) as Void {
        var id = item.getId();
        if (id instanceof Number) {
            _menu.target.setStartMove(id);
            WatchUi.popView(WatchUi.SLIDE_RIGHT);
        }
    }
}

module StartStation {

    function open(menu as PartMenu) as Void {
        var m = new StartStationMenu(menu);
        WatchUi.pushView(m, new StartStationDelegate(m), WatchUi.SLIDE_LEFT);
    }
}

//! Native icon rows provide a bounded drawing area for this bitmap. The draw
//! path must never throw: it runs after getInitialView, so an exception
//! here is an IQ! crash rather than the launch-error screen (REQ-WO05).
class HomeMenuIcon extends WatchUi.Drawable {
    private var _bitmap = null as Graphics.BitmapType?;

    function initialize(resource as ResourceId) {
        Drawable.initialize({});
        try {
            _bitmap = WatchUi.loadResource(resource) as Graphics.BitmapType;
        } catch (e) {
            _bitmap = null;
        }
    }

    function draw(dc as Graphics.Dc) as Void {
        try {
            var b = _bitmap;
            if (b == null) {
                return;
            }
            var x = ((dc.getWidth() - b.getWidth()) / 2).toNumber();
            var y = ((dc.getHeight() - b.getHeight()) / 2).toNumber();
            dc.drawBitmap(x, y, b);
        } catch (ignored) {
        }
    }
}
