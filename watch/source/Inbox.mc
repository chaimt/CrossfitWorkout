//
// Inbox.mc
//
// Durable plan inbox with revision / tombstone / generation rules
// (REQ-SY11, REQ-SY14, docs/protocol.md section 3.1):
//
//   * validate fully BEFORE committing anything (never a partial plan);
//   * same oid + rev + identical content -> already_applied (safe re-ack);
//     same oid + rev + different content -> conflict; lower rev -> stale;
//   * plan.del stores a revisioned tombstone; a put with rev <= tombstone
//     rev is stale, so a delayed put cannot resurrect a deleted plan;
//   * a message from an older pairing generation is stale ("generation");
//   * at most 10 plans and the storage budget (REQ-WP04) -> "capacity".
//
// Stage each plan in the slot the index does not reference. A single
// metadata write publishes the slot, revision and tombstones together.
// A run in progress uses its own frozen snapshot (Session), so replacing or
// deleting an inbox plan never alters an active timer.
//
// Storage: "ix" = {"rows": [...], "tb": [...]}, "gen" = generation,
// "p_<id>" / "p_<id>~" = {"rev", "h", "plan"}. Legacy rows use slot 0.
// Pure apart from Kv; tested in InboxTest.mc.
//
import Toybox.Lang;

// Index row columns.
enum {
    IX_ID = 0,
    IX_REV = 1,
    IX_RECV = 2,
    IX_TITLE = 3,
    IX_DATE = 4,
    IX_PARTS = 5,
    IX_BYTES = 6,
    IX_TZ = 7,
    IX_SLOT = 8
}

module Inbox {

    const MAX_PLANS = 10;
    const MAX_TOMBSTONES = 20;

    function index(kv as Kv) as Array {
        return _state(kv)["rows"] as Array;
    }

    function tombstones(kv as Kv) as Array {
        return _state(kv)["tb"] as Array;
    }

    //! Read both revision indices together. Migrate legacy storage on the next
    //! successful mutation and keep malformed rows out of all launch paths.
    function _state(kv as Kv) as Dictionary {
        var stored = kv.get("ix");
        var rows = stored instanceof Dictionary ? U.arr(stored, "rows") : (stored instanceof Array ? stored : null);
        var oldTombs = stored instanceof Dictionary ? U.arr(stored, "tb") : kv.get("tb");
        var ix = [];
        var tb = [];
        if (oldTombs instanceof Array) {
            for (var i = 0; i < oldTombs.size(); i++) {
                if (_validTombstone(oldTombs[i])) {
                    tb.add(oldTombs[i]);
                }
            }
        }
        if (rows != null) {
            for (var i = 0; i < rows.size(); i++) {
                var r = rows[i];
                if (_validRow(r) && (r[IX_REV] as Number) > _tombRev(tb, r[IX_ID] as String)) {
                    ix.add(r);
                }
            }
        }
        var clean = {"rows" => ix, "tb" => tb};
        if ((rows != null && ix.size() != rows.size()) || (oldTombs instanceof Array && tb.size() != oldTombs.size())) {
            kv.put("ix", clean);
        }
        return clean;
    }

    //! Row-shape guard: every element the launch path casts must have the
    //! expected type, so a corrupt row degrades to "plan missing", never IQ!.
    function _validRow(r) as Boolean {
        if (!(r instanceof Array) || (r as Array).size() < 8) {
            return false;
        }
        var row = r as Array;
        // rev/recv/parts/bytes are always written as Numbers.
        if (!(row[IX_REV] instanceof Number) || !(row[IX_RECV] instanceof Number)
                || !(row[IX_PARTS] instanceof Number) || !(row[IX_BYTES] instanceof Number)) {
            return false;
        }
        // id is always a String; title/date/tz are String-or-absent.
        if (!(row[IX_ID] instanceof String)) {
            return false;
        }
        for (var i = 0; i < 3; i++) {
            var c = [IX_TITLE, IX_DATE, IX_TZ][i];
            if (row[c] != null && !(row[c] instanceof String)) {
                return false;
            }
        }
        return row.size() == IX_SLOT || (row[IX_SLOT] instanceof Number && (row[IX_SLOT] == 0 || row[IX_SLOT] == 1));
    }

    //! Tombstone-shape guard: [id:String, rev:Number].
    function _validTombstone(t) as Boolean {
        return t instanceof Array && (t as Array).size() >= 2
            && ((t as Array)[0] instanceof String) && ((t as Array)[1] instanceof Number);
    }

    function generation(kv as Kv) as Number {
        var g = U.asNum(kv.get("gen"));
        return g == null ? 0 : g;
    }

    //! Checks the pairing generation `g`; adopts a newer one. True = accept.
    function acceptGeneration(kv as Kv, g as Number?) as Boolean {
        if (g == null || g < 1) {
            return false;
        }
        var cur = generation(kv);
        if (g < cur) {
            return false;
        }
        if (g > cur) {
            if (!Outbox.freezeGenerations(kv) || !kv.put("gen", g)) {
                return false;
            }
        }
        return true;
    }

    function plan(kv as Kv, id as String) as Dictionary? {
        var ix = index(kv);
        var i = _row(ix, id);
        if (i < 0) {
            return null;
        }
        return U.dict(_record(kv, id, ix[i] as Array), "plan");
    }

    function _slot(row as Array) as Number {
        return row.size() > IX_SLOT ? row[IX_SLOT] as Number : 0;
    }

    function _key(id as String, slot as Number) as String {
        return "p_" + id + (slot == 0 ? "" : "~");
    }

    function _record(kv as Kv, id as String, row as Array) as Dictionary? {
        var rec = kv.get(_key(id, _slot(row)));
        return rec instanceof Dictionary && U.num(rec, "rev") == row[IX_REV] ? rec : null;
    }

    // Helpers take arrays already read from storage: every Storage.getValue
    // deserialises the whole array again, so each operation reads it once.
    function _row(ix as Array, id as String) as Number {
        for (var i = 0; i < ix.size(); i++) {
            if (U.eq((ix[i] as Array)[IX_ID] as String, id)) {
                return i;
            }
        }
        return -1;
    }

    function _tombRev(tb as Array, id as String) as Number {
        for (var i = 0; i < tb.size(); i++) {
            var t = tb[i] as Array;
            if (U.eq(t[0] as String, id)) {
                return t[1] as Number;
            }
        }
        return 0;
    }

    //! Total bytes of stored plans (storage budget).
    function bytes(kv as Kv) as Number {
        var ix = index(kv);
        var n = 0;
        for (var i = 0; i < ix.size(); i++) {
            n += (ix[i] as Array)[IX_BYTES] as Number;
        }
        return n;
    }

    //! Applies plan.put for (`oid`, `rev`) with payload `p`. `freeBytes`
    //! is what the storage budget can still admit. Returns [st, rs].
    function put(kv as Kv, oid as String?, rev as Number?, p, nowSec as Number,
            freeBytes as Number) as Array {
        return putSized(kv, oid, rev, p, nowSec, freeBytes, WireSize.boundedSize(p, WireSize.MAX_MESSAGE));
    }

    function putSized(kv as Kv, oid as String?, rev as Number?, p, nowSec as Number,
            freeBytes as Number, size as Number) as Array {
        if (oid == null || rev == null || rev < 1) {
            return ["error", "invalid"];
        }
        var reason = PlanCodec.validateSized(p, size);
        if (reason != null) {
            return ["error", reason];
        }
        var plan = p as Dictionary;
        if (!U.eq(U.str(plan, "id"), oid) || U.num(plan, "rev") != rev) {
            return ["error", "invalid"];
        }
        var state = _state(kv);
        var tb = state["tb"] as Array;
        if (rev <= _tombRev(tb, oid)) {
            return ["stale", "deleted"];
        }
        var h = WireSize.hash(plan);
        var ix = state["rows"] as Array;
        var row = _row(ix, oid);
        var oldBytes = 0;
        var slot = 0;
        if (row >= 0) {
            var r = ix[row] as Array;
            var storedRev = r[IX_REV] as Number;
            if (rev < storedRev) {
                return ["stale", "revision"];
            }
            if (rev == storedRev) {
                var rec = _record(kv, oid, r);
                if (rec != null) {
                    return U.num(rec, "h") == h ? ["already_applied", null] : ["conflict", "conflict"];
                }
            }
            oldBytes = r[IX_BYTES] as Number;
            slot = 1 - _slot(r);
        } else if (ix.size() >= MAX_PLANS) {
            return ["error", "capacity"];
        }
        if (size - oldBytes > freeBytes) {
            return ["error", "capacity"];
        }
        var key = _key(oid, slot);
        if (!kv.put(key, {"rev" => rev, "h" => h, "plan" => plan})) {
            return ["error", "capacity"];
        }
        var parts = U.arr(plan, "p") as Array;
        var newRow = [oid, rev, nowSec, U.str(plan, "ti"), U.str(plan, "date"), parts.size(), size,
            U.str(plan, "tz"), slot];
        var next = [newRow];
        for (var i = 0; i < ix.size(); i++) {
            if (i != row) {
                next.add(ix[i]);
            }
        }
        if (!kv.put("ix", {"rows" => next, "tb" => _withoutTombstone(tb, oid)})) {
            kv.del(key);
            return ["error", "capacity"];
        }
        if (row >= 0) {
            kv.del(_key(oid, 1 - slot));
        }
        return ["ok", null];
    }

    //! Applies plan.del (`oid`, `rev`): tombstone + removal. Returns [st, rs].
    function del(kv as Kv, oid as String?, rev as Number?) as Array {
        if (oid == null || rev == null || rev < 1) {
            return ["error", "invalid"];
        }
        var state = _state(kv);
        var tb = state["tb"] as Array;
        var tomb = _tombRev(tb, oid);
        if (tomb >= rev) {
            return tomb == rev ? ["already_applied", null] : ["stale", "revision"];
        }
        var ix = state["rows"] as Array;
        var row = _row(ix, oid);
        if (row >= 0 && ((ix[row] as Array)[IX_REV] as Number) > rev) {
            return ["stale", "revision"];
        }
        if (!_commitDelete(kv, ix, tb, row, oid, rev)) {
            return ["error", "capacity"];
        }
        return ["ok", null];
    }

    //! Watch-side delete (REQ-WN04): tombstoned at the stored revision so a
    //! resend of the same revision cannot bring it back; hello reports it.
    function deleteLocal(kv as Kv, id as String) as Boolean {
        var state = _state(kv);
        var ix = state["rows"] as Array;
        var row = _row(ix, id);
        return row < 0 || _commitDelete(kv, ix, state["tb"] as Array, row, id, (ix[row] as Array)[IX_REV] as Number);
    }

    function _commitDelete(kv as Kv, ix as Array, tb as Array, row as Number, id as String, rev as Number) as Boolean {
        var out = [[id, rev]];
        for (var i = 0; i < tb.size() && out.size() < MAX_TOMBSTONES; i++) {
            if (!U.eq((tb[i] as Array)[0] as String, id)) {
                out.add(tb[i]);
            }
        }
        if (!kv.put("ix", {"rows" => (row < 0 ? ix : U.removeAt(ix, row)), "tb" => out})) {
            return false;
        }
        kv.del(_key(id, 0));
        kv.del(_key(id, 1));
        return true;
    }

    function _withoutTombstone(tb as Array, id as String) as Array {
        for (var i = 0; i < tb.size(); i++) {
            if (U.eq((tb[i] as Array)[0] as String, id)) {
                return U.removeAt(tb, i);
            }
        }
        return tb;
    }

    //! hello `inv`: [[id, rev], ...].
    function inventory(kv as Kv) as Array {
        var ix = index(kv);
        var out = [];
        for (var i = 0; i < ix.size(); i++) {
            var r = ix[i] as Array;
            out.add([r[IX_ID], r[IX_REV]]);
        }
        return out;
    }

    //! REQ-WN01 Today: most recently received plan dated `today`.
    function todayRow(kv as Kv, today as String) as Array? {
        var ix = index(kv);
        for (var i = 0; i < ix.size(); i++) {
            var r = ix[i] as Array;
            if (U.eq(r[IX_DATE] as String?, today)) {
                return r;
            }
        }
        return null;
    }

    //! Future: plans dated after `today`, earliest date first (same date
    //! keeps newest-received-first order). Dates are `YYYY-MM-DD`, so a
    //! lexicographic compare is a date compare.
    function futureRows(kv as Kv, today as String) as Array {
        var ix = index(kv);
        var out = [];
        for (var i = 0; i < ix.size(); i++) {
            var r = ix[i] as Array;
            var d = r[IX_DATE] as String?;
            if (d != null && d.compareTo(today) > 0) {
                out.add(r);
            }
        }
        for (var i = 1; i < out.size(); i++) {
            var key = out[i] as Array;
            var kd = key[IX_DATE] as String;
            var j = i - 1;
            while (j >= 0 && ((out[j] as Array)[IX_DATE] as String).compareTo(kd) > 0) {
                out[j + 1] = out[j];
                j--;
            }
            out[j + 1] = key;
        }
        return out;
    }
}
