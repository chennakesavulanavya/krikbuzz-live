package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** C2: terminal frames, idle-gated wake-up, bounded close escalation. Subscribers are wired like MatchHub wires them. */
class TerminalFrameTest {
    static final int GRACE = 300;
    static final Subscriber.Limits TERMINAL = new Subscriber.Limits(1000, 1000, 500, 60_000, GRACE);
    static final Subscriber.Limits LEGACY = new Subscriber.Limits(1000, 1000, 500, 60_000);

    /** Records everything a socket would see, who wrote it, and whether a write ever ran on an interrupted thread. */
    static class Sink implements OutboundSink {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());   // "w:<type>" / "c:<code>:<text>"
        final CopyOnWriteArrayList<Thread> writers = new CopyOnWriteArrayList<>();
        final AtomicInteger concurrent = new AtomicInteger(), maxConcurrent = new AtomicInteger(), interruptedWrites = new AtomicInteger();
        final AtomicInteger interruptsSeenWhileBlocked = new AtomicInteger();
        volatile CountDownLatch block;                       // a stalled peer; released by close() like a closed session
        volatile Predicate<String> failOn = m -> false;

        @Override
        public void write(String json) throws Exception {
            writers.add(Thread.currentThread());
            if (Thread.currentThread().isInterrupted()) interruptedWrites.incrementAndGet();
            int c = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(c, Math::max);
            try {
                CountDownLatch b = block;
                if (b != null && FakeSink.parse(json).get("type").asText().equals("ball")) {
                    while (!b.await(20, TimeUnit.MILLISECONDS)) { /* uninterruptible-in-effect: an interrupt would be counted */ }
                } else {
                    java.util.concurrent.locks.LockSupport.parkNanos(20_000);              // a short real write
                }
                if (Thread.currentThread().isInterrupted()) interruptedWrites.incrementAndGet();
                if (failOn.test(json)) throw new java.io.IOException("broken pipe");
                events.add("w:" + FakeSink.parse(json).get("type").asText());
            } catch (InterruptedException e) {
                interruptsSeenWhileBlocked.incrementAndGet();
                throw e;
            } finally {
                concurrent.decrementAndGet();
            }
        }

        @Override
        public void close(int code, String reason) {
            events.add("c:" + code + ":" + reason);
            CountDownLatch b = block;
            if (b != null) b.countDown();                    // closing the session frees a blocked writer
        }

        List<String> snap() { synchronized (events) { return new ArrayList<>(events); } }
        long closes() { return snap().stream().filter(e -> e.startsWith("c:")).count(); }
        long errorFrames() { return snap().stream().filter(e -> e.equals("w:error")).count(); }
    }

    final FakeFeed feed = new FakeFeed();
    final WsMessages codec = new WsMessages(new ObjectMapper());
    final List<Thread> created = new CopyOnWriteArrayList<>();
    final LinkedBlockingQueue<FailureReason> failures = new LinkedBlockingQueue<>();
    final AtomicInteger callbacks = new AtomicInteger();
    final List<Thread> closers = new CopyOnWriteArrayList<>();
    final List<CountDownLatch> latches = new CopyOnWriteArrayList<>();

    Subscriber sub(Sink sink, Subscriber.Limits limits) {
        return new Subscriber("m", 0, feed, codec, sink, limits, r -> { Thread t = Thread.ofVirtual().unstarted(r); created.add(t); return t; },
                (s, reason) -> {
                    callbacks.incrementAndGet();
                    failures.add(reason);
                    if (reason.closeCode > 0) {
                        Thread t = Thread.ofVirtual().unstarted(() -> {
                            try { s.closeSink(reason); } catch (RuntimeException ignored) { }
                        });
                        closers.add(t);
                        t.start();
                    }
                });
    }

    Subscriber live(Sink sink, Subscriber.Limits limits) {
        Subscriber s = sub(sink, limits);
        s.start();
        assertTrue(Await.until(() -> s.state() == Subscriber.State.LIVE, 3000), "subscriber reaches LIVE");
        return s;
    }

    @AfterEach
    void noLeaks() throws Exception {
        for (CountDownLatch l : latches) l.countDown();
        for (Thread t : created) if (t.isAlive() || t.getState() != Thread.State.NEW) t.join(5000);
        for (Thread t : closers) t.join(5000);
        for (Thread t : created) assertFalse(t.isAlive(), "leaked thread " + t);
        for (Thread t : closers) assertFalse(t.isAlive(), "leaked closer " + t);
    }

    static FailureReason[] withFrame() {
        return java.util.Arrays.stream(FailureReason.values()).filter(r -> r.errorCode != null).toArray(FailureReason[]::new);
    }

    @Test
    void everyReasonWithAPublicCodeEndsWithItsFrameThenTheCloseFrame() throws Exception {
        for (FailureReason r : withFrame()) {
            Sink sink = new Sink();
            Subscriber s = live(sink, TERMINAL);
            s.fail(r);
            assertTrue(Await.until(() -> sink.closes() == 1, 3000), r.name());
            assertEquals(List.of("w:error", "c:" + r.closeCode + ":" + r.closeText),
                    sink.snap().subList(sink.snap().size() - 2, sink.snap().size()), r.name());
            assertEquals(1, sink.errorFrames(), r.name());
        }
    }

    @Test
    void terminalFrameCarriesThePublicCode() throws Exception {
        List<String> frames = new ArrayList<>();
        Sink sink = new Sink() {
            @Override public void write(String json) throws Exception { super.write(json); frames.add(json); }
        };
        Subscriber s = live(sink, TERMINAL);
        s.fail(FailureReason.BUFFER_OVERFLOW);
        assertTrue(Await.until(() -> sink.closes() == 1, 3000));
        assertEquals(codec.error(ErrorCode.SLOW_CONSUMER), frames.get(frames.size() - 1));
        assertEquals("c:1013:overflow", sink.snap().get(sink.snap().size() - 1));
    }

    @Test
    void sendErrorAndClientClosedCarryNoFrame() throws Exception {
        Sink broken = new Sink();
        feed.commit(1);
        broken.failOn = m -> true;
        Subscriber s = sub(broken, TERMINAL);
        s.start();
        assertEquals(FailureReason.SEND_ERROR, failures.poll(3, TimeUnit.SECONDS));
        assertTrue(Await.until(() -> broken.closes() == 1, 3000));
        assertEquals(0, broken.errorFrames());

        Sink gone = new Sink();
        Subscriber g = live(gone, TERMINAL);
        g.close();
        assertEquals(FailureReason.CLIENT_CLOSED, failures.poll(3, TimeUnit.SECONDS));
        Thread.sleep(GRACE + 100);
        assertEquals(0, gone.closes());
        assertEquals(0, gone.errorFrames());
    }

    @Test
    void onlyTheWriterThreadEverWrites() throws Exception {
        feed.commitRange(1, 50);
        Sink sink = new Sink();
        Subscriber s = live(sink, TERMINAL);
        assertTrue(Await.until(() -> sink.snap().size() >= 50, 3000));
        s.fail(FailureReason.SLOW_CONSUMER);
        assertTrue(Await.until(() -> sink.closes() == 1, 3000));
        Thread writer = created.get(0);
        for (Thread t : sink.writers) assertSame(writer, t);
        assertEquals(1, sink.maxConcurrent.get());
    }

    @Test
    void concurrentFailuresYieldOneFrameOneCallbackOneClose() throws Exception {
        for (int round = 0; round < 20; round++) {
            Sink sink = new Sink();
            int cb = callbacks.get();
            Subscriber s = live(sink, TERMINAL);
            FailureReason[] rs = withFrame();
            CountDownLatch go = new CountDownLatch(1);
            List<Thread> ts = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                FailureReason r = rs[i % rs.length];
                Thread t = Thread.ofPlatform().start(() -> { try { go.await(); } catch (InterruptedException e) { return; } s.fail(r); });
                ts.add(t);
            }
            go.countDown();
            for (Thread t : ts) t.join();
            assertTrue(Await.until(() -> sink.closes() >= 1, 3000));
            Thread.sleep(30);
            assertEquals(1, sink.errorFrames());
            assertEquals(1, sink.closes());
            assertEquals(cb + 1, callbacks.get());
        }
    }

    @Test
    void noBallAfterTheTerminalFrameAndNoWriteOnAnInterruptedThread() throws Exception {
        for (int round = 0; round < 15; round++) {
            Sink sink = new Sink();
            feed.commitRange(1, 300);
            Subscriber s = sub(sink, TERMINAL);
            s.start();
            Thread.sleep(round % 4);                          // fail at varying points: idle, mid-replay, mid-send
            s.fail(FailureReason.SLOW_CONSUMER);
            assertTrue(Await.until(() -> sink.closes() == 1, 5000));
            List<String> ev = sink.snap();
            int err = ev.indexOf("w:error");
            if (err >= 0) assertEquals(ev.size() - 2, err, "terminal frame is the last write, then the close");
            assertEquals(0, sink.interruptedWrites.get(), "never interrupted during sink.write");
            assertEquals(0, sink.interruptsSeenWhileBlocked.get());
        }
    }

    @Test
    void idleWriterIsWokenAndWritesTheFrameWellInsideTheGrace() throws Exception {
        Sink sink = new Sink();
        Subscriber s = live(sink, TERMINAL);
        long t0 = System.nanoTime();
        s.fail(FailureReason.FEED_ERROR);
        assertTrue(Await.until(() -> sink.closes() == 1, 3000));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms < GRACE, "closed before grace expiry, took " + ms);
        assertEquals(1, sink.errorFrames());
        assertTrue(Await.until(() -> !created.get(0).isAlive(), 1000));
    }

    @Test
    void takeInterruptRaceNeverLosesTheFrameOrInterruptsAWrite() throws Exception {
        for (int i = 0; i < 200; i++) {
            Sink sink = new Sink();
            Subscriber s = live(sink, TERMINAL);
            s.offer(new Frame(1, codec.ball(FakeFeed.view(1))));   // keep the writer near the take/write boundary
            s.fail(FailureReason.SLOW_CONSUMER);
            assertTrue(Await.until(() -> sink.closes() == 1, 3000), "round " + i);
            assertEquals(0, sink.interruptedWrites.get(), "round " + i);
            assertTrue(sink.errorFrames() <= 1);
        }
    }

    @Test
    void anExternalInterruptOfTheWriterFailsAsInternal() throws Exception {
        Sink sink = new Sink();
        Subscriber s = live(sink, TERMINAL);
        s.writerThread().interrupt();
        assertEquals(FailureReason.INTERNAL, failures.poll(3, TimeUnit.SECONDS));
        assertTrue(Await.until(() -> sink.closes() == 1, 3000));
        assertEquals(1, sink.errorFrames());
        assertEquals("c:1011:internal", sink.snap().get(sink.snap().size() - 1));
    }

    @Test
    void graceZeroIsTheLegacyBehaviour() throws Exception {
        Sink sink = new Sink();
        sink.block = new CountDownLatch(1);
        latches.add(sink.block);
        feed.commit(1);
        Subscriber s = sub(sink, LEGACY);
        s.start();
        Thread w = null;
        assertTrue(Await.until(() -> s.writerThread() != null && sink.concurrent.get() == 1, 3000));
        w = s.writerThread();
        s.fail(FailureReason.SLOW_CONSUMER);
        assertTrue(Await.until(() -> !s.writerThread().isAlive(), 3000), "legacy: the blocked writer is interrupted at once");
        assertEquals(1, sink.interruptsSeenWhileBlocked.get());
        assertEquals(0, sink.errorFrames());
        s.closeSink(FailureReason.SLOW_CONSUMER);                // synchronous and immediate, no join
        assertTrue(sink.snap().contains("c:1013:slow_consumer"));
    }

    @Test
    void graceExpiryClosesTheSessionWithoutInterruptingTheWriter() throws Exception {
        Sink sink = new Sink();
        CountDownLatch gate = new CountDownLatch(1);
        // The writer stays blocked through the whole grace. This fake sink frees it when close() is called; a real Tomcat
        // send is NOT freed by close() (see StalledPeerGraceIntegrationTest), only by the send timeout.
        sink.block = gate;
        latches.add(gate);
        feed.commit(1);
        Subscriber s = sub(sink, TERMINAL);
        s.start();
        assertTrue(Await.until(() -> sink.concurrent.get() == 1, 3000));
        long t0 = System.nanoTime();
        s.fail(FailureReason.SLOW_CONSUMER);
        assertTrue(Await.until(() -> sink.closes() == 1, 5000));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms >= GRACE - 50, "waited about the grace first, took " + ms);
        assertTrue(ms < GRACE + 3000, "bounded, took " + ms);
        assertEquals(0, sink.interruptsSeenWhileBlocked.get(), "no interrupt after grace expiry");
        assertEquals(0, sink.interruptedWrites.get());
        assertTrue(Await.until(() -> !created.get(0).isAlive(), 3000), "the fake sink frees its writer on close()");
        assertEquals(1, sink.closes());
    }

    @Test
    void aNewWriterIsNeverJoined() throws Exception {
        Sink sink = new Sink();
        class Boom extends Thread {
            Boom(Runnable r) { super(r); }
            @Override public synchronized void start() { throw new IllegalStateException("cannot start"); }
        }
        Subscriber s = new Subscriber("m", 0, feed, codec, sink, TERMINAL, Boom::new, (x, r) -> failures.add(r));
        assertThrows(IllegalStateException.class, s::start);
        s.fail(FailureReason.START_FAILED);
        long t0 = System.nanoTime();
        s.closeSink(FailureReason.START_FAILED);                  // would throw IllegalThreadStateException / wait the grace if joined
        assertTrue((System.nanoTime() - t0) / 1_000_000 < GRACE / 2);
        assertEquals(List.of("c:1011:internal"), sink.snap());    // closed immediately, no frames
    }

    @Test
    void aFailedTerminalWriteStillCleansUpExactlyOnce() throws Exception {
        Sink sink = new Sink();
        sink.failOn = m -> m.contains("\"error\"");
        Subscriber s = live(sink, TERMINAL);
        int cb = callbacks.get();
        s.fail(FailureReason.SLOW_CONSUMER);
        assertTrue(Await.until(() -> sink.closes() == 1, 3000));
        Thread.sleep(50);
        assertEquals(cb + 1, callbacks.get(), "no second failure callback");
        assertEquals(FailureReason.SLOW_CONSUMER, s.failure());
        assertEquals(1, sink.closes());
    }

    @Test
    void oneSubscribersFailureDoesNotTouchAHealthyOne() throws Exception {
        Sink a = new Sink(), b = new Sink();
        Subscriber sa = live(a, TERMINAL), sb = live(b, TERMINAL);
        sa.fail(FailureReason.SLOW_CONSUMER);
        assertTrue(Await.until(() -> a.closes() == 1, 3000));
        assertEquals(Subscriber.State.LIVE, sb.state());
        assertEquals(0, b.closes());
        assertEquals(0, b.errorFrames());
        sb.close();
    }
}
