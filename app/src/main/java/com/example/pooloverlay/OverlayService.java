package com.example.pooloverlay;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PointF;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.IBinder;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public class OverlayService extends Service {

    private WindowManager wm;
    private TableView table;
    private LinearLayout bar;
    private TextView bubble;
    private WindowManager.LayoutParams tableParams, barParams, bubbleParams;
    private Button modeBtn;
    private boolean editing = false;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);

        tableParams = newParams(WindowManager.LayoutParams.MATCH_PARENT);
        tableParams.flags |= WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        table = new TableView(this);

        barParams = newParams(WindowManager.LayoutParams.WRAP_CONTENT);
        bar = createBar();

        bubbleParams = newParams(WindowManager.LayoutParams.WRAP_CONTENT);
        bubbleParams.y = dp(120);
        bubble = createBubble();

        applyMode();
        showPanel();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private WindowManager.LayoutParams newParams(int size) {
        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                size, size, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        return p;
    }

    private Button addButton(LinearLayout parent, String text, View.OnClickListener action) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(11f);
        b.setOnClickListener(action);
        parent.addView(b, new LinearLayout.LayoutParams(dp(80), dp(42)));
        return b;
    }

    private LinearLayout createBar() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(Color.argb(210, 22, 24, 28));

        modeBtn = addButton(layout, "", v -> {
            editing = !editing;
            applyMode();
        });
        addButton(layout, table.cushionName(), v -> {
            table.nextCushion();
            ((Button) v).setText(table.cushionName());
        });
        addButton(layout, "مسح", v -> table.clear());
        addButton(layout, "إخفاء", v -> showBubble());
        addButton(layout, "إغلاق", v -> stopSelf());
        return layout;
    }

    private void applyMode() {
        table.editing = editing;
        if (editing) {
            tableParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            tableParams.alpha = 1f;
            modeBtn.setText("لعب");
        } else {
            // Android 12+ only passes touches through if the window alpha is at most 0.8
            tableParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            tableParams.alpha = 0.8f;
            modeBtn.setText("تعديل");
        }
        if (table.getParent() != null) {
            wm.updateViewLayout(table, tableParams);
        }
        table.invalidate();
    }

    private void showPanel() {
        remove(bubble);
        wm.addView(table, tableParams);
        wm.addView(bar, barParams);
    }

    private void showBubble() {
        remove(table);
        remove(bar);
        wm.addView(bubble, bubbleParams);
    }

    private void remove(View v) {
        if (v != null && v.getParent() != null) {
            wm.removeView(v);
        }
    }

    private TextView createBubble() {
        TextView view = new TextView(this);
        view.setText("8");
        view.setTextColor(Color.WHITE);
        view.setTextSize(18f);
        view.setGravity(Gravity.CENTER);
        view.setWidth(dp(46));
        view.setHeight(dp(46));
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Color.argb(220, 20, 20, 20));
        circle.setStroke(dp(2), Color.WHITE);
        view.setBackground(circle);

        final int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        view.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float downX, downY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = bubbleParams.x;
                        startY = bubbleParams.y;
                        downX = e.getRawX();
                        downY = e.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - downX;
                        float dy = e.getRawY() - downY;
                        if (Math.hypot(dx, dy) > slop) {
                            moved = true;
                        }
                        if (moved) {
                            bubbleParams.x = startX + (int) dx;
                            bubbleParams.y = startY + (int) dy;
                            wm.updateViewLayout(v, bubbleParams);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) {
                            showPanel();
                        }
                        return true;
                }
                return false;
            }
        });
        return view;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        remove(table);
        remove(bar);
        remove(bubble);
    }

    /** Points: first = ball, second = pocket. The rectangle marks where the ball centre bounces. */
    static class TableView extends View {

        private final String[] names = {"حافة: أعلى", "حافة: أسفل", "حافة: يسار", "حافة: يمين", "مباشر"};
        private int cushion = 0;
        boolean editing = false;

        private final PointF topLeft = new PointF();
        private final PointF bottomRight = new PointF();
        private final List<PointF> points = new ArrayList<>();
        private PointF dragged;
        private float offsetX, offsetY;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float unit;

        TableView(Context context) {
            super(context);
            unit = context.getResources().getDisplayMetrics().density;
        }

        String cushionName() {
            return names[cushion];
        }

        void nextCushion() {
            cushion = (cushion + 1) % names.length;
            invalidate();
        }

        void clear() {
            points.clear();
            dragged = null;
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            topLeft.set(w * 0.2f, h * 0.2f);
            bottomRight.set(w * 0.85f, h * 0.8f);
            points.clear();
        }

        private boolean near(PointF p, float x, float y) {
            return Math.hypot(p.x - x, p.y - y) < 30 * unit;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX();
            float y = e.getY();
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    dragged = null;
                    for (PointF p : points) {
                        if (near(p, x, y)) dragged = p;
                    }
                    if (dragged == null && near(topLeft, x, y)) dragged = topLeft;
                    if (dragged == null && near(bottomRight, x, y)) dragged = bottomRight;
                    if (dragged == null && points.size() < 2) {
                        dragged = new PointF(x, y);
                        points.add(dragged);
                    }
                    if (dragged != null) {
                        offsetX = dragged.x - x;
                        offsetY = dragged.y - y;
                    }
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragged != null) {
                        dragged.set(x + offsetX, y + offsetY);
                        invalidate();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragged = null;
                    return true;
            }
            return true;
        }

        private void line(Canvas c, PointF a, PointF b, int color) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2 * unit);
            paint.setColor(color);
            c.drawLine(a.x, a.y, b.x, b.y, paint);
        }

        private void circle(Canvas c, PointF p, float radius, int color) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2 * unit);
            paint.setColor(color);
            c.drawCircle(p.x, p.y, radius * unit, paint);
        }

        /** Mirrors the pocket across the cushion; returns null if there is no valid bounce. */
        private PointF bouncePoint(PointF ball, PointF pocket) {
            float left = Math.min(topLeft.x, bottomRight.x);
            float right = Math.max(topLeft.x, bottomRight.x);
            float top = Math.min(topLeft.y, bottomRight.y);
            float bottom = Math.max(topLeft.y, bottomRight.y);
            boolean horizontal = cushion < 2;
            float wall = cushion == 0 ? top : cushion == 1 ? bottom : cushion == 2 ? left : right;

            float a = horizontal ? ball.y : ball.x;
            float b = horizontal ? pocket.y : pocket.x;
            float mirrored = 2 * wall - b;
            if (Math.abs(mirrored - a) < 1f) return null;
            float t = (wall - a) / (mirrored - a);
            if (t < 0f || t > 1f) return null;

            if (horizontal) {
                float x = ball.x + t * (pocket.x - ball.x);
                return x < left || x > right ? null : new PointF(x, wall);
            }
            float y = ball.y + t * (pocket.y - ball.y);
            return y < top || y > bottom ? null : new PointF(wall, y);
        }

        @Override
        protected void onDraw(Canvas c) {
            if (editing) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(unit);
                paint.setColor(Color.WHITE);
                c.drawRect(topLeft.x, topLeft.y, bottomRight.x, bottomRight.y, paint);
                circle(c, topLeft, 12, Color.WHITE);
                circle(c, bottomRight, 12, Color.WHITE);
            }

            if (points.size() > 0) circle(c, points.get(0), 11, Color.CYAN);
            if (points.size() < 2) return;

            PointF ball = points.get(0);
            PointF pocket = points.get(1);
            circle(c, pocket, 16, Color.YELLOW);

            if (cushion == 4) {
                line(c, ball, pocket, Color.CYAN);
                return;
            }
            PointF hit = bouncePoint(ball, pocket);
            if (hit == null) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.RED);
                paint.setTextSize(14 * unit);
                c.drawText("لا يوجد ارتداد من هذه الحافة", pocket.x, pocket.y - 24 * unit, paint);
                return;
            }
            line(c, ball, hit, Color.CYAN);
            line(c, hit, pocket, Color.GREEN);
            circle(c, hit, 6, Color.RED);
        }
    }
}
