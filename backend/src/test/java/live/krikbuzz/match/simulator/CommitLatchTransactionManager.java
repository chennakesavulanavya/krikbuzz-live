package live.krikbuzz.match.simulator;

import jakarta.persistence.EntityManagerFactory;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

/**
 * Test-only transaction manager that can park the next WRITE commit on a latch, either before the database commit
 * (the ball is inserted but not visible to anybody else) or, as a negative control, right after it. Read-only
 * transactions (the dispatcher's polling, handshakes) are never held.
 */
public class CommitLatchTransactionManager extends JpaTransactionManager {
    public enum Mode { HOLD_BEFORE_COMMIT, COMMIT_THEN_HOLD }

    public static final class Hold {
        final Mode mode;
        public final CountDownLatch entered = new CountDownLatch(1);
        public final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean claimed = new AtomicBoolean();
        Hold(Mode mode) { this.mode = mode; }
    }

    private volatile Hold armed;

    public CommitLatchTransactionManager(EntityManagerFactory emf) { super(emf); }

    /** The next write transaction to reach commit is held. */
    public Hold arm(Mode mode) {
        Hold h = new Hold(mode);
        armed = h;
        return h;
    }

    @Override protected void doCommit(DefaultTransactionStatus status) {
        Hold h = armed;
        if (h != null && !status.isReadOnly() && h.claimed.compareAndSet(false, true)) {
            armed = null;
            if (h.mode == Mode.HOLD_BEFORE_COMMIT) {
                h.entered.countDown();
                await(h);
                super.doCommit(status);
            } else {
                super.doCommit(status);
                h.entered.countDown();
                await(h);
            }
            return;
        }
        super.doCommit(status);
    }

    private static void await(Hold h) {
        try {
            if (!h.release.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("commit hold was never released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
