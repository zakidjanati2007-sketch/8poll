package com.example.pooloverlay;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PointF;
import android.os.Build;
import android.os.IBinder;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

public class OverlayService extends Service {

    private WindowManager wm;
    private FrameLayout overlayRoot;
    private PathCanvasView canvasView;
    private WindowManager.LayoutParams overlayParams;

    private LinearLayout barView;
    private WindowManager.LayoutParams barParams;

    private TextView counterText;
    private Button passTouchBtn;
    private Button wallBtn;
    private boolean touchPassEnabled = false;

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);

        int windowType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        overlayParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        overlayParams.gravity = Gravity.TOP | Gravity.START;

        overlayRoot = new FrameLayout(this);
        canvasView = new PathCanvasView(this, this::updateCounter);
        overlayRoot.addView(canvasView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
        ));
        wm.addView(overlayRoot, overlayParams);

        barParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
        );
        barParams.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        barParams.y = 32;

        barView = createControlBar();
        wm.addView(barView, barParams);

        updateCounter(0);
    }

    private LinearLayout createControlBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(Color.argb(220, 22, 24, 28));
        bar.setPadding(10, 6, 10, 6);

        counterText = new TextView(this);
        counterText.setTextColor(Color.WHITE);
        counterText.setTextSize(12f);
        counterText.setPadding(8, 0, 10, 0);

        Button clearBtn = new Button(this);
        clearBtn.setText("مسح");
        clearBtn.setTextSize(12f);
        clearBtn.setOnClickListener(v -> canvasView.clearAll());

        Button restartBtn = new Button(this);
        restartBtn.setText("إعادة");
        restartBtn.setTextSize(12f);
        restartBtn.setOnClickListener(v -> {
            touchPassEnabled = false;
            syncTouchFlag();
            canvasView.clearAll();
        });

        wallBtn = new Button(this);
        wallBtn.setText("أفقي");
        wallBtn.setTextSize(12f);
        wallBtn.setOnClickListener(v -> {
            boolean nextVertical = !canvasView.isVerticalWall();
            canvasView.setVerticalWall(nextVertical);
            wallBtn.setText(nextVertical ? "عمودي" : "أفقي");
        });

        passTouchBtn = new Button(this);
        passTouchBtn.setTextSize(12f);
        passTouchBtn.setOnClickListener(v -> {
            touchPassEnabled = !touchPassEnabled;
            syncTouchFlag();
        });

        Button closeBtn = new Button(this);
        closeBtn.setText("إغلاق");
        closeBtn.setTextSize(12f);
        closeBtn.setOnClickListener(v -> stopSelf());

        bar.addView(counterText);
        bar.addView(clearBtn);
        bar.addView(restartBtn);
        bar.addView(wallBtn);
        bar.addView(passTouchBtn);
        bar.addView(closeBtn);

        bar.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float downRawX, downRawY;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = barParams.x;
                        startY = barParams.y;
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        barParams.x = startX + (int) (event.getRawX() - downRawX);
                        barParams.y = startY + (int) (event.getRawY() - downRawY);
                        wm.updateViewLayout(barView, barParams);
                        return true;
                }
                return false;
            }
        });

        syncTouchFlag();
        return bar;
    }

    private void syncTouchFlag() {
        if (touchPassEnabled) {
            overlayParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            passTouchBtn.setText("تحكم");
        } else {
            overlayParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            passTouchBtn.setText("تمرير");
        }
        try {
            wm.updateViewLayout(overlayRoot, overlayParams);
        } catch (IllegalArgumentException ignored) {
        }
    }

    private void updateCounter(int count) {
        counterText.setText("نقاط: " + count + "/3");
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (wm != null) {
            if (overlayRoot != null) {
                try {
                    wm.removeView(overlayRoot);
                } catch (IllegalArgumentException ignored) {
                }
            }
            if (barView != null) {
                try {
                    wm.removeView(barView);
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
    }

    public static class PathCanvasView extends View {

        public interface PointListener {
            void onCountChanged(int count);
        }

        private static final float GRAB_RADIUS = 48f;
        private static final float BALL_RADIUS = 18f;
        private static final float POCKET_RADIUS = 34f;

        private final List<PointF> pts = new ArrayList<>();
        private final PointListener listener;
        private int draggedIndex = -1;
        private boolean verticalWall = false;

        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint activeDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pocketCirclePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint statusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint reboundPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pocketLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        public PathCanvasView(Context context, PointListener listener) {
            super(context);
            this.listener = listener;

            dotPaint.setColor(Color.YELLOW);
            dotPaint.setStyle(Paint.Style.FILL);

            activeDotPaint.setColor(Color.MAGENTA);
            activeDotPaint.setStyle(Paint.Style.FILL);

            pocketCirclePaint.setColor(Color.argb(90, 255, 255, 255));
            pocketCirclePaint.setStyle(Paint.Style.STROKE);
            pocketCirclePaint.setStrokeWidth(3f);

            labelPaint.setColor(Color.WHITE);
            labelPaint.setTextSize(32f);
            labelPaint.setFakeBoldText(true);

            statusPaint.setColor(Color.WHITE);
            statusPaint.setTextSize(34f);
            statusPaint.setFakeBoldText(true);

            shotPaint.setColor(Color.CYAN);
            shotPaint.setStrokeWidth(6f);
            shotPaint.setStyle(Paint.Style.STROKE);
            shotPaint.setPathEffect(new DashPathEffect(new float[]{22f, 14f}, 0f));

            reboundPaint.setColor(Color.GREEN);
            reboundPaint.setStrokeWidth(6f);
            reboundPaint.setStyle(Paint.Style.STROKE);
            reboundPaint.setPathEffect(new DashPathEffect(new float[]{22f, 14f}, 0f));

            pocketLinePaint.setColor(Color.argb(180, 255, 215, 0));
            pocketLinePaint.setStrokeWidth(4f);
            pocketLinePaint.setStyle(Paint.Style.STROKE);
            pocketLinePaint.setPathEffect(new DashPathEffect(new float[]{14f, 14f}, 0f));
        }

        public void setVerticalWall(boolean verticalWall) {
            this.verticalWall = verticalWall;
            invalidate();
        }

        public boolean isVerticalWall() {
            return verticalWall;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            float x = event.getX();
            float y = event.getY();

            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    if (pts.size() == 3) {
                        draggedIndex = findClosestPoint(x, y);
                        if (draggedIndex != -1) {
                            pts.get(draggedIndex).set(x, y);
                            invalidate();
                            return true;
                        }
                        return false;
                    }

                    draggedIndex = findClosestPoint(x, y);
                    if (draggedIndex != -1) {
                        pts.get(draggedIndex).set(x, y);
                        invalidate();
                        return true;
                    }

                    pts.add(new PointF(x, y));
                    if (listener != null) {
                        listener.onCountChanged(pts.size());
                    }
                    invalidate();
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (draggedIndex != -1 && draggedIndex < pts.size()) {
                        pts.get(draggedIndex).set(x, y);
                        invalidate();
                        return true;
                    }
                    break;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    draggedIndex = -1;
                    return true;
            }
            return super.onTouchEvent(event);
        }

        private int findClosestPoint(float x, float y) {
            int idx = -1;
            float best = GRAB_RADIUS;
            for (int i = 0; i < pts.size(); i++) {
                PointF p = pts.get(i);
                float d = (float) Math.hypot(x - p.x, y - p.y);
                if (d < best) {
                    best = d;
                    idx = i;
                }
            }
            return idx;
        }

        public void clearAll() {
            pts.clear();
            draggedIndex = -1;
            if (listener != null) {
                listener.onCountChanged(0);
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            for (int i = 0; i < pts.size(); i++) {
                PointF p = pts.get(i);
                canvas.drawCircle(p.x, p.y, BALL_RADIUS, (i == draggedIndex) ? activeDotPaint : dotPaint);
                if (i == 2) {
                    canvas.drawCircle(p.x, p.y, POCKET_RADIUS, pocketCirclePaint);
                }
                canvas.drawText(String.valueOf(i + 1), p.x + 24f, p.y - 12f, labelPaint);
            }

            float reflEndX = 0f, reflEndY = 0f;
            boolean hasRebound = false;

            if (pts.size() >= 2) {
                PointF p1 = pts.get(0);
                PointF p2 = pts.get(1);

                canvas.drawLine(p1.x, p1.y, p2.x, p2.y, shotPaint);

                float dx = p2.x - p1.x;
                float dy = p2.y - p1.y;
                float reflDx = verticalWall ? -dx : dx;
                float reflDy = verticalWall ? dy : -dy;

                float norm = (float) Math.hypot(reflDx, reflDy);
                if (norm > 0.001f) {
                    float dynamicLength = Math.max(getWidth(), getHeight()) * 0.75f;
                    reflEndX = p2.x + (reflDx / norm) * dynamicLength;
                    reflEndY = p2.y + (reflDy / norm) * dynamicLength;
                    hasRebound = true;
                }
            }

            if (pts.size() == 3 && hasRebound) {
                PointF p2 = pts.get(1);
                PointF p3 = pts.get(2);

                canvas.drawLine(p2.x, p2.y, p3.x, p3.y, pocketLinePaint);

                float distToPocket = pointToSegmentDistance(p3.x, p3.y, p2.x, p2.y, reflEndX, reflEndY);
                float effectivePocketMargin = Math.max(4f, POCKET_RADIUS - BALL_RADIUS);

                if (distToPocket <= effectivePocketMargin) {
                    reboundPaint.setColor(Color.GREEN);
                    canvas.drawText("المسار قريب من الحفرة", 36f, getHeight() - 80f, statusPaint);
                } else {
                    reboundPaint.setColor(Color.rgb(255, 90, 90));
                    canvas.drawText("الارتداد بعيد عن الحفرة (" + Math.round(distToPocket) + "px)", 36f, getHeight() - 80f, statusPaint);
                }
            } else {
                reboundPaint.setColor(Color.GREEN);
            }

            if (hasRebound) {
                PointF p2 = pts.get(1);
                canvas.drawLine(p2.x, p2.y, reflEndX, reflEndY, reboundPaint);
            }
        }

        private float pointToSegmentDistance(float px, float py, float x1, float y1, float x2, float y2) {
            float vx = x2 - x1;
            float vy = y2 - y1;
            float wx = px - x1;
            float wy = py - y1;

            float c1 = vx * wx + vy * wy;
            if (c1 <= 0f) {
                return (float) Math.hypot(px - x1, py - y1);
            }

            float c2 = vx * vx + vy * vy;
            if (c2 <= c1) {
                return (float) Math.hypot(px - x2, py - y2);
            }

            float b = c1 / c2;
            float projX = x1 + b * vx;
            float projY = y1 + b * vy;
            return (float) Math.hypot(px - projX, py - projY);
        }
    }
}
