// Regression tests for normal-session durability, separate from crash recovery.
import Toybox.Lang;
import Toybox.Test;
import Toybox.WatchUi;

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
    var done = CoachUi._stageView(s);
    Test.assert(done[1] instanceof FinishedDelegate);
    Test.assertEqual(0, (done[0] as WatchUi.Menu2).findItemById(:sync));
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

(:test)
function testLastWeightFromEarlierPlan(logger as Test.Logger) as Boolean {
    var kv = new MemKv();
    var p = Fx.plan();
    var id = U.str(p, "id") as String;
    Fx.eqs("ok", Inbox.put(kv, id, 2, p, 100, 100000)[0] as String);
    var part = Fx.strengthPart();
    var rows = part["sets"] as Array;
    var first = rows[0] as Dictionary;
    var r = {"pl" => id, "pr" => 2, "pt" => part["id"], "sets" => [
        [first["id"], 0, 3, 3, 85, "kg", 1, "done", 100],
        [(rows[1] as Dictionary)["id"], 1, 3, 0, 95, "kg", 1, "skipped", 200]
    ]};
    Test.assert(History.add(kv, "old", "r", "", "", 100, "", "completed", r));
    var last = Weights.recent(kv);
    first.put("id", "new-node");
    Test.assertEqual(85.0, last.get(Weights.keyOf(first, "kg", 1)));
    Test.assert(last.get(Weights.keyOf(first, "lb", 1)) == null);
    Test.assert(last.get(Weights.keyOf(first, "kg", 2)) == null);
    var menu = new WeightMenu(new WatchUi.Menu2({}), [part], "kg", last);
    Test.assert(menu.subtitle(0).find("Last 85") != null);
    Test.assertEqual(100.0, StrengthRun.targetLoad(first));
    menu.accept(8625);
    Test.assertEqual(86.25, StrengthRun.targetLoad(first));
    Test.assertEqual(100.0, StrengthRun.targetLoad(rows[1] as Dictionary));
    return true;
}

(:test)
function testWeightMenuUnresolvedAndMetcon(logger as Test.Logger) as Boolean {
    var kv = new MemKv();
    var bw = {"sets" => [{"bw" => true}]};
    Test.assert(!Weights.available([bw]));
    var row = {"id" => "s", "nm" => "Press"};
    var part = {"l" => "A", "sets" => [row]};
    var menu = new WeightMenu(new WatchUi.Menu2({}), [bw, part], "lb", {});
    menu.accept(4250);
    Test.assertEqual(42.5, StrengthRun.targetLoad(row));
    Fx.eqs("lb", StrengthRun.loadUnit(row, "kg"));
    var s = new PersistenceSession(kv);
    var metcon = new WeightMenu(new WatchUi.Menu2({}), [s.part], "kg", {});
    metcon.accept(3925);
    var loads = s._plannedLoads();
    Test.assertEqual(39.25, (loads[0] as Array)[1]);
    Weights.remember(kv, s.part, {"ld" => loads});
    var item = (s.part["ld"] as Array)[0] as Dictionary;
    Test.assertEqual(39.25, Weights.recent(kv).get(Weights.keyOf(item, "kg", 1)));
    return true;
}

(:test)
function testWorkoutSensorLifecycle(logger as Test.Logger) as Boolean {
    var s = new Session(new MemKv(), Fx.plan(), [0] as Array<Number>, {}, null);
    s.settings.put("prep", 10);
    s.recorder = new Recorder(false);
    Test.assert(s.begin());
    s.close();
    Test.assert(s.strength != null);
    return true;
}
