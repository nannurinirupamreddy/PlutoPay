import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Checks for FraudGuard, run with scripts/check.sh.
 *
 * Uses a fake clock so time can move forward instantly.
 */
public class FraudChecks {

    private static final long ACCOUNT = 700_000_000_001L;
    private static final long OTHER_ACCOUNT = 700_000_000_002L;
    private static final long SECOND = 1_000;

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        blocksBurstsOfPayments();
        velocityWindowSlides();
        accountsAreIndependent();
        holdsUnusuallyLargePayments();
        allowsLargePaymentsForBigSpenders();
        concurrentPaymentsCannotBeatTheLimit();

        if (failures > 0) {
            System.out.println(failures + " fraud check(s) failed");
            System.exit(1);
        }
        System.out.println("All fraud checks passed");
    }

    private static void blocksBurstsOfPayments() {
        AtomicLong now = new AtomicLong(0);
        FraudGuard guard = new FraudGuard(now::get);
        for (int i = 0; i < FraudGuard.MAX_PAYMENTS_PER_WINDOW; i++) {
            check(guard.review(ACCOUNT, 20) == FraudGuard.Decision.ALLOW, "allows payment " + (i + 1) + " of a burst");
            now.addAndGet(SECOND);
        }
        check(guard.review(ACCOUNT, 20) == FraudGuard.Decision.BLOCK_VELOCITY,
                "holds payment " + (FraudGuard.MAX_PAYMENTS_PER_WINDOW + 1) + " inside one minute");
    }

    private static void velocityWindowSlides() {
        AtomicLong now = new AtomicLong(0);
        FraudGuard guard = new FraudGuard(now::get);
        for (int i = 0; i < FraudGuard.MAX_PAYMENTS_PER_WINDOW; i++) {
            guard.review(ACCOUNT, 20);
        }
        now.set(FraudGuard.WINDOW_MILLIS - 1);
        check(guard.review(ACCOUNT, 20) == FraudGuard.Decision.BLOCK_VELOCITY, "still holds 1 ms before the window ends");
        now.set(FraudGuard.WINDOW_MILLIS);
        check(guard.review(ACCOUNT, 20) == FraudGuard.Decision.ALLOW,
                "allows again once the window passes (held payments are not counted)");
    }

    private static void accountsAreIndependent() {
        FraudGuard guard = new FraudGuard(() -> 0);
        for (int i = 0; i < FraudGuard.MAX_PAYMENTS_PER_WINDOW; i++) {
            guard.review(ACCOUNT, 20);
        }
        check(guard.review(OTHER_ACCOUNT, 20) == FraudGuard.Decision.ALLOW, "one account's burst does not block another");
    }

    private static void holdsUnusuallyLargePayments() {
        AtomicLong now = new AtomicLong(0);
        FraudGuard guard = new FraudGuard(now::get);
        check(guard.review(ACCOUNT, 5_000) == FraudGuard.Decision.ALLOW, "allows a large first payment (no history yet)");
        now.addAndGet(FraudGuard.WINDOW_MILLIS);
        for (int i = 0; i < FraudGuard.HISTORY_NEEDED; i++) {
            guard.review(ACCOUNT, 40);
            now.addAndGet(FraudGuard.WINDOW_MILLIS);
        }
        // Median of the last 6 payments (5,000 then five 40s) is 40, so 5x is 200.
        check(guard.review(ACCOUNT, 1_000) == FraudGuard.Decision.BLOCK_UNUSUAL_AMOUNT,
                "holds 1,000 when payments are usually 40");
        check(guard.review(ACCOUNT, 199) == FraudGuard.Decision.ALLOW, "allows 199 (under the 200 minimum for this rule)");
    }

    private static void allowsLargePaymentsForBigSpenders() {
        AtomicLong now = new AtomicLong(0);
        FraudGuard guard = new FraudGuard(now::get);
        for (int i = 0; i < FraudGuard.HISTORY_NEEDED; i++) {
            guard.review(ACCOUNT, 300);
            now.addAndGet(FraudGuard.WINDOW_MILLIS);
        }
        check(guard.review(ACCOUNT, 1_000) == FraudGuard.Decision.ALLOW, "allows 1,000 when payments are usually 300");
    }

    /**
     * 2,000 rounds; in each, 8 threads pass a barrier together and each tries one payment from
     * the same account at the same instant. Exactly 5 may succeed every round. Without the
     * per-account lock this fails, because two threads can both see 4 recent payments.
     */
    private static void concurrentPaymentsCannotBeatTheLimit() throws Exception {
        int threads = 8, rounds = 2_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        int badRounds = 0;
        for (int r = 0; r < rounds; r++) {
            FraudGuard guard = new FraudGuard(() -> 0);
            for (int i = 0; i < FraudGuard.MAX_PAYMENTS_PER_WINDOW - 1; i++) {
                guard.review(ACCOUNT, 20);
            }
            CyclicBarrier together = new CyclicBarrier(threads);
            AtomicInteger allowed = new AtomicInteger();
            List<Future<?>> attempts = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                attempts.add(pool.submit(() -> {
                    together.await();
                    if (guard.review(ACCOUNT, 20) == FraudGuard.Decision.ALLOW) {
                        allowed.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> attempt : attempts) {
                attempt.get(10, TimeUnit.SECONDS);
            }
            if (allowed.get() != 1) {
                badRounds++;
            }
        }
        pool.shutdown();
        check(badRounds == 0, "exactly 1 of " + threads + " simultaneous payments allowed at the limit, in all "
                + rounds + " rounds (" + badRounds + " bad)");
    }

    private static void check(boolean ok, String name) {
        System.out.println((ok ? "  PASS  " : "  FAIL  ") + name);
        if (!ok) {
            failures++;
        }
    }
}
