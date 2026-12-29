// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** Motion samples can lead the display callback, skip angles or reverse. */
public final class DuoFoldTest {
    private static long nanos;
    private static boolean angle(DuoFold fold, float value) {
        return fold.angle(value, nanos += 200_000_000L);
    }
    private static void expect(DuoFold fold, int display, int target) {
        if (fold.display() != display || fold.target() != target || fold.predicting() != (display != target))
            throw new AssertionError(fold.display() + "/" + fold.target() + " expected " + display + "/" + target);
    }

    public static void main(String[] args) {
        firstGesture();
        DuoFold fold = new DuoFold(0);
        angle(fold, 180);
        expect(fold, 0, 0);
        fold.mode(1);
        if (fold.rotation(0) != 0) throw new AssertionError("initial portrait cover");
        angle(fold, 35); // resume half open
        if (fold.overlap()) throw new AssertionError("cover is already primary");
        angle(fold, 50);
        expect(fold, 1, 1);
        angle(fold, 1);
        angle(fold, 5);
        expect(fold, 1, 1);
        if (fold.depth <= 0) throw new AssertionError("no initial focus change");
        angle(fold, 16);
        if (fold.rotation(1) != 1) throw new AssertionError("unknown panel rotation");
        fold.mode(0); // display temporarily unavailable
        expect(fold, 1, 2);
        angle(fold, 2);
        expect(fold, 1, 1);
        angle(fold, 15);
        fold.mode(2);
        expect(fold, 2, 2);
        if (fold.rotation(3) != 3) throw new AssertionError("inner landscape");
        angle(fold, 20); // last sample from the other side
        expect(fold, 2, 2);
        if (fold.arrival(nanos) > .1f || fold.arrival(nanos + 150_000_000L) != 1)
            throw new AssertionError("stalled arrival");
        if (fold.angle(179, nanos - 20)) throw new AssertionError("out of order sample");
        angle(fold, 178);
        if (fold.overlap()) throw new AssertionError("open flat");
        angle(fold, 89);
        if (!fold.overlap()) throw new AssertionError("no dual display interval");
        expect(fold, 2, 2);
        angle(fold, 30);
        expect(fold, 2, 1);
        if (fold.rotation(3) != 0) throw new AssertionError("cover must keep its own rotation");
        angle(fold, 68); // change one's mind
        expect(fold, 2, 2);
        if (fold.rotation(1) != 1) throw new AssertionError("physical rotation wins");
        angle(fold, 20);
        if (fold.overlap()) throw new AssertionError("release before closing");
        expect(fold, 2, 1);
        fold.reset(); // no mode change by the deadline
        angle(fold, 15);
        expect(fold, 2, 2);
        fold.mode(1); // late callback, without another hinge report
        expect(fold, 1, 1);
        if (angle(fold, Float.NaN) || angle(fold, -1) || angle(fold, 360) || fold.depth != 0)
            throw new AssertionError("invalid hinge angle");
        angle(fold, 0);
        angle(fold, 179); // skipped all intermediate samples
        expect(fold, 1, 2);
        if (fold.rotation(0) != 1) throw new AssertionError("inner must keep its own rotation");
        fold.mode(2);
        fold.mode(1);
        fold.mode(2);
        expect(fold, 2, 2);
        angle(fold, 178);
        for (int d : new int[]{159, 135, 104}) fold.angle(d, nanos += 40_000_000L);
        expect(fold, 2, 1);
        fold.angle(118, nanos += 30_000_000L);
        expect(fold, 2, 2);
        float cover = 1398f / 2034, inner = 2670f / 1878;
        if (DuoFold.widthOnPlane(inner, cover) != 2 || DuoFold.heightOnPlane(inner, cover) != 1
                || Math.abs(DuoFold.widthOnPlane(cover, inner) - .5f) > .025f
                || DuoFold.heightOnPlane(cover, inner) != 1)
            throw new AssertionError("fixed side alignment");

        fold.mode(1);
        angle(fold, 0);
        // It can take more than a second to reach the host mode change.
        for (int d : new int[]{7, 12, 16, 23, 28, 36, 45, 53, 61}) {
            angle(fold, d);
            expect(fold, 1, 2);
            if (fold.remainingMillis(nanos) != DuoFold.STALL_MS)
                throw new AssertionError("expired in motion");
        }
        angle(fold, 60);
        angle(fold, 61);
        if (fold.remainingMillis(nanos + 130_000_000L) != 0)
            throw new AssertionError("noise kept an unconfirmed switch alive");
        angle(fold, 49);
        expect(fold, 1, 1);
        if (fold.remainingMillis(nanos) != 0) throw new AssertionError("timer after reversal");
        fold.mode(2);
        angle(fold, 179);
        for (int d : new int[]{35, 30, 20, 16, 13, 4}) {
            angle(fold, d);
            expect(fold, 2, 1);
            if (fold.remainingMillis(nanos) == 0) throw new AssertionError("slow close");
        }
        fold.mode(1);
        if (fold.remainingMillis(nanos) != 0) throw new AssertionError("timer after confirmation");
    }

    private static void firstGesture() {
        DuoFold fold = new DuoFold(1);
        // The sensor sent its only closed sample while the guest was booting.
        fold.prime(0, ++nanos);
        fold.prime(Float.NaN, ++nanos);
        fold.prime(40, nanos - 2);
        expect(fold, 1, 1);
        angle(fold, 12);
        expect(fold, 1, 2);
        // Both endpoint events precede their corresponding mode callbacks.
        angle(fold, 180);
        fold.mode(2);
        angle(fold, 34);
        expect(fold, 2, 1);
        angle(fold, 0);
        fold.mode(1);
        angle(fold, 10);
        expect(fold, 1, 2);

        fold = new DuoFold(2);
        fold.prime(180, ++nanos);
        fold.prime(95, ++nanos); // stopped halfway before the first frame
        angle(fold, 37);
        expect(fold, 2, 2);
        fold.prime(179, ++nanos);
        angle(fold, 38);
        expect(fold, 2, 1);
    }
}
