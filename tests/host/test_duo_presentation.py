# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the rear-display handoff without a particular vendor's Window Extensions."""

from pathlib import Path
import subprocess
import tempfile
import unittest


APP = Path(__file__).resolve().parents[2] / "app"
EXTENSIONS = APP / "hidden-api/androidx/window/extensions"
STUBS = {
    "android.content.Context": "public class Context {}",
    "android.view.View": "public class View {}",
    "android.util.Log": "public class Log { public static int i(String tag, String msg, Throwable... t) { return 0; } }",
    "android.app.Activity": """
        public class Activity extends android.content.Context {
            public boolean multi;
            public boolean isFinishing() { return false; }
            public boolean isDestroyed() { return false; }
            public boolean isInPictureInPictureMode() { return false; }
            public boolean isInMultiWindowMode() { return multi; }
            public void runOnUiThread(Runnable r) { r.run(); }
        }
    """,
    "androidx.window.extensions.WindowExtensionsProvider": """
        public class WindowExtensionsProvider {
            public static WindowExtensions instance;
            public static WindowExtensions getWindowExtensions() { return instance; }
        }
    """,
}

TEST = """
import android.app.Activity;
import android.content.Context;
import android.view.View;
import androidx.window.extensions.*;
import androidx.window.extensions.area.*;
import androidx.window.extensions.core.util.function.Consumer;

public class RearDisplayTest implements WindowExtensions, WindowAreaComponent, ExtensionWindowAreaPresentation {
    private int level = 3, starts, ends, views;
    private boolean deny;
    private Consumer<ExtensionWindowAreaStatus> status;
    private Consumer<Integer> callback;
    public int getVendorApiLevel() { return level; }
    public WindowAreaComponent getWindowAreaComponent() { return this; }
    public void addRearDisplayPresentationStatusListener(Consumer<ExtensionWindowAreaStatus> listener) {
        status = listener;
    }
    public void removeRearDisplayPresentationStatusListener(Consumer<ExtensionWindowAreaStatus> listener) {
        assert status == listener;
        status = null;
    }
    public void startRearDisplayPresentationSession(Activity activity, Consumer<Integer> listener) {
        starts++;
        if (deny) throw new SecurityException();
        callback = listener;
    }
    public void endRearDisplayPresentationSession() { ends++; }
    public ExtensionWindowAreaPresentation getRearDisplayPresentation() { return this; }
    public Context getPresentationContext() { return new Context(); }
    public void setPresentationView(View view) { views++; }

    private void exercise() {
        Activity a = new Activity();
        DuoPresentation.Content content = c -> new View();
        assert DuoPresentation.listen(a, content) == null;
        WindowExtensionsProvider.instance = this;
        level = 2;
        assert DuoPresentation.listen(a, content) == null;
        level = 3;
        DuoPresentation rear = DuoPresentation.listen(a, content);
        rear.show(true);
        status.accept(() -> 0);
        assert starts == 0;
        a.multi = true;
        status.accept(() -> STATUS_AVAILABLE);
        assert starts == 0;
        a.multi = false;

        // A refused request may be retried on the next gesture, never per frame.
        deny = true;
        rear.show(true);
        rear.show(true);
        assert starts == 1 && ends == 0 && views == 0;
        rear.show(false);
        deny = false;
        rear.show(true);
        Consumer<Integer> stale = callback;
        rear.show(false);
        rear.show(true);
        stale.accept(SESSION_STATE_ACTIVE);
        stale.accept(SESSION_STATE_INACTIVE);
        assert starts == 3 && ends == 1 && views == 0;
        callback.accept(SESSION_STATE_ACTIVE);
        assert views == 1;

        // The OS closed the session first. Do not restart or end it twice.
        callback.accept(SESSION_STATE_INACTIVE);
        rear.show(true);
        rear.show(false);
        assert starts == 3 && ends == 1;
        rear.show(true);
        Consumer<ExtensionWindowAreaStatus> late = status;
        rear.close();
        late.accept(() -> STATUS_AVAILABLE);
        callback.accept(SESSION_STATE_ACTIVE);
        assert status == null && starts == 4 && ends == 2 && views == 1;
    }

    public static void main(String[] args) { new RearDisplayTest().exercise(); }
}
"""


class DuoPresentationTest(unittest.TestCase):
    def test_session_lifecycle(self):
        with tempfile.TemporaryDirectory() as temp:
            out = Path(temp)
            sources = [p for p in EXTENSIONS.rglob("*.java") if p.name != "WindowExtensionsProvider.java"]
            sources.append(APP / "src/dev/idroid/panel/DuoPresentation.java")
            for name, code in {**STUBS, "dev.idroid.panel.RearDisplayTest": TEST}.items():
                package, _, cls = name.rpartition(".")
                source = out / (cls + ".java")
                source.write_text(f"// SPDX-License-Identifier: GPL-3.0-or-later\npackage {package};\n{code}\n",
                                  encoding="utf-8")
                sources.append(source)
            subprocess.run(["javac", "--release", "8", "-Xlint:-options", "-d", out, *sources],
                           check=True, timeout=30)
            subprocess.run(["java", "-ea", "-cp", out, "dev.idroid.panel.RearDisplayTest"],
                           check=True, timeout=15)


if __name__ == "__main__":
    unittest.main()
