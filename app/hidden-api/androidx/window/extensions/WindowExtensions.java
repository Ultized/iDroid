// SPDX-License-Identifier: GPL-3.0-or-later
// Compile-time declarations from the public AndroidX window/extensions API (vendor level 3).
package androidx.window.extensions;

public interface WindowExtensions {
    int getVendorApiLevel();
    androidx.window.extensions.area.WindowAreaComponent getWindowAreaComponent();
}
