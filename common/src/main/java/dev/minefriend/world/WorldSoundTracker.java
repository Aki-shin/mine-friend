package dev.minefriend.world;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe per-dimension ring buffer capturing world sounds (steps, explosions, creepers,
 * portals, block interactions) so companions have real spatial hearing.
 */
public final class WorldSoundTracker {

    public record RecordedSound(
            String soundId,
            String source,
            double x,
            double y,
            double z,
            float volume,
            float pitch,
            long timestampMs
    ) {}

    public static final int MAX_SOUNDS_PER_DIM = 64;
    public static final long MAX_AGE_MS = 15_000L;

    private static final ConcurrentHashMap<String, ArrayDeque<RecordedSound>> BY_DIM = new ConcurrentHashMap<>();

    private WorldSoundTracker() {}

    public static void record(
            String dimensionId,
            String soundId,
            String source,
            double x,
            double y,
            double z,
            float volume,
            float pitch
    ) {
        record(dimensionId, soundId, source, x, y, z, volume, pitch, System.currentTimeMillis());
    }

    public static void record(
            String dimensionId,
            String soundId,
            String source,
            double x,
            double y,
            double z,
            float volume,
            float pitch,
            long nowMs
    ) {
        if (dimensionId == null || dimensionId.isBlank() || soundId == null || soundId.isBlank()) {
            return;
        }
        String src = (source == null || source.isBlank()) ? "neutral" : source;
        ArrayDeque<RecordedSound> deque = BY_DIM.computeIfAbsent(dimensionId, k -> new ArrayDeque<>(MAX_SOUNDS_PER_DIM));
        RecordedSound entry = new RecordedSound(soundId, src, x, y, z, volume, pitch, nowMs);
        synchronized (deque) {
            pruneExpiredLocked(deque, nowMs);
            while (deque.size() >= MAX_SOUNDS_PER_DIM) {
                deque.pollFirst();
            }
            deque.addLast(entry);
        }
    }

    public static List<RecordedSound> query(
            String dimensionId,
            double x,
            double y,
            double z,
            int maxAgeMs,
            double maxDist,
            int maxResults
    ) {
        return query(dimensionId, x, y, z, maxAgeMs, maxDist, maxResults, System.currentTimeMillis());
    }

    public static List<RecordedSound> query(
            String dimensionId,
            double x,
            double y,
            double z,
            int maxAgeMs,
            double maxDist,
            int maxResults,
            long nowMs
    ) {
        if (dimensionId == null || dimensionId.isBlank()) {
            return Collections.emptyList();
        }
        ArrayDeque<RecordedSound> deque = BY_DIM.get(dimensionId);
        if (deque == null) {
            return Collections.emptyList();
        }
        long ageLimit = Math.max(100L, Math.min(MAX_AGE_MS, maxAgeMs));
        double distLimit = Math.max(1.0, Math.min(96.0, maxDist));
        double distLimitSq = distLimit * distLimit;
        int limit = Math.max(1, Math.min(MAX_SOUNDS_PER_DIM, maxResults));

        List<RecordedSound> out = new ArrayList<>(Math.min(limit, 16));
        synchronized (deque) {
            pruneExpiredLocked(deque, nowMs);
            Iterator<RecordedSound> it = deque.descendingIterator();
            while (it.hasNext() && out.size() < limit) {
                RecordedSound rec = it.next();
                if (nowMs - rec.timestampMs() > ageLimit) {
                    break;
                }
                double dx = rec.x() - x;
                double dy = rec.y() - y;
                double dz = rec.z() - z;
                double audibleRange = Math.max(16.0, rec.volume() * 16.0);
                double effLimit = Math.min(distLimit, audibleRange);
                if (dx * dx + dy * dy + dz * dz <= effLimit * effLimit) {
                    out.add(rec);
                }
            }
        }
        return out;
    }

    private static void pruneExpiredLocked(ArrayDeque<RecordedSound> deque, long nowMs) {
        while (!deque.isEmpty() && (nowMs - deque.peekFirst().timestampMs()) > MAX_AGE_MS) {
            deque.pollFirst();
        }
    }

    public static void clearAll() {
        BY_DIM.clear();
    }
}
