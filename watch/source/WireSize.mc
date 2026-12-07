//
// WireSize.mc
//
// Size estimator and content hash for wire / storage objects.
//
// size(): the compact-JSON UTF-8 length of a value - the rule both apps use
// for the 4096-byte message budget (docs/protocol.md section 1, REQ-SY06/
// SY15). It is computed without building the string so a 4 KiB plan never
// needs a second 4 KiB copy in memory.
//
// hash(): a 32-bit content hash that ignores Dictionary key order (the
// order of keys read back from Application.Storage or received from the
// phone is not guaranteed). Used to tell an identical retry from a
// conflicting one (REQ-SY11/SY14) and to validate checkpoint records
// (REQ-WO06). Not cryptographic.
//
import Toybox.Lang;

module WireSize {

    const MAX_MESSAGE = 4096;

    //! Compact-JSON UTF-8 byte length of `v`. Recursion-free: the stack
    //! here is an explicit work list of pending child values, so deeply
    //! nested phone input cannot overflow the device call stack (REQ-WO05).
    //! Comma/colon/bracket bytes are counted eagerly (never via a
    //! parallel flag array that can drift out of sync with the values).
    function size(v) as Number {
        var total = _atomSize(v);
        if (!(v instanceof Array) && !(v instanceof Dictionary)) {
            return total;
        }
        // Each entry: [container, nextChildIndex]. Children are sized via
        // _atomSize; nested containers are pushed and counted on entry.
        var stack = [];
        var idx = [];
        stack.add(v);
        idx.add(0);
        // Count the outermost brackets once.
        total = 2;
        while (stack.size() > 0) {
            var top = stack.size() - 1;
            var c = stack[top];
            var i = idx[top];
            if (c instanceof Array) {
                var a = c as Array;
                if (i < a.size()) {
                    idx[top] = i + 1;
                    if (i > 0) {
                        total += 1;
                    }
                    var e = a[i];
                    total += _atomSize(e);
                    _pushContainer(stack, idx, e);
                } else {
                    stack = stack.slice(0, top);
                    idx = idx.slice(0, top);
                }
            } else {
                var d = c as Dictionary;
                var keys = d.keys();
                if (i < keys.size()) {
                    idx[top] = i + 1;
                    if (i > 0) {
                        total += 1;
                    }
                    // "key":value -> quoted key + colon + value
                    total += stringSize(keys[i] as String) + 1;
                    var val = d.get(keys[i]);
                    total += _atomSize(val);
                    _pushContainer(stack, idx, val);
                } else {
                    stack = stack.slice(0, top);
                    idx = idx.slice(0, top);
                }
            }
        }
        return total;
    }

    //! Brackets/quotes/scalars for one value, excluding children of
    //! containers (those are walked by size()/exceeds()). Nested containers
    //! contribute their own brackets when pushed.
    function _atomSize(v) as Number {
        if (v == null) {
            return 4;
        }
        if (v instanceof String) {
            return stringSize(v as String);
        }
        if (v instanceof Boolean) {
            return (v as Boolean) ? 4 : 5;
        }
        if (v instanceof Number) {
            return (v as Number).format("%d").length();
        }
        if (v instanceof Long) {
            return (v as Long).toString().length();
        }
        if (v instanceof Float || v instanceof Double) {
            return realText((v as Float).toFloat()).length();
        }
        if (v instanceof Array || v instanceof Dictionary) {
            return 2;
        }
        // Unknown types are not allowed on the wire; count them generously.
        return 16;
    }

    //! Push a nested container (its brackets already counted by _atomSize).
    function _pushContainer(stack as Array, idx as Array, v) as Void {
        if (v instanceof Array || v instanceof Dictionary) {
            stack.add(v);
            idx.add(0);
        }
    }

    //! True when the compact-JSON UTF-8 length of `v` exceeds `limit`.
    //! Same iterative walk as size() but early-exits, so an oversized or
    //! hostile phone message is rejected without walking the whole value
    //! (watchdog protection, REQ-WO05, REQ-SY06).
    function exceeds(v, limit as Number) as Boolean {
        var total = _atomSize(v);
        if (total > limit) {
            return true;
        }
        if (!(v instanceof Array) && !(v instanceof Dictionary)) {
            return false;
        }
        total = 2;
        if (total > limit) {
            return true;
        }
        var stack = [];
        var idx = [];
        stack.add(v);
        idx.add(0);
        while (stack.size() > 0) {
            var top = stack.size() - 1;
            var c = stack[top];
            var i = idx[top];
            if (c instanceof Array) {
                var a = c as Array;
                if (i < a.size()) {
                    idx[top] = i + 1;
                    if (i > 0) {
                        total += 1;
                        if (total > limit) {
                            return true;
                        }
                    }
                    var e = a[i];
                    if (e instanceof String) {
                        var s = e as String;
                        // Quoted length alone can decide: skip the char
                        // scan when even the lower bound exceeds the budget.
                        if (total + s.length() + 2 > limit + 64) {
                            return true;
                        }
                    }
                    total += _atomSize(e);
                    if (total > limit) {
                        return true;
                    }
                    _pushContainer(stack, idx, e);
                } else {
                    stack = stack.slice(0, top);
                    idx = idx.slice(0, top);
                }
            } else {
                var d = c as Dictionary;
                var keys = d.keys();
                if (i < keys.size()) {
                    idx[top] = i + 1;
                    if (i > 0) {
                        total += 1;
                        if (total > limit) {
                            return true;
                        }
                    }
                    total += stringSize(keys[i] as String) + 1;
                    if (total > limit) {
                        return true;
                    }
                    var val = d.get(keys[i]);
                    if (val instanceof String) {
                        var vs = val as String;
                        if (total + vs.length() + 2 > limit + 64) {
                            return true;
                        }
                    }
                    total += _atomSize(val);
                    if (total > limit) {
                        return true;
                    }
                    _pushContainer(stack, idx, val);
                } else {
                    stack = stack.slice(0, top);
                    idx = idx.slice(0, top);
                }
            }
        }
        return total > limit;
    }

    //! Quoted, escaped UTF-8 length of a JSON string.
    function stringSize(s as String) as Number {
        var n = 2;
        var chars = s.toCharArray();
        for (var i = 0; i < chars.size(); i++) {
            var c = chars[i].toNumber();
            if (c == 0x22 || c == 0x5C || c == 0x0A || c == 0x0D || c == 0x09 || c == 0x08 || c == 0x0C) {
                n += 2;
            } else if (c < 0x20) {
                n += 6;
            } else if (c < 0x80) {
                n += 1;
            } else if (c < 0x800) {
                n += 2;
            } else if (c < 0x10000) {
                n += 3;
            } else {
                n += 4;
            }
        }
        return n;
    }

    //! UTF-8 byte length of a raw string (free-text bound, REQ-WO05).
    function utf8Bytes(s as String) as Number {
        return stringSize(s) - 2;
    }

    //! JSON-ish text of a real number: "100.0", "102.5", "0.125".
    function realText(f as Float) as String {
        if (f == f.toNumber().toFloat()) {
            return f.toNumber().format("%d") + ".0";
        }
        var t = f.format("%.4f");
        while (t.length() > 1 && t.substring(t.length() - 1, t.length()).equals("0")) {
            t = t.substring(0, t.length() - 1) as String;
        }
        return t;
    }

    //! Order-independent 32-bit content hash.
    function hash(v) as Number {
        if (v == null) {
            return 0x1F;
        }
        if (v instanceof String) {
            return _fnv(v, 0x811C9DC5);
        }
        if (v instanceof Boolean) {
            return v ? 0x2B : 0x3D;
        }
        if (v instanceof Number) {
            return _mix(v, 0x51);
        }
        if (v instanceof Long) {
            return _mix((v & 0x7FFFFFFFl).toNumber() ^ (v >> 31).toNumber(), 0x53);
        }
        if (v instanceof Float || v instanceof Double) {
            return _mix((v.toFloat() * 1000).toNumber(), 0x55);
        }
        if (v instanceof Array) {
            var h = 0x61 + v.size();
            for (var i = 0; i < v.size(); i++) {
                h = h * 31 + hash(v[i]);
            }
            return h;
        }
        if (v instanceof Dictionary) {
            // Sum of per-entry hashes: independent of iteration order.
            var keys = v.keys();
            var h = 0x71 + keys.size();
            for (var i = 0; i < keys.size(); i++) {
                h += _mix(hash(keys[i]), hash(v.get(keys[i])));
            }
            return h;
        }
        return 0x7F;
    }

    function _fnv(s as String, seed as Number) as Number {
        var h = seed;
        var chars = s.toCharArray();
        for (var i = 0; i < chars.size(); i++) {
            h = (h ^ chars[i].toNumber()) * 16777619;
        }
        return h;
    }

    function _mix(a as Number, b as Number) as Number {
        var h = (a ^ 0x5BD1E995) * 16777619;
        h = (h ^ b) * 16777619;
        return h ^ (h >> 15);
    }
}
