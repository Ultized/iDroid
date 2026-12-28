// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** A hinge predicts a handoff. Only a display mode change confirms one. */
final class DuoFold {
    private int display, prediction;
    private boolean armed;
    private float previous = Float.NaN;
    private long sampleTime;
    private int closing;
    private final int[] turns = {-1, -1, -1};
    float depth;

    DuoFold(int display) {
        this.display = display;
    }

    int display() { return display; }
    int target() { return prediction != 0 ? prediction : display; }
    boolean predicting() { return prediction != 0; }

    // Before the mode callback Android still reports the departing display's
    // rotation. The other panel can have a different natural orientation.
    int rotation(int host) {
        if (!predicting()) turns[display] = host;
        return turns[target()] < 0 ? host : turns[target()];
    }

    boolean mode(int surface) {
        if (surface == 0 || surface == display) return false;
        display = surface;
        reset();
        return true;
    }

    void reset() {
        prediction = 0;
        armed = false;
        previous = Float.NaN;
        closing = 0;
        sampleTime = 0;
        depth = 0;
    }

    // No preselection when resuming half open, on a stationary hinge, or
    // while Android is still reporting the final samples from the other panel.
    boolean angle(float degrees, long nanos) {
        if (!(degrees >= 0 && degrees <= 180) || degrees == previous || display == 0
                || nanos <= sampleTime) return false;
        float delta = degrees - previous;
        long dt = nanos - sampleTime;
        closing = sampleTime > 0 && dt > 0 && dt < 120_000_000L &&
                delta * -1e9f > 210f * dt ? closing + 1 : 0;
        sampleTime = nanos;
        previous = degrees;
        boolean opening = display == 1;
        if (opening ? degrees <= 3 : degrees >= 165) {
            armed = true;
            prediction = 0;
            depth = 0;
        } else if (armed) {
            depth = opening ? ease((degrees - 3) / 52) : ease((165 - degrees) / 117);
            // A fast, sustained close gives the destination time to lay out
            // during the gesture. At reading speed wait until almost closed.
            if (opening) {
                if (degrees >= 6 && delta > 0) prediction = 2;
                if (degrees < 5) prediction = 0;
            } else {
                if (degrees <= (closing >= 3 ? 108 : 42) && delta < 0) prediction = 1;
                if (degrees > 63 && delta > 2) prediction = 0;
            }
        }
        return true;
    }

    // The display may light up before the hinge has come to rest. Track that
    // last part of the motion, letting go promptly if samples stop arriving.
    float arrival(long nanos) {
        if (sampleTime == 0 || predicting()) return 1;
        float t = display == 2 ? (previous - 15) / 150 : (55 - previous) / 52;
        return Math.max(ease(t), ease((nanos - sampleTime) / 135_000_000f));
    }

    static float ease(float t) {
        t = Math.max(0, Math.min(1, t));
        return t * t * (3 - 2 * t);
    }

    // Match the short edge of the open display to the long edge of
    // the cover. The fixed half then lines up without rotating the text.
    static float widthOnPlane(float viewAspect, float imageAspect) {
        float fit = viewAspect / imageAspect;
        return fit > 1.5f ? Math.min(2, fit) : Math.min(1, fit);
    }

    static float heightOnPlane(float viewAspect, float imageAspect) {
        float fit = imageAspect / viewAspect;
        return fit < 2f / 3 ? 1 : Math.min(1, fit);
    }
}
