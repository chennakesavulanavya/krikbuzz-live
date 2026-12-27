package live.krikbuzz.ws;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Dispatcher + subscriber behaviour with an in-memory database and the real writer/replay threads. */
class BroadcastCoreTest {

    @Test void committedBallIsDetectedAndBroadcast() throws Exception {
        Rig r = new Rig(0, 100);
        FakeSink sink = new FakeSink();
        r.start(0, sink, Rig.DEFAULT);
        assertTrue(sink.awaitCount(1, 5000));                         // "live"
        r.feed.commit(1);
        assertEquals(1, r.channel.drainOnce());
        assertTrue(sink.awaitCount(2, 5000));
        assertEquals(List.of("live", "ball"), sink.types());
        var ball = FakeSink.parse(sink.messages().get(1)).get("ball");
        assertEquals(1, ball.get("seq").asLong());
        assertEquals("Bat", ball.get("batter").asText());
        assertEquals(1, r.channel.cursor());
    }

    @Test void multipleBallsAreDeliveredInAscendingOrder() throws Exception {
        Rig r = new Rig(0, 7);                                        // page smaller than the batch: several pages per drain
        FakeSink sink = new FakeSink();
        r.start(0, sink, Rig.DEFAULT);
        assertTrue(sink.awaitCount(1, 5000));
        r.feed.commitRange(1, 25);
        while (r.channel.drainOnce() > 0) { /* drain all pages */ }
        assertTrue(sink.awaitCount(26, 5000));
        assertEquals(Rig.range(1, 25), sink.seqs());
    }

    @Test void duplicateDeliveryIsSuppressed() throws Exception {
        Rig r = new Rig(0, 100);
        FakeSink sink = new FakeSink();
        Subscriber s = r.start(0, sink, Rig.DEFAULT);
        assertTrue(sink.awaitCount(1, 5000));
        s.offer(r.frame(1));
        s.offer(r.frame(1));                                          // same ball again
        s.offer(r.frame(2));
        s.offer(r.frame(1));                                          // stale ball
        assertTrue(sink.awaitCount(3, 5000));
        assertEquals(List.of(1L, 2L), sink.seqs());
        assertEquals(2, s.duplicatesDropped());
        assertEquals(2, s.sentSeq());
    }

    @Test void dispatcherHoldsItsCursorAtASequenceGapAndNeverSkips() throws Exception {
        Rig r = new Rig(0, 100);
        FakeSink sink = new FakeSink();
        r.start(0, sink, Rig.DEFAULT);
        assertTrue(sink.awaitCount(1, 5000));
        r.feed.commit(1, 2, 4);                                       // 3 is missing
        assertEquals(2, r.channel.drainOnce());
        assertEquals(2, r.channel.cursor());
        assertEquals(0, r.channel.drainOnce());                       // still stuck, still not skipping
        assertTrue(r.channel.gapStalls() >= 2);
        assertTrue(sink.awaitCount(3, 5000));
        assertEquals(List.of(1L, 2L), sink.seqs());
        r.feed.commit(3);                                             // the gap fills
        assertEquals(2, r.channel.drainOnce());                       // 3 then 4
        assertTrue(sink.awaitCount(5, 5000));
        assertEquals(List.of(1L, 2L, 3L, 4L), sink.seqs());
    }

    @Test void subscriberThatSeesAGapReadsTheMissingRangeFromTheDatabase() throws Exception {
        Rig r = new Rig(0, 100);
        FakeSink sink = new FakeSink();
        Subscriber s = r.start(0, sink, Rig.DEFAULT);
        assertTrue(sink.awaitCount(1, 5000));
        r.feed.commit(1);
        r.channel.drainOnce();
        assertTrue(sink.awaitCount(2, 5000));
        r.feed.commit(2, 3, 4, 5);
        s.offer(r.frame(5));                                          // 2..4 never offered: gap
        assertTrue(sink.awaitCount(2 + 4 + 1, 5000));                 // balls 2..5 + a new "live"
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), sink.seqs());
        assertEquals(1, s.gapRecoveries());
        assertEquals(Subscriber.State.LIVE, s.state());
    }

    @Test void twoMatchesDispatchIndependently() throws Exception {
        Rig a = new Rig(0, 100), b = new Rig(0, 100);
        FakeSink sa = new FakeSink(), sb = new FakeSink();
        a.start(0, sa, Rig.DEFAULT);
        b.start(0, sb, Rig.DEFAULT);
        assertTrue(sa.awaitCount(1, 5000) && sb.awaitCount(1, 5000));
        a.feed.commit(1, 2, 4);                                       // A stalls at a gap
        a.channel.drainOnce();
        b.feed.commitRange(1, 3);
        assertEquals(3, b.channel.drainOnce());                       // B is unaffected by A's stall
        assertTrue(sb.awaitCount(4, 5000));
        assertEquals(List.of(1L, 2L, 3L), sb.seqs());
        assertEquals(List.of(1L, 2L), sa.seqs());
        assertEquals(2, a.channel.cursor());
        assertEquals(3, b.channel.cursor());
    }

    @Test void everySubscriberReceivesTheSameCommittedBallsAsIdenticalMessages() throws Exception {
        Rig r = new Rig(0, 100);
        List<FakeSink> sinks = List.of(new FakeSink(), new FakeSink(), new FakeSink(), new FakeSink(), new FakeSink());
        for (FakeSink s : sinks) r.start(0, s, Rig.DEFAULT);
        for (FakeSink s : sinks) assertTrue(s.awaitCount(1, 5000));
        r.feed.commitRange(1, 12);
        r.channel.drainOnce();
        for (FakeSink s : sinks) assertTrue(s.awaitCount(13, 5000));
        for (FakeSink s : sinks) {
            assertEquals(Rig.range(1, 12), s.seqs());
            assertEquals(sinks.get(0).messages(), s.messages(), "byte-identical stream for every client");
        }
    }

    @Test void disconnectingOneSubscriberDoesNotAffectTheOthers() throws Exception {
        Rig r = new Rig(0, 100);
        FakeSink s1 = new FakeSink(), s2 = new FakeSink(), s3 = new FakeSink();
        r.start(0, s1, Rig.DEFAULT);
        Subscriber leaving = r.start(0, s2, Rig.DEFAULT);
        r.start(0, s3, Rig.DEFAULT);
        for (FakeSink s : List.of(s1, s2, s3)) assertTrue(s.awaitCount(1, 5000));
        r.feed.commit(1);
        r.channel.drainOnce();
        for (FakeSink s : List.of(s1, s2, s3)) assertTrue(s.awaitCount(2, 5000));
        leaving.close();
        assertEquals(FailureReason.CLIENT_CLOSED, r.awaitFailure(1000));
        assertEquals(2, r.channel.subscribers().size());
        r.feed.commitRange(2, 6);
        r.channel.drainOnce();
        assertTrue(s1.awaitCount(7, 5000) && s3.awaitCount(7, 5000));
        assertEquals(Rig.range(1, 6), s1.seqs());
        assertEquals(Rig.range(1, 6), s3.seqs());
        assertEquals(List.of(1L), s2.seqs(), "the departed client receives nothing further");
        assertTrue(s2.closes.isEmpty(), "no close frame is sent to a client that already left");
    }

    @Test void dispatcherKeepsItsCursorWhenTheDatabaseFails() {
        Rig r = new Rig(5, 100);
        r.feed.commitRange(1, 7);
        r.feed.beforeRead = () -> { throw new IllegalStateException("db down"); };
        assertThrows(IllegalStateException.class, r.channel::drainOnce);
        assertEquals(5, r.channel.cursor(), "cursor must not move on a failed read");
        r.feed.beforeRead = () -> {};
        assertEquals(2, r.channel.drainOnce());
        assertEquals(7, r.channel.cursor());
    }

    @Test void realDispatcherThreadDeliversCommitsWithoutManualDraining() throws Exception {
        Rig r = new Rig(0, 100);
        FakeSink sink = new FakeSink();
        r.start(0, sink, Rig.DEFAULT);
        assertTrue(sink.awaitCount(1, 5000));
        r.channel.start();                                            // poll thread, 5 ms in tests
        try {
            r.feed.commitRange(1, 10);
            assertTrue(sink.awaitCount(11, 5000));
            assertEquals(Rig.range(1, 10), sink.seqs());
        } finally {
            r.channel.stop();
        }
    }
}
