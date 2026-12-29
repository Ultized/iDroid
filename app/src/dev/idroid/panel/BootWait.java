// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Timing decisions for guest startup and shutdown. */
final class BootWait {
    private BootWait() {}

    // A boot shown through the readiness timeout may never have a home-ready marker.
    // A replacement connection to that boot should show it immediately.
    static boolean panelReady(boolean connected, boolean ready, boolean bootShown,
                              long connectedMs, long timeoutMs) {
        return connected && (ready || bootShown || connectedMs >= timeoutMs);
    }

    // Duo may send several black frames while the second scene is being
    // arranged. Probe only changed scanouts, keeping no image across calls.
    // A failed read or an intentionally dark screen must not strand the splash.
    static final class DuoHome {
        static final int EDGE = 48;
        private int serial, pending;
        private long sampled = -1, sentAt;
        private boolean content;

        void reset() {
            pending = 0;
            sampled = -1;
            content = false;
        }

        boolean ready(long elapsedMs) {
            return content || elapsedMs >= 15_000;
        }

        int request(long frames, long elapsedMs) {
            if (ready(elapsedMs) || (frames == 0 && elapsedMs < 3000) || frames == sampled) return 0;
            // An unavailable scanout has no payload and requests may coalesce.
            if (sampled >= 0 && elapsedMs - sentAt < (pending == 0 ? 250 : 1000)) return 0;
            sampled = frames;
            sentAt = elapsedMs;
            // Negative IDs distinguish these probes from the fold animation's pictures.
            if (++serial <= 0) serial = 1;
            pending = -serial;
            return pending;
        }

        void sample(int id, int width, int height, ByteBuffer rgba) {
            if (pending == 0 || id != pending) return;
            pending = 0;
            // Ignore the status bar, the edges and the central boot logo.
            // A fixed grid also bounds the work with an older, larger reply.
            int lit = 0;
            for (int y = 1; y < 11; ++y) {
                for (int x = 1; x < 11; ++x) {
                    if (x >= 4 && x < 8 && y >= 4 && y < 8) continue;
                    int row = (2 * y + 1) * height / 24;
                    int column = (2 * x + 1) * width / 24;
                    int i = 4 * (row * width + column);
                    int rgb = (rgba.get(i) | rgba.get(i + 1) | rgba.get(i + 2)) & 255;
                    if (rgb >= 32 && ++lit >= 4) {
                        content = true;
                        return;
                    }
                }
            }
        }
    }

    // Only the watcher that still owns the boot may consume a complete marker.
    static String rebootRequest(File marker) {
        try {
            String word = new String(Files.readAllBytes(marker.toPath()), StandardCharsets.US_ASCII).trim();
            if ("halt".equals(word) || "restart".equals(word)) return word;
        } catch (IOException ignored) {
            // launchd may not have written the marker yet.
        }
        return null;
    }

    // One automatic restart per device in three minutes. A second crash must
    // leave the failure visible even if the replacement boot never showed a frame.
    static final class DisplayRecovery {
        private long retryAt;

        boolean restart(long now) {
            if (now < retryAt) return false;
            retryAt = now + 180_000;
            return true;
        }
    }

    // Without a launchd identity we can only probe the panel. It can disappear
    // several seconds before launchd calls reboot(), or come back on its own.
    static final class PanelLoss {
        static final long GRACE_MS = 15_000;
        private long missingSince = -1;

        boolean ended(boolean answering, long now, File marker) {
            if (answering) {
                missingSince = -1;
                return false;
            }
            if (missingSince < 0) missingSince = now;
            return now - missingSince >= GRACE_MS || rebootRequest(marker) != null;
        }
    }

    /** Short boot helpers can finish well inside Android's 100 ms timed Process.waitFor poll. */
    static boolean exited(Process p, int seconds) throws InterruptedException {
        return await(p, seconds, null);
    }

    // For fwprep, wait for exit. For gpu-host, wait for its own readiness line while
    // it is still alive. Back off to the old polling interval for slow starts.
    static boolean await(Process p, int seconds, BooleanSupplier ready) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        long step = TimeUnit.MILLISECONDS.toNanos(8);
        for (;;) {
            if (ready != null && ready.getAsBoolean()) return p.isAlive();
            long left = deadline - System.nanoTime();
            if (left <= 0) return ready == null && !p.isAlive();
            if (p.waitFor(Math.min(left, step), TimeUnit.NANOSECONDS)) return ready == null;
            step = Math.min(step * 2, TimeUnit.MILLISECONDS.toNanos(100));
        }
    }

    /** Exponential reconnect delay (10 ms doubling up to maxMs) so host links attach quickly at boot. */
    static long retryDelayMs(int attempt, long maxMs) {
        if (maxMs <= 0) return 0;
        int shift = Math.max(0, Math.min(attempt, 10));
        return Math.min(10L << shift, maxMs);
    }

    /** Waits until {@code worker} exits, retrying across interrupts and restoring the interrupt flag afterwards. */
    static void joinUninterruptibly(Thread worker) {
        boolean interrupted = false;
        while (true) {
            try {
                worker.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
