// SPDX-License-Identifier: GPL-3.0-or-later
// Compile-time declarations from the public AndroidX window/extensions API (vendor level 3).
package androidx.window.extensions.area;

import androidx.window.extensions.core.util.function.Consumer;

public interface WindowAreaComponent {
    int STATUS_AVAILABLE = 2;
    int SESSION_STATE_ACTIVE = 1;
    int SESSION_STATE_INACTIVE = 0;

    void addRearDisplayPresentationStatusListener(Consumer<ExtensionWindowAreaStatus> listener);
    void removeRearDisplayPresentationStatusListener(Consumer<ExtensionWindowAreaStatus> listener);
    void startRearDisplayPresentationSession(android.app.Activity activity, Consumer<Integer> callback);
    ExtensionWindowAreaPresentation getRearDisplayPresentation();
    void endRearDisplayPresentationSession();
}
