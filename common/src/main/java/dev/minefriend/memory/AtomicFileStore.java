package dev.minefriend.memory;

import dev.minefriend.Constants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;

/**
 * Crash-safe UTF-8 file persistence with {@code .tmp} + {@code ATOMIC_MOVE}, {@code .bak} backup fallback recovery,
 * and single-thread coalesced asynchronous writes for hot 20Hz server paths.
 */
public final class AtomicFileStore {

    private static final ConcurrentHashMap<Path, Object> FILE_LOCKS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Path, String> PENDING_WRITES = new ConcurrentHashMap<>();
    private static final Set<Path> SCHEDULED = ConcurrentHashMap.newKeySet();
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "minefriend-disk-io");
        t.setDaemon(true);
        return t;
    });

    private AtomicFileStore() {}

    public static void writeUtf8Atomic(Path target, String content) throws IOException {
        if (target == null) return;
        Path abs = target.toAbsolutePath().normalize();
        Object lock = FILE_LOCKS.computeIfAbsent(abs, p -> new Object());
        String data = content != null ? content : "";

        synchronized (lock) {
            Path parent = abs.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }

            if (Files.exists(abs)) {
                try {
                    if (Files.size(abs) > 0L) {
                        Path bak = abs.resolveSibling(abs.getFileName().toString() + ".bak");
                        Files.copy(abs, bak, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException ignored) {
                }
            }

            Path tmp = abs.resolveSibling(abs.getFileName().toString() + ".tmp");
            Files.writeString(tmp, data, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    public static void writeUtf8Async(Path target, String content) {
        if (target == null) return;
        Path abs = target.toAbsolutePath().normalize();
        PENDING_WRITES.put(abs, content != null ? content : "");
        if (SCHEDULED.add(abs)) {
            IO_EXECUTOR.execute(() -> drainPath(abs));
        }
    }

    private static void drainPath(Path abs) {
        Object lock = FILE_LOCKS.computeIfAbsent(abs, p -> new Object());
        while (true) {
            SCHEDULED.remove(abs);
            synchronized (lock) {
                String latest = PENDING_WRITES.remove(abs);
                if (latest != null) {
                    try {
                        writeUtf8Atomic(abs, latest);
                    } catch (IOException e) {
                        Constants.LOG.warn("Async atomic write failed for {}", abs.getFileName(), e);
                    }
                }
            }
            if (!PENDING_WRITES.containsKey(abs) || !SCHEDULED.add(abs)) {
                break;
            }
        }
    }

    public static void flush(Path target) {
        if (target == null) return;
        Path abs = target.toAbsolutePath().normalize();
        Object lock = FILE_LOCKS.computeIfAbsent(abs, p -> new Object());
        synchronized (lock) {
            String pending = PENDING_WRITES.remove(abs);
            if (pending != null) {
                try {
                    writeUtf8Atomic(abs, pending);
                } catch (IOException e) {
                    Constants.LOG.warn("Flush failed for {}", abs.getFileName(), e);
                }
            }
        }
    }

    public static void flushAll() {
        Set<Path> paths = new LinkedHashSet<>(PENDING_WRITES.keySet());
        paths.addAll(FILE_LOCKS.keySet());
        for (Path p : paths) {
            flush(p);
        }
    }

    public static String readStringWithBackupFallback(Path target, Predicate<String> validator) {
        if (target == null) return null;
        Path abs = target.toAbsolutePath().normalize();
        if (Files.exists(abs)) {
            try {
                String primary = Files.readString(abs, StandardCharsets.UTF_8);
                if (validator == null || validator.test(primary)) {
                    return primary;
                }
            } catch (Exception ignored) {
            }
        }

        Path bak = abs.resolveSibling(abs.getFileName().toString() + ".bak");
        if (Files.exists(bak)) {
            try {
                String backup = Files.readString(bak, StandardCharsets.UTF_8);
                if (validator == null || validator.test(backup)) {
                    Constants.LOG.warn("Recovered corrupted {} from .bak backup", abs.getFileName());
                    return backup;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }
}
