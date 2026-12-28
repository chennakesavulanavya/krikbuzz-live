package live.krikbuzz.match.simulator;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import live.krikbuzz.match.BallInput;
import live.krikbuzz.match.StubBallService;

/**
 * A simulator wired to a stub BallService, a manual clock and a manual scheduler. Every tick: {@code score()} advances the
 * clock by the scripted tick duration, records start/end, then either throws the scripted failure or lets {@code record()}
 * succeed. Nothing sleeps.
 */
final class SimFixture {
    static final long MS = ManualTime.MS;
    static final String ID = "demo";

    final ManualTime time = new ManualTime();
    final StubBallService svc = new StubBallService();
    final MatchSimulator sim;
    final SimulatorProperties props;

    final List<Long> startsMs = new ArrayList<>(), endsMs = new ArrayList<>(), successEndsMs = new ArrayList<>();
    final List<BallInput> inputs = new ArrayList<>();
    int tick;                                         // zero-based index of the tick in progress
    long durationMs = 10;                             // default tick duration
    IntFunction<Long> durationFn = i -> durationMs;
    IntFunction<RuntimeException> recordFailure = i -> null;
    IntFunction<RuntimeException> scoreFailure = i -> null;
    int innings = 1, oversLimit = 20;
    long wickets, legalBalls, seq;
    boolean complete;                                 // when true, score() reports the innings as complete

    SimFixture() { this(SimulatorProperties.defaults()); }

    SimFixture(SimulatorProperties p) {
        props = p;
        svc.scoreFn = id -> {
            if (!time.inTask()) return StubBallService.view(id, innings, wickets, legalBalls, oversLimit, seq);   // control plane: no side effects
            long t0 = time.ms();
            long d = durationFn.apply(tick);
            time.advance(d * MS);
            startsMs.add(t0);
            endsMs.add(t0 + d);
            RuntimeException f = scoreFailure.apply(tick);
            if (f != null) { tick++; throw f; }
            var v = StubBallService.view(id, innings, complete ? 10 : wickets, complete ? 0 : legalBalls, oversLimit, seq);
            return v;
        };
        svc.recordFn = (id, in) -> {
            RuntimeException f = recordFailure.apply(tick);
            tick++;
            if (f != null) throw f;
            inputs.add(in);
            successEndsMs.add(endsMs.get(endsMs.size() - 1));
            seq++;
            legalBalls++;
            return StubBallService.ball(id, seq, in.innings() == null ? innings : in.innings(), in);
        };
        sim = new MatchSimulator(svc, p, time, (LongSupplier) time);
    }

    void runForMs(long ms) { time.runForMs(ms); }
    SimulationStatus status() { return sim.status(ID); }
}
