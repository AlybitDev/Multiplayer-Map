package dev.alybit.multiplayermap.server;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Small fixed-window, per-client rate limiter. Keeps memory bounded by evicting inactive
 * windows once the table grows past a threshold.
 */
public final class RateLimiter {
    private static final long WINDOW_MILLIS = 60_000L;
    private static final int PRUNE_THRESHOLD = 4096;

    private final int limitPerMinute;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private volatile long lastPruneMillis;

    public RateLimiter(int limitPerMinute) {
        if (limitPerMinute < 1) {
            throw new IllegalArgumentException("limitPerMinute must be at least 1");
        }
        this.limitPerMinute = limitPerMinute;
    }

    public record Decision(boolean allowed, long retryAfterSeconds) {
    }

    public Decision check(String clientKey, long nowMillis) {
        pruneIfNeeded(nowMillis);
        Window updated = windows.compute(clientKey, (key, window) -> {
            if (window == null || nowMillis - window.windowStart >= WINDOW_MILLIS) {
                return new Window(nowMillis, 1);
            }
            return new Window(window.windowStart, window.count + 1);
        });
        if (updated.count <= limitPerMinute) {
            return new Decision(true, 0);
        }
        long remainingMillis = WINDOW_MILLIS - (nowMillis - updated.windowStart);
        long retryAfter = Math.max(1L, (remainingMillis + 999L) / 1000L);
        return new Decision(false, retryAfter);
    }

    private void pruneIfNeeded(long nowMillis) {
        if (windows.size() < PRUNE_THRESHOLD || nowMillis - lastPruneMillis < WINDOW_MILLIS) {
            return;
        }
        lastPruneMillis = nowMillis;
        windows.entrySet().removeIf(entry -> nowMillis - entry.getValue().windowStart >= WINDOW_MILLIS);
    }

    private record Window(long windowStart, int count) {
    }
}
