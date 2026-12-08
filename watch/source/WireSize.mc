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

    //! Compact-JSON UTF-8 byte length without constructing the JSON string.
    function size(v) as Number {
        return boundedSize(v, 0x7FFFFFFE);
    }

    //! Returns the exact size if it fits, or a number greater than the limit.
    //! Keep one frame per container and enumerate its keys once. Reuse stack
    //! slots when walking siblings so a receive does not allocate on every pop.
    function boundedSize(v, limit as Number) as Number {
        if (!(v instanceof Array) && !(v instanceof Dictionary)) {
            return _leafSize(v, limit);
        }
        var frames = [_frame(v)];
        var depth = 0;
        var total = 2;
        while (depth >= 0 && total <= limit) {
            var frame = frames[depth] as Array;
            var index = frame[2] as Number;
            if (index >= (frame[3] as Number)) {
                depth -= 1;
                continue;
            }
            frame[2] = index + 1;
            if (index > 0) {
                total += 1;
            }
            var keys = frame[1] as Array?;
            var child;
            if (keys == null) {
                child = (frame[0] as Array)[index];
            } else {
                var key = keys[index] as String;
                total += 1 + _leafSize(key, limit - total - 1);
                if (total > limit) {
                    return total;
                }
                child = (frame[0] as Dictionary).get(key);
            }
            if (child instanceof Array || child instanceof Dictionary) {
                total += 2;
                depth += 1;
                var next = _frame(child);
                if (depth == frames.size()) {
                    frames.add(next);
                } else {
                    frames[depth] = next;
                }
            } else {
                total += _leafSize(child, limit - total);
            }
        }
        return total;
    }

    function _frame(value as Array or Dictionary) as Array {
        var keys = value instanceof Dictionary ? value.keys() : null;
        return [value, keys, 0, keys == null ? (value as Array).size() : keys.size()];
    }

    //! Quoted character count is a lower bound on encoded string bytes.
    function _leafSize(value, remaining as Number) as Number {
        if (value instanceof String && value.length() + 2 > remaining) {
            return value.length() + 2;
        }
        return _atomSize(value);
    }

    //! Size of a scalar wire value.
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
        // Unknown types are not allowed on the wire; count them generously.
        return 16;
    }

    //! Quoted, escaped UTF-8 length of a JSON string.
    function stringSize(s as String) as Number {
        var n = 2;
        var chars = s.toCharArray();
        for (var i = 0; i < chars.size(); i++) {
            var c = chars[i].toNumber();
            if (c >= 0x20 && c < 0x80) {
                n += (c == 0x22 || c == 0x5C) ? 2 : 1;
            } else if (c < 0x20) {
                n += (c == 0x0A || c == 0x0D || c == 0x09 || c == 0x08 || c == 0x0C) ? 2 : 6;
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
