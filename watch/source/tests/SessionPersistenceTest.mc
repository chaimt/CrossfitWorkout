// Regression tests for normal-session durability, separate from crash recovery.
import Toybox.Lang;
import Toybox.Test;

(:test)
class PersistenceSession extends Session {
    var closed as Boolean = false;

    function initialize(store as Kv) {
        Session.initialize(store, Fx.plan(), [1] as Array<Number>, {}, null);
        part = partAt(0);
        recorder = new Recorder(false);
        resultId = "80000000-0000-4000-8000-000000000099";
        kv.put("snap", plan);
        clock.enter(CS_RUN, 100);
        _checkpoint(200);
    }

    function _notifyResultQueued() as Void {}
    function _notifyFinalized() as Void { closed = true; }
    function _showStage() as Void {}
}

(:test)
class FailingSessionKv extends MemKv {
    var failKey as String? = null;
    function initialize() { MemKv.initialize(); }
    function put(key as String, value) as Boolean {
        if (failKey != null && key.equals(failKey)) {
            return false;
        }
        return MemKv.put(key, value);
    }
}

(:test)
class TimedTestSession extends PersistenceSession {
    var testNow as Number = 1000;

    function initialize(store as Kv) {
        PersistenceSession.initialize(store);
        clock = new SessionClock();
        clock.enter(CS_RUN, testNow);
    }

    function now() as Number { return testNow; }
}

(:test)
function testCorrectionsRollBackOnCheckpointFailure(logger as Test.Logger) as Boolean {
    var kv = new FailingSessionKv();
    var s = new TimedTestSession(kv);
    s.part = Fx.strengthPart();
    var strength = new StrengthRun(s.part, "kg");
    s.strength = strength;
    Test.assert(strength.logWith(100, 3, 80.0, "done"));
    Test.assert(s._checkpoint(s.testNow));
    kv.failWrites = true;
    Test.assert(!s.editLastSet(1, 99.0, "partial"));
    Test.assert(s.frozen);
    Test.assertEqual(3, strength.logs[0][SR_REPS]);
    Test.assertEqual(80, strength.logs[0][SR_LOAD]);
    Test.assert(!s.retryStorage());
    Test.assert(s.frozen);
    kv.failWrites = false;
    Test.assert(s.retryStorage());
    kv.failWrites = true;
    Test.assert(!s.undoSet());
    Test.assertEqual(1, strength.logs.size());
    kv.failWrites = false;
    Test.assert(s.retryStorage());
    kv.failWrites = true;
    Test.assert(!s.skipSet());
    Test.assertEqual(1, strength.current);
    Test.assertEqual(1, (U.arr(Checkpoint.load(kv), "sl") as Array).size());
    return true;
}

(:test)
function testMetconUndoRollsBackOnCheckpointFailure(logger as Test.Logger) as Boolean {
    var kv = new FailingSessionKv();
    var s = new TimedTestSession(kv);
    s.part = Fx.franPart();
    var p = new Program(U.arr(s.part, "seg") as Array);
    var m = new MetconRun(s.part, p);
    s.prog = p;
    s.metcon = m;
    Test.assertEqual(LAP_OK, m.lap(0, 0));
    Test.assert(s._checkpoint(s.testNow));
    kv.failWrites = true;
    Test.assert(!s.undoLap());
    Test.assert(s.frozen);
    Test.assertEqual(1, m.rounds);
    Test.assertEqual(1, m.events.size());
    return true;
}

(:test)
function testFinishAtCapAndAfterCapBeforeTick(logger as Test.Logger) as Boolean {
    for (var delay = 0; delay < 2; delay++) {
        var s = new TimedTestSession(new MemKv());
        s.part = Fx.franPart();
        var p = new Program(U.arr(s.part, "seg") as Array);
        s.prog = p;
        s.metcon = new MetconRun(s.part, p);
        s.testNow += p.capMs + delay;
        if (delay == 0) {
            s._tickRun(s.testNow);
            Test.assert(s.outcome == null);
        }
        s.finishPart(false);
        Fx.eqs(delay == 0 ? "completed" : "capped", (s.outcome as PartOutcome).status);
    }
    return true;
}

(:test)
function testTimedBuildToMaxAcceptsOnlyAttemptsStartedBeforeDeadline(logger as Test.Logger) as Boolean {
    var kv = new MemKv();
    var s = new TimedTestSession(kv);
    s.part = Fx.strengthPart();
    s.part["mode"] = "build_to_max";
    s.part["win"] = 10;
    s.strength = new StrengthRun(s.part, "kg");
    Test.assert(PlanCodec.validate(Fx.planWith("10000000-0000-4000-8000-000000000001", 1, s.part)) == null);
    s.testNow += 9000;
    Test.assert(!s.logSet()); // Opens entry for this pre-deadline attempt.
    s.testNow += 2000;
    s._tickRun(s.testNow);
    Test.assert(s.timerEnded);
    Test.assert(s.outcome == null);
    Test.assert(s.logSetWith(3, 100.0, "done"));
    var o = s.outcome as PartOutcome;
    Test.assertEqual(10000, o.actMs);
    Test.assertEqual(1, (o.sets as Array).size());
    Test.assert(!s.logSetWith(3, 105.0, "done"));
    return true;
}

(:test)
function testSessionSummaryFailureKeepsRecoveryState(logger as Test.Logger) as Boolean {
    var kv = new FailingSessionKv();
    var s = new PersistenceSession(kv);
    kv.failKey = "o_" + s.sid;
    s._finalize(300);
    Test.assert(!s.finalized);
    Test.assert(!s.closed);
    Test.assert(Checkpoint.exists(kv));
    Test.assert(kv.get("snap") != null);
    var view = CoachUi._stageView(s);
    Test.assert(view[1] instanceof FinalizationDelegate);
    kv.failKey = null;
    (view[1] as FinalizationDelegate).onSelect();
    Test.assert(s.finalized);
    Test.assert(s.closed);
    Test.assert(!Checkpoint.exists(kv));
    Test.assert(kv.get("snap") == null);
    Test.assertEqual(1, Outbox.pendingCount(kv));
    return true;
}

(:test)
function testSessionOutboxFailureKeepsSummaryAndRetriesIdempotently(logger as Test.Logger) as Boolean {
    var kv = new FailingSessionKv();
    var s = new PersistenceSession(kv);
    kv.failKey = "ob";
    s._finalize(300);
    Test.assert(!s.finalized);
    Test.assert(History.object(kv, s.sid) != null);
    Test.assert(Checkpoint.exists(kv));
    var first = History.object(kv, s.sid) as Dictionary;
    kv.failKey = null;
    s._finalize(900);
    Test.assert(s.finalized);
    Test.assertEqual(WireSize.hash(first), WireSize.hash(History.object(kv, s.sid) as Dictionary));
    Test.assertEqual(1, Outbox.pendingCount(kv));
    return true;
}

(:test)
function testInterruptedPartWriteFailureRetainsDraft(logger as Test.Logger) as Boolean {
    var kv = new FailingSessionKv();
    var s = new PersistenceSession(kv);
    var o = new PartOutcome();
    o.partId = U.str(s.part, "id") as String;
    o.resultId = s.resultId;
    o.status = "interrupted";
    s.outcome = o;
    s.clock.enter(CS_ENTRY, 300);
    kv.failKey = "o_" + o.resultId;
    s.savePartAndStop(300);
    Test.assert(s.outcome != null);
    Test.assert(!s.finalized);
    Test.assertEqual(0, s.entries.size());
    Test.assert(Checkpoint.exists(kv));
    kv.failKey = null;
    s.savePartAndStop(900);
    Test.assert(s.finalized);
    Test.assertEqual(2, Outbox.pendingCount(kv));
    Test.assert(s.outcome == null);
    return true;
}
