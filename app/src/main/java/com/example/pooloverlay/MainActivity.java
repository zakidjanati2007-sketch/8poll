
package com.example.pooloverlay;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_OVERLAY_PERM = 2001;
    private static final int REQ_SCREEN_CAPTURE = 2002;

    private TextView statusView;
    private MediaProjectionManager projectionManager;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        projectionManager = (MediaProjectionManager)
                getSystemService(MEDIA_PROJECTION_SERVICE);

        setContentView(buildScreen());
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        refreshStatus();
    }

    private void refreshStatus() {
        boolean canDraw = Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || Settings.canDrawOverlays(this);

        statusView.setText(canDraw
                ? "● صلاحية الظهور فوق التطبيقات جاهزة."
                : "○ يجب منح صلاحية الظهور فوق التطبيقات أولاً.");
        statusView.setTextColor(canDraw ? GREEN : AMBER);
    }

    // ---- الواجهة: طرفية خضراء مع كرات بلياردو ----

    private static final int BACKGROUND = Color.rgb(2, 12, 6);
    private static final int GREEN = Color.rgb(0, 255, 102);
    private static final int SOFT_GREEN = Color.rgb(120, 210, 150);
    private static final int AMBER = Color.rgb(255, 193, 7);

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private View buildScreen() {

        FrameLayout screen = new FrameLayout(this);
        screen.addView(new Backdrop(this), new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER);
        column.setPadding(dp(24), dp(32), dp(24), dp(32));

        TextView title = text("POOL_OVERLAY", 34, GREEN);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setShadowLayer(dp(12), 0, 0, GREEN);
        column.addView(title, row(0));

        TextView prompt = text("> system ready_", 14, SOFT_GREEN);
        prompt.setTypeface(Typeface.MONOSPACE);
        column.addView(prompt, row(4));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        card.setBackground(box(Color.argb(215, 3, 24, 11),
                Color.argb(130, 0, 255, 102)));

        statusView = text("", 15, GREEN);
        card.addView(statusView, row(0));

        TextView steps = text(
                "1 ─ اضغط زر التشغيل\n" +
                "2 ─ وافق على تسجيل الشاشة\n" +
                "3 ─ افتح اللعبة في وضع التدريب",
                14, SOFT_GREEN);
        steps.setLineSpacing(dp(6), 1f);
        card.addView(steps, row(12));
        column.addView(card, row(26));

        Button openBtn = new Button(this);
        openBtn.setText("▶  تشغيل النافذة العائمة");
        openBtn.setTextSize(17f);
        openBtn.setAllCaps(false);
        openBtn.setTypeface(Typeface.DEFAULT_BOLD);
        openBtn.setStateListAnimator(null);

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed},
                box(Color.rgb(150, 255, 190), GREEN));
        states.addState(new int[]{}, box(GREEN, Color.rgb(180, 255, 210)));
        openBtn.setBackground(states);
        openBtn.setTextColor(BACKGROUND);
        openBtn.setOnClickListener(v -> ensurePermissionAndStart());

        LinearLayout.LayoutParams buttonSize = row(20);
        buttonSize.height = dp(58);
        column.addView(openBtn, buttonSize);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(column);
        screen.addView(scroll);

        return screen;
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER);
        return view;
    }

    private LinearLayout.LayoutParams row(int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(topMargin);
        return params;
    }

    private GradientDrawable box(int fill, int border) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(14));
        shape.setStroke(dp(2), border);
        return shape;
    }

    // خلفية مرسومة: شبكة خافتة وكرات بلياردو بخطوط خضراء
    private static class Backdrop extends View {

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Backdrop(Context context) {
            super(context);
        }

        @Override
        protected void onDraw(Canvas c) {

            float w = getWidth();
            float h = getHeight();
            float d = getResources().getDisplayMetrics().density;
            float size = Math.min(w, h);

            c.drawColor(BACKGROUND);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(d);
            paint.setColor(Color.argb(22, 0, 255, 102));

            for (float x = 0; x < w; x += 28 * d) {
                c.drawLine(x, 0, x, h, paint);
            }

            for (float y = 0; y < h; y += 28 * d) {
                c.drawLine(0, y, w, y, paint);
            }

            // مسار ضربة بارتداد
            paint.setStrokeWidth(2 * d);
            paint.setColor(Color.argb(70, 0, 255, 102));
            c.drawLine(w * 0.16f, h * 0.90f, w * 0.97f, h * 0.55f, paint);
            c.drawLine(w * 0.97f, h * 0.55f, w * 0.62f, h * 0.04f, paint);

            ball(c, w * 0.14f, h * 0.10f, size * 0.11f, "8", 170);
            ball(c, w * 0.87f, h * 0.16f, size * 0.07f, "3", 120);
            ball(c, w * 0.92f, h * 0.80f, size * 0.13f, "1", 130);
            ball(c, w * 0.16f, h * 0.90f, size * 0.08f, "", 150);
            ball(c, w * 0.06f, h * 0.58f, size * 0.055f, "5", 90);

            // مثلث الكرات
            float r = size * 0.03f;

            for (int line = 0; line < 4; line++) {
                for (int i = 0; i <= line; i++) {
                    ball(c, w * 0.55f + (i - line / 2f) * r * 2.1f,
                            h * 0.93f + (line - 2) * r * 1.85f, r, "", 80);
                }
            }
        }

        private void ball(Canvas c, float x, float y, float r,
                          String number, int alpha) {

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(alpha / 3, 0, 255, 102));
            c.drawCircle(x, y, r, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(2f, r * 0.06f));
            paint.setColor(Color.argb(alpha, 0, 255, 102));
            c.drawCircle(x, y, r, paint);

            // لمعة الضوء
            c.drawCircle(x - r * 0.45f, y - r * 0.45f, r * 0.12f, paint);

            if (number.isEmpty()) {
                return;
            }

            c.drawCircle(x, y, r * 0.46f, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setTypeface(Typeface.MONOSPACE);
            paint.setTextSize(r * 0.6f);
            paint.setTextAlign(Paint.Align.CENTER);
            c.drawText(number, x, y + r * 0.21f, paint);
        }
    }

    private void ensurePermissionAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && !Settings.canDrawOverlays(this)) {

            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())
            );
            startActivityForResult(intent, REQ_OVERLAY_PERM);
        } else {
            requestScreenCapture();
        }
    }

    private void requestScreenCapture() {
        startActivityForResult(
                projectionManager.createScreenCaptureIntent(),
                REQ_SCREEN_CAPTURE
        );
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == REQ_OVERLAY_PERM) {
            refreshStatus();

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                    || Settings.canDrawOverlays(this)) {
                requestScreenCapture();
            } else {
                Toast.makeText(this, "لم يتم تفعيل الصلاحية",
                        Toast.LENGTH_SHORT).show();
            }

        } else if (requestCode == REQ_SCREEN_CAPTURE) {

            if (resultCode == RESULT_OK && data != null) {
                Intent serviceIntent =
                        new Intent(this, OverlayService.class);

                serviceIntent.putExtra("resultCode", resultCode);
                serviceIntent.putExtra("projectionData", data);

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent);
                } else {
                    startService(serviceIntent);
                }

                finish();

            } else {
                Toast.makeText(this, "لم يتم منح إذن التقاط الشاشة",
                        Toast.LENGTH_SHORT).show();
            }
        }
    }
}
