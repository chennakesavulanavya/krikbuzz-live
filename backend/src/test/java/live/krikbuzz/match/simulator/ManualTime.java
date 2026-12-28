package live.krikbuzz.match.simulator;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Manual monotonic clock plus a deterministic {@link TickScheduler}: nothing runs until the test advances time. */
final class ManualTime implements TickScheduler, LongSupplier {
    static final long MS = 1_000_000L;

    private final AtomicLong now = new AtomicLong();
    private final PriorityQueue<Entry> queue = new PriorityQueue<>();
    private final List<Entry> all = new ArrayList<>();
    private long seq;
    private volatile boolean inTask;

    private final class Entry implements Comparable<Entry>, Handle {
        final long due, order;
        final Runnable task;
        boolean cancelled;
        Entry(long due, long order, Runnable task) { this.due = due; this.order = order; this.task = task; }
        @Override public int compareTo(Entry o) { return due != o.due ? Long.compare(due, o.due) : Long.compare(order, o.order); }
        @Override public void cancel() { synchronized (ManualTime.this) { cancelled = true; queue.remove(this); } }
    }

    @Override public long getAsLong() { return now.get(); }
    long ms() { return now.get() / MS; }
    void advance(long nanos) { now.addAndGet(nanos); }

    @Override public synchronized Handle schedule(Runnable task, long delayNanos) {
        Entry e = new Entry(now.get() + Math.max(0, delayNanos), seq++, task);
        queue.add(e);
        all.add(e);
        return e;
    }

    synchronized int pending() { return queue.size(); }
    synchronized int scheduledEver() { return all.size(); }

    /** Runs every task due at or before {@code limitNanos} (a task may schedule the next one), then sets the clock to the limit. */
    void runUntil(long limitNanos) {
        while (true) {
            Entry e;
            synchronized (this) {
                e = queue.peek();
                if (e == null || e.due > limitNanos) break;
                queue.poll();
                if (e.cancelled) continue;
                if (now.get() < e.due) now.set(e.due);
            }
            runTask(e);
        }
        if (now.get() < limitNanos) now.set(limitNanos);
    }

    private void runTask(Entry e) {
        inTask = true;
        try { e.task.run(); } finally { inTask = false; }
    }

    /** True while a scheduled task (a simulator tick) is executing, as opposed to a control-plane call such as start(). */
    boolean inTask() { return inTask; }

    void runForMs(long ms) { runUntil(now.get() + ms * MS); }

    /** Runs the first (stale) task ever scheduled even if it was cancelled: used to prove a cancelled timer is harmless. */
    void forceRunScheduled(int index) { runTask(all.get(index)); }
}
