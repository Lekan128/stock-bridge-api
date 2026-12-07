package com.procurepal_services.stock_bridge_api.client;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * How often one address may ask whether a Business ID is free (BusinessIds): enough for a person
 * typing a name and trying a few, not for walking through every ID there is. Same in-process design
 * as {@link SignupRateLimiter}: per instance, forgotten on restart, a backstop.
 */
@Component
public class BusinessIdCheckLimiter {

    static final int LIMIT = 60;
    static final Duration WINDOW = Duration.ofMinutes(10);
    private static final int SWEEP_THRESHOLD = 10_000;

    private final Map<String, Deque<Instant>> recent = new ConcurrentHashMap<>();

    /** Records one check, or says how long to wait without recording it. */
    public synchronized Duration tryAcquire(String clientIp) {
        Instant now = Instant.now();
        Instant cutoff = now.minus(WINDOW);
        if (recent.size() > SWEEP_THRESHOLD) {
            recent.entrySet().removeIf(entry -> entry.getValue().isEmpty() || !entry.getValue().peekLast().isAfter(cutoff));
        }
        Deque<Instant> history = recent.computeIfAbsent(clientIp == null ? "unknown" : clientIp, key -> new ArrayDeque<>());
        while (!history.isEmpty() && !history.peekFirst().isAfter(cutoff)) {
            history.pollFirst();
        }
        if (history.size() >= LIMIT) {
            Duration wait = Duration.between(cutoff, history.peekFirst());
            return wait.isNegative() || wait.isZero() ? Duration.ofSeconds(1) : wait;
        }
        history.addLast(now);
        return Duration.ZERO;
    }
}
