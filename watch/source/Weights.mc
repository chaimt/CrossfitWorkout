import Toybox.Lang;
import Toybox.WatchUi;

// Only the preview's in-memory plan is edited. Session.begin freezes it
// for recovery, and the inbox keeps the original phone revision.
module Weights {
    function items(part as Dictionary) as Array? {
        return U.arr(part, part.hasKey("sets") ? "sets" : "ld");
    }

    function available(parts as Array) as Boolean {
        for (var i = 0; i < parts.size(); i++) {
            var rows = items(parts[i] as Dictionary);
            if (rows == null) { continue; }
            for (var j = 0; j < rows.size(); j++) {
                if (!U.flag(rows[j] as Dictionary, "bw", false)) { return true; }
            }
        }
        return false;
    }

    // Node IDs change between workouts. Match the movement and implement
    // configuration, never a pair of dumbbells against a single one.
    function keyOf(row as Dictionary, unit as String, count as Number) as String {
        var mv = U.str(row, "mv");
        return (mv == null ? U.str(row, "nm") : mv) + "/" + unit + "/" + count.toString();
    }

    function collect(last as Dictionary, part as Dictionary, result as Dictionary) as Void {
        var rows = items(part);
        var sets = part.hasKey("sets");
        var logs = U.arr(result, sets ? "sets" : "ld");
        if (logs == null || rows == null) { return; }
        for (var i = 0; i < logs.size(); i++) {
            var log = logs[i] as Array;
            if (sets && !U.eq(log[SR_STATUS] as String, "done")
                    && !U.eq(log[SR_STATUS] as String, "partial")) { continue; }
            var n = sets ? SR_LOAD : 1;
            var v = U.asReal(log[n]);
            if (v == null || v < 0) { continue; }
            for (var j = 0; j < rows.size(); j++) {
                var row = rows[j] as Dictionary;
                if (U.eq(U.str(row, "id"), log[0] as String)) {
                    var k = keyOf(row, log[n+1] as String, log[n+2] as Number);
                    // Keep a bounded list in recency order so a new movement
                    // evicts only the least recently used suggestion.
                    var order = U.arr(last, "order");
                    if (order == null) { order = []; }
                    order.remove(k);
                    order.add(k);
                    if (order.size() > 60) {
                        last.remove(order[0] as String);
                        order = order.slice(1, null);
                    }
                    last.put("order", order);
                    last.put(k, v);
                    break;
                }
            }
        }
    }

    // Old results contain node IDs only. Resolve them against the original
    // revision when it's still on the watch. New saves also retain names.
    function recent(kv as Kv) as Dictionary {
        var saved = kv.get("weights");
        if (saved instanceof Dictionary) { return saved; }
        var last = {};
        var hx = History.rows(kv);
        for (var i = hx.size()-1; i >= 0; i--) {
            var h = hx[i] as Array;
            if (!U.eq(h[HX_KIND] as String, History.KIND_RESULT)) { continue; }
            try {
                var r = History.object(kv, h[HX_ID] as String);
                var id = U.str(r, "pl");
                if (r == null || id == null || (!r.hasKey("sets") && !r.hasKey("ld"))) { continue; }
                var p = Inbox.plan(kv, id);
                var parts = U.arr(p, "p");
                if (parts == null || U.num(p, "rev") != U.num(r, "pr")) { continue; }
                for (var j = 0; j < parts.size(); j++) {
                    var part = parts[j] as Dictionary;
                    if (U.eq(U.str(part, "id"), U.str(r, "pt"))) { collect(last, part, r); }
                }
            } catch (ignored) {}
        }
        return last;
    }

    function remember(kv as Kv, part as Dictionary, r as Dictionary) as Void {
        if (!r.hasKey("sets") && !r.hasKey("ld")) { return; }
        try {
            var last = recent(kv);
            collect(last, part, r);
            kv.put("weights", last);
        } catch (ignored) {
            // Optional suggestions must never block a durable result.
        }
    }
}

class WeightMenu extends WatchUi.Menu2InputDelegate {
    private var _menu as WatchUi.Menu2;
    private var _rows as Array = [];
    private var _index as Number = 0;

    static function open(plan as Dictionary, parts as Array) as Void {
        var menu = new WatchUi.Menu2({:title => "Weights"});
        var unit = U.str(plan, "u");
        var delegate = new WeightMenu(menu, parts, unit == null ? Settings.unit() : unit,
            Weights.recent(CoachApp.instance().kv));
        WatchUi.pushView(menu, delegate, WatchUi.SLIDE_LEFT);
    }

    function initialize(menu as WatchUi.Menu2, parts as Array, unit as String, last as Dictionary) {
        Menu2InputDelegate.initialize();
        _menu = menu;
        for (var i = 0; i < parts.size(); i++) {
            var part = parts[i] as Dictionary;
            var rows = Weights.items(part);
            if (rows == null) { continue; }
            var sets = part.hasKey("sets");
            for (var j = 0; j < rows.size(); j++) {
                var row = rows[j] as Dictionary;
                if (U.flag(row, "bw", false)) { continue; }
                var w = sets ? U.dict(row, "w") : row;
                var u = U.str(w, "u");
                if (u == null) { u = unit; }
                var c = U.num(w, "c");
                var k = Weights.keyOf(row, u, c == null ? 1 : c);
                var label = U.str(part, "l") + " " + (sets ? (j+1).toString() + ". " : "") + U.str(row, "nm");
                var idx = _rows.size();
                _rows.add([row, sets, u, U.asReal(last.get(k))]);
                menu.addItem(new WatchUi.MenuItem(label, subtitle(idx), idx, null));
            }
        }
    }

    function subtitle(i as Number) as String {
        var data = _rows[i] as Array;
        var row = data[0] as Dictionary;
        var w = data[1] ? U.dict(row, "w") : row;
        var v = U.real(w, "v");
        var last = data[3] as Float?;
        var count = U.num(w, "c");
        return (count != null && count > 1 ? count.toString() + "x " : "")
            + (v == null ? "--" : Fmt.load(v)) + " " + (data[2] as String)
            + (last == null ? "" : "  Last " + Fmt.load(last));
    }

    function onSelect(item as WatchUi.MenuItem) as Void {
        _index = item.getId() as Number;
        var data = _rows[_index] as Array;
        var row = data[0] as Dictionary;
        var v = U.real(data[1] ? U.dict(row, "w") : row, "v");
        var last = data[3] as Float?;
        if (last != null) { v = last; }
        NumPicker.open(PickerSpec.weight(U.str(row, "nm") as String, data[2] as String),
            v == null ? 0 : (v * 100 + 0.5).toNumber(), method(:accept));
    }

    function accept(value as Number) as Void {
        var data = _rows[_index] as Array;
        var row = data[0] as Dictionary;
        var w = data[1] ? U.dict(row, "w") : row;
        if (w == null) {
            w = {"u" => data[2], "c" => 1};
            row.put("w", w);
        }
        w.put("v", value / 100.0);
        data[3] = null;
        var item = _menu.getItem(_index);
        if (item != null) { item.setSubLabel(subtitle(_index)); }
        WatchUi.requestUpdate();
    }
}
