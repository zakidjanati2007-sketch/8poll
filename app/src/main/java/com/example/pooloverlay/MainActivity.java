
package com.example.pooloverlay;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.view.WindowManager;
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

        goFullScreen();
        setContentView(buildScreen());
        refreshStatus();
    }

    // إخفاء شريطي النظام لتملأ الطاولة الشاشة
    private void goFullScreen() {

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);

        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams p = getWindow().getAttributes();
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                    .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(p);
        }

        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);

        if (hasFocus) {
            goFullScreen();
        }
    }

    private void refreshStatus() {
        boolean canDraw = Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || Settings.canDrawOverlays(this);

        statusView.setText("يجب منح صلاحية الظهور فوق التطبيقات");
        statusView.setVisibility(canDraw ? View.GONE : View.VISIBLE);
    }

    // ---- الواجهة: طاولة بيلياردو تملأ الشاشة والزر في الأعلى ----

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private View buildScreen() {

        FrameLayout screen = new FrameLayout(this);

        ImageView felt = new ImageView(this);
        felt.setImageResource(R.drawable.table);
        felt.setScaleType(ImageView.ScaleType.CENTER_CROP);
        screen.addView(felt, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);

        Button openBtn = new Button(this);
        openBtn.setText("تفعيل");
        openBtn.setTextSize(22f);
        openBtn.setTextColor(Color.WHITE);
        openBtn.setAllCaps(false);
        openBtn.setTypeface(Typeface.DEFAULT_BOLD);
        openBtn.setStateListAnimator(null);

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed},
                pill(Color.rgb(8, 102, 66), Color.rgb(8, 80, 52)));
        states.addState(new int[]{},
                pill(Color.rgb(70, 190, 130), Color.rgb(8, 102, 66)));
        openBtn.setBackground(states);
        openBtn.setOnClickListener(v -> ensurePermissionAndStart());

        column.addView(openBtn,
                new LinearLayout.LayoutParams(dp(230), dp(58)));

        statusView = new TextView(this);
        statusView.setTextSize(14f);
        statusView.setTextColor(Color.rgb(255, 213, 79));
        statusView.setShadowLayer(dp(3), 0, 0, Color.BLACK);
        statusView.setGravity(Gravity.CENTER);
        column.addView(statusView);

        FrameLayout.LayoutParams top = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        top.topMargin = dp(64);
        screen.addView(column, top);

        return screen;
    }

    private GradientDrawable pill(int from, int to) {
        GradientDrawable shape = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{from, to});
        shape.setCornerRadius(dp(29));
        shape.setStroke(dp(2), Color.rgb(236, 200, 110));
        return shape;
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
