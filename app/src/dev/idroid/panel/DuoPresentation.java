// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.util.Log;
import android.view.View;

import androidx.window.extensions.WindowExtensions;
import androidx.window.extensions.WindowExtensionsProvider;
import androidx.window.extensions.area.ExtensionWindowAreaPresentation;
import androidx.window.extensions.area.ExtensionWindowAreaStatus;
import androidx.window.extensions.area.WindowAreaComponent;
import androidx.window.extensions.core.util.function.Consumer;

/**
 * Optional AndroidX Window Extensions v3. Ask only for the built-in rear
 * display. Never use the first presentation display, which may be a TV.
 * A rejected request leaves the ordinary one-screen handoff untouched.
 */
final class DuoPresentation {
    interface Content {
        View create(Context context);
    }

    static DuoPresentation listen(Activity activity, Content content) {
        try {
            WindowExtensions extensions = WindowExtensionsProvider.getWindowExtensions();
            if (extensions == null || extensions.getVendorApiLevel() < 3) {
                Log.i("iDroid", "Duo rear display requires Window Extensions v3");
                return null;
            }
            WindowAreaComponent area = extensions.getWindowAreaComponent();
            if (area == null) {
                Log.i("iDroid", "Duo display areas unavailable on this device");
                return null;
            }
            return new DuoPresentation(activity, content, area);
        } catch (LinkageError | RuntimeException unavailable) {
            Log.i("iDroid", "Duo rear display unavailable: " + unavailable.getClass().getSimpleName());
            return null;
        }
    }

    private final Activity activity;
    private final Content content;
    private final WindowAreaComponent area;
    private final Consumer<ExtensionWindowAreaStatus> status;
    private int generation;
    private boolean available, requested, attempted, pending, closed;

    private DuoPresentation(Activity activity, Content content, WindowAreaComponent area) {
        this.activity = activity;
        this.content = content;
        this.area = area;
        status = value -> activity.runOnUiThread(() -> {
            if (closed) return;
            int state = value.getWindowAreaStatus();
            Log.i("iDroid", "Duo rear presentation status " + state);
            available = state == WindowAreaComponent.STATUS_AVAILABLE;
            startIfAvailable();
        });
        area.addRearDisplayPresentationStatusListener(status);
    }

    void show(boolean show) {
        if (closed) return;
        requested = show;
        if (show) startIfAvailable();
        else {
            attempted = false;
            end();
        }
    }

    private void startIfAvailable() {
        if (closed || !requested || attempted || pending || !available || activity.isFinishing()
                || activity.isInPictureInPictureMode() || activity.isInMultiWindowMode()) return;
        int session = ++generation;
        attempted = pending = true;
        try {
            area.startRearDisplayPresentationSession(activity, state ->
                    activity.runOnUiThread(() -> update(session, state)));
        } catch (LinkageError | RuntimeException unavailable) {
            pending = false;
            Log.i("iDroid", "Duo rear presentation declined: " + unavailable.getClass().getSimpleName());
        }
    }

    private void update(int session, int state) {
        if (closed || !pending || session != generation) return;
        if (state == WindowAreaComponent.SESSION_STATE_INACTIVE) {
            pending = false;
        } else if (state == WindowAreaComponent.SESSION_STATE_ACTIVE) {
            try {
                ExtensionWindowAreaPresentation presentation = area.getRearDisplayPresentation();
                if (presentation != null && requested && !activity.isDestroyed()) {
                    View view = content.create(presentation.getPresentationContext());
                    if (view != null) {
                        presentation.setPresentationView(view);
                        return;
                    }
                }
            } catch (LinkageError | RuntimeException unavailable) {
                Log.i("iDroid", "Duo rear display went away", unavailable);
            }
            end();
        }
    }

    private void end() {
        if (!pending) return;
        pending = false;
        ++generation;
        try {
            area.endRearDisplayPresentationSession();
        } catch (LinkageError | RuntimeException gone) {
            // The platform can end a session first when the device folds.
        }
    }

    void close() {
        closed = true;
        end();
        try {
            area.removeRearDisplayPresentationStatusListener(status);
        } catch (LinkageError | RuntimeException gone) {
            // The activity is already leaving.
        }
    }
}
