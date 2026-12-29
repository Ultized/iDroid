// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.animation.ValueAnimator;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;
import android.view.View;

import java.nio.ByteBuffer;

/**
 * A fold crosses two physical displays. Keep the content plane upright while
 * the moving edge loses focus, then resolve onto the incoming scene. A single
 * small image bridges the switch. Uncover the live destination directly.
 */
@TargetApi(33)
final class DuoTransition extends View implements SensorEventListener {
    private final PanelView panel;
    private final SensorManager sensors;
    private final DuoFold fold;
    private final Paint paint = new Paint();
    private boolean listening, changing;
    private DuoPresentation rear;
    private View rearView;
    private final Runnable releaseRear = this::endRear;
    private int serial, sourceRequest, sourceTurns, origin;
    private boolean reversing, shaderFailed;
    private Image source;
    private long started, switched, finished, relaxing;
    private float depth;

    DuoTransition(PanelView panel, int surface) {
        super(panel.getContext());
        this.panel = panel;
        sensors = getContext().getSystemService(SensorManager.class);
        fold = new DuoFold(surface);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {
            if (!listening && sensors != null) {
                Sensor hinge = sensors.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE);
                if (hinge != null) listening = sensors.registerListener(this, hinge, SensorManager.SENSOR_DELAY_GAME);
                if (listening && getContext() instanceof Activity)
                    rear = DuoPresentation.listen((Activity) getContext(), this::createRear);
            }
        } else {
            stop();
        }
    }

    @Override protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    private void stop() {
        if (listening) sensors.unregisterListener(this);
        listening = false;
        reset();
        if (rear != null) rear.close();
        rear = null;
    }

    void reset() {
        fold.reset();
        removeCallbacks(cancelPrediction);
        clear();
    }

    private void endRear() {
        removeCallbacks(releaseRear);
        rearView = null;
        if (rear != null) rear.show(false);
    }

    private void syncRear() {
        if (rear == null) return;
        if (!fold.overlap() || !panel.canFold() || !isShown()) {
            endRear();
            return;
        }
        if (source == null) return;
        // Only the handoff is public on the back, never a continued mirror
        // of an application after the user has stopped moving the hinge.
        removeCallbacks(releaseRear);
        postDelayed(releaseRear, 1000);
        rear.show(true);
        if (rearView != null) rearView.invalidate();
    }

    private View createRear(Context context) {
        if (source == null || !fold.overlap() || !isShown() || !panel.canFold()) return null;
        final Image picture = source;
        final int turns = sourceTurns, from = origin;
        rearView = new View(context) {
            @Override protected void onDraw(Canvas canvas) {
                if (this != rearView || !canvas.isHardwareAccelerated()) return;
                drawImage(canvas, picture, turns, from, 1, 1 - depth, 0, 1);
            }
        };
        return rearView;
    }

    private void clear() {
        endRear();
        removeCallbacks(relax);
        paint.setShader(null);
        source = null;
        sourceRequest = 0;
        started = switched = finished = relaxing = 0;
        changing = reversing = false;
        depth = 0;
        invalidate();
    }

    private final Runnable relax = () -> {
        if (!changing) {
            relaxing = SystemClock.uptimeMillis();
            invalidate();
        }
    };
    // If the user stops before Android changes panels, return the workspace
    // to the panel still in use. A late mode notification always wins.
    private final Runnable cancelPrediction = this::cancel;
    private void cancel() {
        if (!fold.predicting()) return;
        long remaining = fold.remainingMillis(SystemClock.elapsedRealtimeNanos());
        if (remaining > 0) {
            postDelayed(cancelPrediction, remaining);
            return;
        }
        fold.reset();
        panel.syncRotation();
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    @Override public void onSensorChanged(SensorEvent event) {
        if (!listening || event.values.length == 0) return;
        if (!panel.canFold()) {
            if (!changing) fold.prime(event.values[0], event.timestamp);
            return;
        }
        int old = fold.target();
        if (!fold.angle(event.values[0], event.timestamp)) return;
        syncRear();
        if (changing && fold.predicting()) {
            depth = Math.max(depth, fold.depth);
            invalidate();
        } else if (!changing) {
            depth = fold.depth;
            if (depth > 0) {
                prepare();
                removeCallbacks(relax);
                relaxing = 0;
                postDelayed(relax, 200);
                invalidate();
            } else if (sourceRequest != 0) {
                clear();
            }
        }
        if (old != fold.target()) {
            removeCallbacks(cancelPrediction);
            if (fold.predicting()) postDelayed(cancelPrediction, DuoFold.STALL_MS);
            panel.syncRotation();
        }
    }

    private int request() {
        if (++serial <= 0) serial = 1;
        panel.requestFoldImage(serial);
        return serial;
    }

    private void prepare() {
        if (sourceRequest != 0 || shaderFailed || !isHardwareAccelerated()
                || !ValueAnimator.areAnimatorsEnabled()) return;
        sourceTurns = panel.foldTurns();
        origin = fold.display();
        sourceRequest = request();
    }

    // Called before dispatching the pose, including when no hinge sensor
    // exists or a fast close skips all intermediate sensor samples.
    int target(int physical, int current, boolean visible) {
        if (physical != 0 && physical != fold.display()) {
            if (visible && current != physical && fold.display() != 0) prepare();
            fold.mode(physical);
            if (physical == 1) endRear();
            if (changing) switched = SystemClock.uptimeMillis();
            removeCallbacks(cancelPrediction);
        }
        int target = fold.target();
        if (visible && target != 0 && current != 0 && target != current) {
            if (finished != 0) clear();
            if (!changing) {
                prepare();
                if (current != fold.display()) origin = current;
            }
            reversing = changing;
            changing = true;
            removeCallbacks(relax);
            started = SystemClock.uptimeMillis();
            switched = target == fold.display() ? started : 0;
            finished = relaxing = 0;
            invalidate();
        }
        return target;
    }

    boolean confirmed(int surface) { return fold.display() == surface; }
    int rotation(int host) { return fold.rotation(host); }

    void ready(boolean timedOut) {
        if (!changing) return;
        finished = SystemClock.uptimeMillis();
        android.util.Log.i("iDroid", "Duo panel " + fold.display() + (timedOut ? " timeout" : " ready")
                + " in " + (finished - started) + " ms, mode after "
                + (switched != 0 ? switched - started : -1) + " ms");
        if (sourceRequest == 0 || !ValueAnimator.areAnimatorsEnabled()) {
            clear();
            return;
        }
        invalidate();
        removeCallbacks(relax);
    }

    // The link reader owns the packet. Build the small blur levels there,
    // then transfer an immutable picture to the UI only for this handoff.
    void image(int request, int width, int height, ByteBuffer rgba) {
        Image image = new Image(width, height, rgba);
        post(() -> {
            if (request != sourceRequest) return;
            source = image;
            syncRear();
            invalidate();
        });
    }

    private static class Image {
        final Bitmap sharp, soft, diffuse;
        RuntimeShader shader;

        Image(int width, int height, ByteBuffer rgba) {
            sharp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            sharp.copyPixelsFromBuffer(rgba);
            soft = smaller(smaller(smaller(sharp)));
            diffuse = smaller(smaller(smaller(soft)));
        }

        private static Bitmap smaller(Bitmap in) {
            return Bitmap.createScaledBitmap(in, Math.max(1, in.getWidth() / 2),
                    Math.max(1, in.getHeight() / 2), true);
        }

        private void input(String name, Bitmap bitmap) {
            BitmapShader s = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            s.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
            shader.setInputShader(name, s);
            shader.setFloatUniform(name + "Size", bitmap.getWidth(), bitmap.getHeight());
        }

        void bind() {
            if (shader != null) return;
            shader = new RuntimeShader(FOCUS);
            input("sharp", sharp);
            input("soft", soft);
            input("diffuse", diffuse);
        }
    }

    // The moving leaf is the cover's right edge and the open screen's
    // left half. Project the stationary half onto the same content plane.
    // Outside the old picture, extend only the diffuse light at the hinge.
    private static final String FOCUS =
            "uniform shader sharp; uniform shader soft; uniform shader diffuse;\n" +
            "uniform float2 sharpSize; uniform float2 softSize; uniform float2 diffuseSize;\n" +
            "uniform float2 size; uniform float2 scale; uniform float2 axis;\n" +
            "uniform float4 pose; uniform float2 shade;\n" +
            "half4 main(float2 xy) {\n" +
            "  float2 p = xy / size - .5;\n" +
            "  float edge = clamp(dot(p, axis) + shade.x, 0., 1.);\n" +
            "  float lift = pose.z * edge * edge;\n" +
            "  float2 plane = p * scale + float2(.5 * (1. - scale.x), 0.);\n" +
            "  float beyond = smoothstep(0., .22, -.5 - plane.x);\n" +
            "  plane.x = abs(plane.x + .5) - .5;\n" +
            "  float2 uv = float2(dot(plane, pose.xy), dot(plane, float2(-pose.y, pose.x))) + .5;\n" +
            "  float blur = max(beyond, lift);\n" +
            "  half3 a = sharp.eval(uv * sharpSize).rgb;\n" +
            "  half3 b = soft.eval(uv * softSize).rgb;\n" +
            "  half3 c = diffuse.eval(uv * diffuseSize).rgb;\n" +
            "  half3 col = mix(mix(a, b, smoothstep(0., .18, blur)), c, smoothstep(.12, .98, blur));\n" +
            "  float light = (1. - .35 * lift - .33 * beyond) * (1. - shade.y);\n" +
            "  float alpha = 1. - smoothstep(.32 * edge, .65 + .35 * edge, pose.w);\n" +
            "  return half4(col * (light * alpha), alpha);\n" +
            "}";

    private void drawImage(Canvas canvas, float lift, float reveal, float opacity) {
        drawImage(canvas, source, sourceTurns, origin, fold.display(), lift, reveal, opacity);
    }

    private void drawImage(Canvas canvas, Image source, int sourceTurns, int origin, int surface,
                           float lift, float reveal, float opacity) {
        if (source == null || opacity <= 0) return;
        try {
            source.bind();
        } catch (IllegalArgumentException | IllegalStateException unsupported) {
            shaderFailed = true;
            android.util.Log.w("iDroid", "No hinge shading on this renderer", unsupported);
            clear();
            return;
        }
        float w = canvas.getWidth(), h = canvas.getHeight();
        int[] geometry = origin == 1 ? Device.DUO_OUTER : Device.DUO_INNER;
        float aspect = (sourceTurns & 1) == 0 ? (float) geometry[0] / geometry[1]
                : (float) geometry[1] / geometry[0];
        boolean crossed = origin != surface;
        float sx = crossed ? DuoFold.widthOnPlane(w / h, aspect) : 1;
        float sy = crossed ? DuoFold.heightOnPlane(w / h, aspect) : 1;
        boolean inner = surface == 2;
        RuntimeShader shader = source.shader;
        shader.setFloatUniform("size", w, h);
        shader.setFloatUniform("scale", sx, sy);
        // In portrait the inner hinge runs across the screen. Rotate the
        // lighting with the hardware, independently of the old picture.
        boolean vertical = inner ? w >= h : w < h;
        float edge = inner ? -2 : 1;
        shader.setFloatUniform("axis", vertical ? edge : 0, vertical ? 0 : -edge);
        shader.setFloatUniform("shade", inner ? 0 : .5f, crossed ? .085f * lift : 0);
        shader.setFloatUniform("pose", sourceTurns == 0 ? 1 : sourceTurns == 2 ? -1 : 0,
                sourceTurns == 1 ? -1 : sourceTurns == 3 ? 1 : 0, lift, reveal);
        paint.setShader(shader);
        paint.setAlpha(Math.round(255 * opacity));
        canvas.drawRect(0, 0, w, h, paint);
    }

    @Override protected void onDraw(Canvas canvas) {
        if (!canvas.isHardwareAccelerated() || sourceRequest == 0) return;
        long now = SystemClock.uptimeMillis();
        if (!changing) {
            float release = relaxing == 0 ? 0 : DuoFold.ease((now - relaxing) / 110f);
            if (release >= 1) {
                clear();
                return;
            }
            drawImage(canvas, depth * (1 - release), 0, DuoFold.ease(depth * 5) * (1 - release));
            if (relaxing != 0) postInvalidateOnAnimation();
            return;
        }
        float leave = reversing ? 1 : DuoFold.ease((now - started) / 175f);
        float enter = finished == 0 ? 0 : DuoFold.ease((now - finished) / 124f);
        if (enter > 0 && !reversing && now - finished < 180)
            enter = Math.min(enter, fold.arrival(SystemClock.elapsedRealtimeNanos()));
        if (enter >= 1) {
            clear();
            return;
        }
        drawImage(canvas, Math.max(depth, leave) * (1 - enter), enter, 1);
        if (leave < 1 || finished != 0) postInvalidateOnAnimation();
    }
}
