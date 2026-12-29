// SPDX-License-Identifier: GPL-3.0-or-later
// Compile-time declarations from the public AndroidX window/extensions API (vendor level 3).
package androidx.window.extensions.area;

public interface ExtensionWindowAreaPresentation {
    android.content.Context getPresentationContext();
    void setPresentationView(android.view.View view);
}
