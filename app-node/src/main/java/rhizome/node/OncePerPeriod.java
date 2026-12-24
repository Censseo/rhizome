package rhizome.node;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lets one event per key through per period, for a log line that a peer would otherwise repeat every
 * sync round: the first one is worth a warning, the next ones only repeat it. At most {@code maxKeys}
 * keys are kept, the oldest forgotten first, so a peer table that churns cannot grow it; a forgotten
 * key may warn again before its period is over. Thread-safe.
 */
final class OncePerPeriod {

    private final long periodMs;
    private final Map<String, Long> lastAllowed;

    OncePerPeriod(long periodMs, int maxKeys) {
        if (periodMs <= 0 || maxKeys <= 0) {
            throw new IllegalArgumentException("period and key bound must be positive");
        }
        this.periodMs = periodMs;
        this.lastAllowed = new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                return size() > maxKeys;
            }
        };
    }

    /** True, and remembered, when {@code key} was not let through within one period before {@code nowMs}. */
    synchronized boolean allow(String key, long nowMs) {
        Long last = lastAllowed.get(key);
        if (last != null && nowMs - last < periodMs) {
            return false;
        }
        lastAllowed.remove(key); // re-inserted last, so the eviction order follows the last warning
        lastAllowed.put(key, nowMs);
        return true;
    }

    synchronized int size() {
        return lastAllowed.size();
    }
}
