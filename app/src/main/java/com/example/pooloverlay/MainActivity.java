
package com.example.pooloverlay;

import android.content.Intent;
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

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(36, 72, 36, 36);

        statusView = new TextView(this);
        statusView.setTextSize(16f);
        statusView.setPadding(0, 0, 0, 28);

        Button openBtn = new Button(this);
        openBtn.setText("تشغيل النافذة العائمة");
        openBtn.setOnClickListener(v -> ensurePermissionAndStart());

        root.addView(statusView);
        root.addView(openBtn);
        setContentView(root);

        refreshStatus();
    }

    private void refreshStatus() {
        boolean canDraw = Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || Settings.canDrawOverlays(this);

        statusView.setText(canDraw
                ? "صلاحية الظهور فوق التطبيقات جاهزة."
                : "يجب منح صلاحية الظهور فوق التطبيقات أولاً.");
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
