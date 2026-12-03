import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Fraud rules checked before a payment leaves an account.
 *
 * 1. Velocity: an account may start at most MAX_PAYMENTS_PER_WINDOW payments in any
 *    WINDOW_MILLIS. A burst of payments is a common sign of a stolen account being drained.
 * 2. Unusual amount: once an account has HISTORY_NEEDED past payments, a payment above
 *    UNUSUAL_MULTIPLIER times its median recent payment (and above UNUSUAL_MIN_AMOUNT) is held.
 *
 * review() checks and records in one step under a per-account lock, so concurrent payments
 * from the same account cannot slip past the velocity limit together. Blocked payments are
 * not recorded, so hitting the limit does not extend it.
 */
public class FraudGuard {

    public enum Decision { ALLOW, BLOCK_VELOCITY, BLOCK_UNUSUAL_AMOUNT }

    static final int MAX_PAYMENTS_PER_WINDOW = 5;
    static final long WINDOW_MILLIS = 60_000;
    static final int HISTORY_NEEDED = 5;
    static final int HISTORY_KEPT = 20;
    static final double UNUSUAL_MULTIPLIER = 5;
    static final double UNUSUAL_MIN_AMOUNT = 200;

    private final LongSupplier clock;
    private final Map<Long, History> histories = new ConcurrentHashMap<>();

    public FraudGuard() {
        this(System::currentTimeMillis);
    }

    /** The clock is injectable so tests can move time forward without sleeping. */
    FraudGuard(LongSupplier clock) {
        this.clock = clock;
    }

    public Decision review(long accountId, double amount) {
        History history = histories.computeIfAbsent(accountId, id -> new History());
        long now = clock.getAsLong();
        synchronized (history) {
            while (!history.times.isEmpty() && now - history.times.peekFirst() >= WINDOW_MILLIS) {
                history.times.pollFirst();
            }
            if (history.times.size() >= MAX_PAYMENTS_PER_WINDOW) {
                return Decision.BLOCK_VELOCITY;
            }
            if (history.amounts.size() >= HISTORY_NEEDED
                    && amount > UNUSUAL_MIN_AMOUNT
                    && amount > UNUSUAL_MULTIPLIER * median(history.amounts)) {
                return Decision.BLOCK_UNUSUAL_AMOUNT;
            }
            history.times.addLast(now);
            history.amounts.addLast(amount);
            if (history.amounts.size() > HISTORY_KEPT) {
                history.amounts.pollFirst();
            }
            return Decision.ALLOW;
        }
    }

    static String message(Decision decision) {
        switch (decision) {
            case BLOCK_VELOCITY:
                return "Payment held: too many payments in the last minute. Please wait and try again.";
            case BLOCK_UNUSUAL_AMOUNT:
                return "Payment held: this amount is much larger than your usual payments.";
            default:
                return "";
        }
    }

    private static double median(Deque<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    private static final class History {
        final Deque<Long> times = new ArrayDeque<>();
        final Deque<Double> amounts = new ArrayDeque<>();
    }
}
