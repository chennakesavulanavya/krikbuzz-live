package live.krikbuzz.ws;

import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Registry of per-match dispatchers. A channel exists only while it has subscribers. Registering a subscriber and
 * removing an empty channel both happen inside ConcurrentHashMap.compute, so a registration can never be lost to a
 * concurrent removal; the compute functions perform no I/O and never block.
 */
@Component
public class MatchHub {
    private static final Logger log = LoggerFactory.getLogger(MatchHub.class);
    private static final long NO_CURSOR = -1;

    private final BallFeedReader reader;
    private final WsMessages codec;
    private final WsProperties props;
    private final ConcurrentHashMap<String, MatchChannel> channels = new ConcurrentHashMap<>();
    private final ThreadFactory subscriberThreads;
    private final ThreadFactory closerThreads;
    private volatile boolean shuttingDown;

    @org.springframework.beans.factory.annotation.Autowired
    public MatchHub(BallFeedReader reader, WsMessages codec, WsProperties props) {
        this(reader, codec, props, Thread.ofVirtual().name("ws-sub-", 0).factory());
    }

    /** Package-private so tests can inject a failing thread factory. */
    MatchHub(BallFeedReader reader, WsMessages codec, WsProperties props, ThreadFactory subscriberThreads) {
        this(reader, codec, props, subscriberThreads, Thread.ofVirtual().name("ws-close-", 0).factory());
    }

    /** Package-private so tests can observe every writer, replay and closer thread the hub creates. */
    MatchHub(BallFeedReader reader, WsMessages codec, WsProperties props, ThreadFactory subscriberThreads, ThreadFactory closerThreads) {
        this.closerThreads = closerThreads;
        this.reader = reader;
        this.codec = codec;
        this.props = props;
        this.subscriberThreads = subscriberThreads;
    }

    /**
     * Registers first, then starts replay: any ball committed from this point on reaches the subscriber's buffer, and
     * any ball committed before it is found by the replay read. Starting a channel reads its cursor from the database.
     */
    Subscriber subscribe(String matchId, long since, OutboundSink sink) {
        if (shuttingDown) throw new IllegalStateException("WebSocket hub is shutting down");
        Subscriber.Limits limits = new Subscriber.Limits(props.outboundQueueCapacity(), props.handoffBufferCapacity(),
                props.pageSize(), props.sendStallTimeoutMs(), props.terminalGraceMs());
        Subscriber sub = new Subscriber(matchId, since, reader, codec, sink, limits, subscriberThreads, this::onFailure);
        while (true) {
            long cursor = channels.containsKey(matchId) ? NO_CURSOR : reader.lastSeq(matchId);   // I/O outside compute
            AtomicBoolean registered = new AtomicBoolean();
            channels.compute(matchId, (id, ch) -> {
                if (ch == null) {
                    if (cursor == NO_CURSOR) return null;           // removed since we looked: go round again
                    ch = new MatchChannel(id, reader, codec, props.pageSize(), props.pollIntervalMs(), cursor, this::onChannelDeath);
                    ch.start();
                }
                ch.register(sub);
                registered.set(true);
                return ch;
            });
            if (registered.get()) break;
        }
        // shutdown() raises the flag BEFORE it walks the channels, so a registration it could not see is seen here.
        if (shuttingDown) {
            sub.fail(FailureReason.SHUTDOWN);                  // unregisters, removes the channel if empty, closes the sink
            throw new IllegalStateException("WebSocket hub is shutting down");
        }
        boolean started = false;
        try {
            sub.start();
            started = true;
        } finally {
            if (!started) sub.fail(FailureReason.START_FAILED);  // no orphaned registration, channel or dispatcher; error propagates
        }
        return sub;
    }

    private void onFailure(Subscriber sub, FailureReason reason) {
        channels.computeIfPresent(sub.matchId(), (id, ch) -> {
            // Only act if the subscriber really belonged to THIS channel; it may belong to an older, already removed one,
            // in which case a healthy replacement channel must be left alone.
            if (ch.unregister(sub) && ch.isEmpty()) {
                ch.stop();
                return null;
            }
            return ch;
        });
        if (reason.closeCode > 0) {
            closerThreads.newThread(() -> {                                  // never close on a dispatcher/writer thread
                try {
                    sub.closeSink(reason);
                } catch (RuntimeException e) {                               // cleanup above already happened, exactly once
                    log.debug("Closing the session of a failed subscriber failed: {}", e.toString());
                }
            }).start();
        }
    }

    /** A dispatcher thread ended without being stopped: unregister the dead channel and fail everyone on it. */
    private void onChannelDeath(MatchChannel dead) {
        channels.computeIfPresent(dead.matchId(), (id, cur) -> cur == dead ? null : cur);   // removed first, then...
        for (Subscriber s : dead.subscribers()) s.fail(FailureReason.FEED_ERROR);          // ...the snapshot misses nobody
    }

    public int channelCount() { return channels.size(); }

    public boolean hasChannel(String matchId) { return channels.containsKey(matchId); }

    /** Test seam (package-private): the subscribers currently registered for a match; empty if it has no channel. */
    List<Subscriber> subscribersOf(String matchId) {
        MatchChannel ch = channels.get(matchId);
        return ch == null ? List.of() : ch.subscribers();
    }

    public int subscriberCount(String matchId) {
        MatchChannel ch = channels.get(matchId);
        return ch == null ? 0 : ch.subscribers().size();
    }

    @PreDestroy
    void shutdown() {
        shuttingDown = true;                                   // first: new subscribe() calls are rejected from now on
        for (MatchChannel ch : List.copyOf(channels.values())) {
            ch.stop();
            for (Subscriber s : ch.subscribers()) s.fail(FailureReason.SHUTDOWN);
        }
    }
}
