package com.droiddeck.launcher;

import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Gravity;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.util.Locale;
import java.util.function.Consumer;

final class HexPreview {
    private native long open(String path, String libs);
    private native float process(long handle, int[] pixels, int w, int h, float strength);
    private native void close(long handle);

    private final SurfaceView game;
    private final ImageView image;
    private final LinearLayout bar;
    private final TextView toggle, mode, gain, timing;
    private final HandlerThread thread = new HandlerThread("HexEn");
    private final Handler worker;
    private volatile int generation;
    private volatile int percent = 100;
    private volatile boolean split = true;
    private final Consumer<Boolean> holdComposed;
    private boolean active;
    private long handle;
    private Bitmap capture;
    private int[] pixels;
    private long last;
    private int count;
    private double sum;

    HexPreview(FrameLayout root, SurfaceView source, Consumer<Boolean> holdComposed) {
        this.holdComposed = holdComposed;
        game = source;
        image = new ImageView(root.getContext());
        image.setScaleType(ImageView.ScaleType.FIT_XY);
        root.addView(image, root.indexOfChild(source) + 1, new FrameLayout.LayoutParams(-1, -1));
        bar = new LinearLayout(root.getContext());
        bar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xe5101a28);
        bg.setCornerRadius(dp(18));
        bar.setBackground(bg);
        toggle = button("HexEn", v -> setActive(!active));
        toggle.setTextColor(0xff65efca);
        mode = button("Split", v -> {
            split = !split;
            modeLabel();
        });
        gain = button("100%", v -> {
            percent = percent == 150 ? 0 : percent + 25;
            gainLabel();
        });
        timing = button("", null);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-2,-2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        params.topMargin = dp(8);
        root.addView(bar,params);
        thread.start();
        worker = new Handler(thread.getLooper());
        setActive(false);
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) {}
            public void onViewDetachedFromWindow(View v) {
                setActive(false);
                thread.quitSafely();
            }
        });
    }

    private int dp(int value) {
        return Math.round(value * game.getResources().getDisplayMetrics().density);
    }

    private TextView button(String text, View.OnClickListener action) {
        TextView v = new TextView(game.getContext());
        v.setTextColor(0xfff4f7fc);
        v.setTextSize(14);
        v.setText(text);
        v.setPadding(dp(13),dp(10),dp(13),dp(10));
        if (action != null) v.setOnClickListener(action);
        bar.addView(v);
        return v;
    }

    private void gainLabel() { gain.setText(percent + "%"); }
    private void modeLabel() {
        mode.setText(split ? "Split" : "Full");
    }

    private void setActive(boolean on) {
        if (active != on) holdComposed.accept(on);
        int token = ++generation;
        active = on;
        toggle.setText(on ? "HexEn  ON" : "HexEn");
        for (View v : new View[]{image,mode,gain,timing}) v.setVisibility(on ? View.VISIBLE : View.GONE);
        image.setImageDrawable(null);
        timing.setText("Loading…");
        worker.post(() -> {
            if (handle != 0) close(handle);
            handle = 0;
            capture = null;
            pixels = null;
            if (!on || token != generation) return;
            try {
                System.loadLibrary("hexpreview");
                File dir = game.getContext().getExternalFilesDir("hexen");
                if (dir == null || !new File(dir,"context.bin").isFile())
                    throw new IllegalStateException("Missing local HexEn model");
                handle = open(dir.getAbsolutePath(),game.getContext().getApplicationInfo().nativeLibraryDir);
                if (handle == 0) throw new IllegalStateException("NPU unavailable");
                count = 0;
                sum = 0;
                last = System.nanoTime();
                next(token);
            } catch (Exception | LinkageError e) {
                Log.e("HexPreview","Load failed",e);
                fail(token);
            }
        });
    }

    private void fail(int token) {
        bar.post(() -> {
            if (token != generation) return;
            setActive(false);
            toggle.setText("HexEn  ·  Retry");
        });
    }

    private void next(int token) {
        if (token != generation) return;
        if (!game.isShown() || !game.hasWindowFocus() || !game.getHolder().getSurface().isValid()) {
            worker.postDelayed(() -> next(token),200);
            return;
        }
        int w = 960, h = 540;
        if (capture == null) {
            capture = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
            pixels = new int[w*h];
        }
        try {
            PixelCopy.request(game,capture,status -> {
                if (token != generation) return;
                if (status != PixelCopy.SUCCESS) {
                    worker.postDelayed(() -> next(token),100);
                    return;
                }
                capture.getPixels(pixels,0,w,0,0,w,h);
                float ms = process(handle,pixels,w,h,percent/100f);
                if (ms < 0) { fail(token); return; }
                if (split) {
                    capture.getPixels(pixels,0,w,0,0,w/2,h);
                    for (int y=0; y<h; y++) pixels[y*w+w/2] = 0xff65efca;
                }
                Bitmap frame = Bitmap.createBitmap(pixels,w,h,Bitmap.Config.ARGB_8888);
                sum += ms;
                count++;
                long now = System.nanoTime();
                String label = null;
                if (now-last >= 1000000000L) {
                    label = String.format(Locale.US,"HTP %.1f ms  ·  %.1f Hz",sum/count,count*1e9/(now-last));
                    Log.i("HexPreview",label);
                    last = now;
                    count = 0;
                    sum = 0;
                }
                String update = label;
                bar.post(() -> {
                    if (token != generation) return;
                    modeLabel();
                    image.setImageBitmap(frame);
                    if (update != null) timing.setText(update);
                    worker.post(() -> next(token));
                });
            },worker);
        } catch (IllegalArgumentException e) {
            worker.postDelayed(() -> next(token),200);
        }
    }
}
