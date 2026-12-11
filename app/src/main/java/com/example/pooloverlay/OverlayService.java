
package com.example.pooloverlay;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.*;
import android.view.*;
import android.widget.*;

import org.opencv.android.OpenCVLoader;
import org.opencv.core.Mat;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.Point;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

import java.nio.ByteBuffer;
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

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private Bitmap latestFrame;

    private static final String CHANNEL_ID = "pool_capture";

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

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {

        if (intent != null && intent.hasExtra("projectionData")) {

            int resultCode = intent.getIntExtra("resultCode", Activity.RESULT_CANCELED);

            Intent data;
            if (Build.VERSION.SDK_INT >= 33) {
                data = intent.getParcelableExtra("projectionData", Intent.class);
            } else {
                data = intent.getParcelableExtra("projectionData");
            }

            if (data != null) {
                startCaptureForeground();

                MediaProjectionManager manager =
                        (MediaProjectionManager)
                                getSystemService(MEDIA_PROJECTION_SERVICE);

                projection = manager.getMediaProjection(resultCode, data);

                if (projection != null) {
                    startScreenCapture();
                }
            }
        }

        return START_NOT_STICKY;
    }

    private void startCaptureForeground() {

        NotificationManager nm =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Pool screen capture",
                    NotificationManager.IMPORTANCE_LOW
            );
            nm.createNotificationChannel(channel);
        }

        Notification notification;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notification = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("Pool Overlay")
                    .setContentText("التقاط الشاشة نشط")
                    .setSmallIcon(android.R.drawable.ic_menu_camera)
                    .build();
        } else {
            notification = new Notification.Builder(this)
                    .setContentTitle("Pool Overlay")
                    .setContentText("التقاط الشاشة نشط")
                    .setSmallIcon(android.R.drawable.ic_menu_camera)
                    .build();
        }

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                    1,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            );
        } else {
            startForeground(1, notification);
        }
    }

    private void startScreenCapture() {

        android.util.DisplayMetrics metrics =
                new android.util.DisplayMetrics();

        wm.getDefaultDisplay().getRealMetrics(metrics);

        int width = metrics.widthPixels;
        int height = metrics.heightPixels;
        int density = metrics.densityDpi;

        imageReader = ImageReader.newInstance(
                width,
                height,
                android.graphics.PixelFormat.RGBA_8888,
                2
        );

        Handler handler = new Handler(Looper.getMainLooper());

        imageReader.setOnImageAvailableListener(reader -> {

            Image image = reader.acquireLatestImage();

            if (image == null) return;

            try {
                Image.Plane plane = image.getPlanes()[0];

                int pixelStride = plane.getPixelStride();
                int rowStride = plane.getRowStride();

                int rowPadding = rowStride - pixelStride * width;

                Bitmap padded = Bitmap.createBitmap(
                        width + rowPadding / pixelStride,
                        height,
                        Bitmap.Config.ARGB_8888
                );

                ByteBuffer buffer = plane.getBuffer();
                padded.copyPixelsFromBuffer(buffer);

                Bitmap frame = Bitmap.createBitmap(
                        padded, 0, 0, width, height
                );

                synchronized (this) {
                    if (latestFrame != null) {
                        latestFrame.recycle();
                    }
                    latestFrame = frame;
                }

                if (padded != frame) {
                    padded.recycle();
                }

            } catch (Exception ex) {
                ex.printStackTrace();
            } finally {
                image.close();
            }

        }, handler);

        projection.registerCallback(
                new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        stopCapture();
                    }
                },
                handler
        );

        virtualDisplay = projection.createVirtualDisplay(
                "PoolOverlayCapture",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null,
                handler
        );
    }

    private void stopCapture() {

        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }

        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }

        synchronized (this) {
            if (latestFrame != null) {
                latestFrame.recycle();
                latestFrame = null;
            }
        }
    }

    private PointF detectCenter(float x, float y) {

        if (!OpenCVLoader.initLocal()) {
            return null;
        }

        Bitmap frame;

        synchronized (this) {
            if (latestFrame == null || latestFrame.isRecycled()) {
                return null;
            }

            frame = latestFrame.copy(Bitmap.Config.ARGB_8888, false);
        }

        if (frame == null) return null;

        Mat source = new Mat();
        Mat gray = new Mat();
        Mat circles = new Mat();

        try {

            org.opencv.android.Utils.bitmapToMat(frame, source);

            int cx = Math.round(x);
            int cy = Math.round(y);

            int radius = 110;

            int left = Math.max(0, cx - radius);
            int top = Math.max(0, cy - radius);
            int right = Math.min(source.cols(), cx + radius);
            int bottom = Math.min(source.rows(), cy + radius);

            if (right <= left || bottom <= top) {
                return null;
            }

            Mat region = source.submat(top, bottom, left, right);

            Imgproc.cvtColor(
                    region,
                    gray,
                    Imgproc.COLOR_RGBA2GRAY
            );

            Imgproc.GaussianBlur(
                    gray,
                    gray,
                    new Size(5, 5),
                    1.5
            );

            Imgproc.HoughCircles(
                    gray,
                    circles,
                    Imgproc.HOUGH_GRADIENT,
                    1.2,
                    18,
                    100,
                    22,
                    5,
                    65
            );

            double bestDistance = Double.MAX_VALUE;
            PointF best = null;

            for (int i = 0; i < circles.cols(); i++) {

                double[] circle = circles.get(0, i);

                if (circle == null) continue;

                float foundX = (float) (circle[0] + left);
                float foundY = (float) (circle[1] + top);

                double distance = Math.hypot(
                        foundX - x,
                        foundY - y
                );

                if (distance < bestDistance && distance < 90) {

                    bestDistance = distance;
                    best = new PointF(foundX, foundY);
                }
            }

            region.release();

            return best;

        } catch (Exception ex) {
            ex.printStackTrace();
            return null;

        } finally {
            source.release();
            gray.release();
            circles.release();
            frame.recycle();
        }
    }

    private int dp(int value) {
        return Math.round(value *
                getResources().getDisplayMetrics().density);
    }

    private WindowManager.LayoutParams newParams(int size) {

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        WindowManager.LayoutParams p =
                new WindowManager.LayoutParams(
                        size,
                        size,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                        PixelFormat.TRANSLUCENT
                );

        p.gravity = Gravity.TOP | Gravity.START;
        return p;
    }

    private Button addButton(
            LinearLayout parent,
            String text,
            View.OnClickListener action) {

        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(11f);
        b.setOnClickListener(action);

        parent.addView(
                b,
                new LinearLayout.LayoutParams(dp(80), dp(42))
        );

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
            tableParams.flags &=
                    ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;

            tableParams.alpha = 1f;
            modeBtn.setText("لعب");

        } else {

            tableParams.flags |=
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;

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
        if (table.getParent() == null) wm.addView(table, tableParams);
        if (bar.getParent() == null) wm.addView(bar, barParams);
    }

    private void showBubble() {
        remove(table);
        remove(bar);
        if (bubble.getParent() == null) {
            wm.addView(bubble, bubbleParams);
        }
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

        final int slop =
                ViewConfiguration.get(this).getScaledTouchSlop();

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
                        if (!moved) showPanel();
                        return true;
                }

                return false;
            }
        });

        return view;
    }

    @Override
    public void onDestroy() {
        stopCapture();
        if (projection != null) {
            projection.stop();
            projection = null;
        }

        super.onDestroy();

        remove(table);
        remove(bar);
        remove(bubble);
    }

    static class TableView extends View {

        private final String[] names = {
                "حافة: أعلى",
                "حافة: أسفل",
                "حافة: يسار",
                "حافة: يمين",
                "مباشر"
        };

        private int cushion = 0;
        boolean editing = false;

        private final PointF topLeft = new PointF();
        private final PointF bottomRight = new PointF();

        private final List<PointF> points = new ArrayList<>();

        private PointF dragged;
        private PointF touchPoint;

        private float offsetX, offsetY;
        private float downX, downY;
        private boolean moved;

        private final Paint paint =
                new Paint(Paint.ANTI_ALIAS_FLAG);

        private final float unit;

        TableView(Context context) {
            super(context);
            unit = context.getResources()
                    .getDisplayMetrics().density;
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
        protected void onSizeChanged(
                int w, int h, int oldW, int oldH) {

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

                    downX = x;
                    downY = y;
                    moved = false;
                    touchPoint = null;
                    dragged = null;

                    for (PointF p : points) {
                        if (near(p, x, y)) {
                            dragged = p;
                            touchPoint = p;
                            break;
                        }
                    }

                    if (dragged == null && near(topLeft, x, y)) {
                        dragged = topLeft;
                    }

                    if (dragged == null && near(bottomRight, x, y)) {
                        dragged = bottomRight;
                    }

                    if (dragged == null && points.size() < 2) {
                        dragged = new PointF(x, y);
                        points.add(dragged);
                        touchPoint = dragged;
                    }

                    if (dragged != null) {
                        offsetX = dragged.x - x;
                        offsetY = dragged.y - y;
                    }

                    invalidate();
                    return true;

                case MotionEvent.ACTION_MOVE:

                    if (Math.hypot(x - downX, y - downY) > 10 * unit) {
                        moved = true;
                    }

                    if (dragged != null && moved) {
                        dragged.set(
                                x + offsetX,
                                y + offsetY
                        );
                        invalidate();
                    }

                    return true;

                case MotionEvent.ACTION_UP:

                    if (!moved && editing && touchPoint != null) {

                        float left = Math.min(topLeft.x, bottomRight.x);
                        float right = Math.max(topLeft.x, bottomRight.x);
                        float top = Math.min(topLeft.y, bottomRight.y);
                        float bottom = Math.max(topLeft.y, bottomRight.y);

                        if (downX >= left && downX <= right
                                && downY >= top && downY <= bottom) {

                            if (getContext() instanceof OverlayService) {

                                OverlayService service =
                                        (OverlayService) getContext();

                                PointF detected =
                                        service.detectCenter(downX, downY);

                                if (detected != null) {
                                    touchPoint.set(
                                            detected.x,
                                            detected.y
                                    );
                                }
                            }
                        }
                    }

                    dragged = null;
                    touchPoint = null;
                    invalidate();
                    return true;

                case MotionEvent.ACTION_CANCEL:
                    dragged = null;
                    touchPoint = null;
                    return true;
            }

            return true;
        }

        private void line(
                Canvas c,
                PointF a,
                PointF b,
                int color) {

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2 * unit);
            paint.setColor(color);

            c.drawLine(a.x, a.y, b.x, b.y, paint);
        }

        private void circle(
                Canvas c,
                PointF p,
                float radius,
                int color) {

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2 * unit);
            paint.setColor(color);

            c.drawCircle(
                    p.x,
                    p.y,
                    radius * unit,
                    paint
            );
        }

        private PointF bouncePoint(
                PointF ball,
                PointF pocket) {

            float left = Math.min(topLeft.x, bottomRight.x);
            float right = Math.max(topLeft.x, bottomRight.x);
            float top = Math.min(topLeft.y, bottomRight.y);
            float bottom = Math.max(topLeft.y, bottomRight.y);

            boolean horizontal = cushion < 2;

            float wall = cushion == 0 ? top
                    : cushion == 1 ? bottom
                    : cushion == 2 ? left
                    : right;

            float a = horizontal ? ball.y : ball.x;
            float b = horizontal ? pocket.y : pocket.x;

            float mirrored = 2 * wall - b;

            if (Math.abs(mirrored - a) < 1f) return null;

            float t = (wall - a) / (mirrored - a);

            if (t < 0f || t > 1f) return null;

            if (horizontal) {

                float x = ball.x + t * (pocket.x - ball.x);

                return x < left || x > right
                        ? null
                        : new PointF(x, wall);
            }

            float y = ball.y + t * (pocket.y - ball.y);

            return y < top || y > bottom
                    ? null
                    : new PointF(wall, y);
        }

        @Override
        protected void onDraw(Canvas c) {

            if (editing) {

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(unit);
                paint.setColor(Color.WHITE);

                c.drawRect(
                        topLeft.x,
                        topLeft.y,
                        bottomRight.x,
                        bottomRight.y,
                        paint
                );

                circle(c, topLeft, 12, Color.WHITE);
                circle(c, bottomRight, 12, Color.WHITE);
            }

            if (points.size() > 0) {
                circle(c, points.get(0), 11, Color.CYAN);
            }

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

                c.drawText(
                        "لا يوجد ارتداد من هذه الحافة",
                        pocket.x,
                        pocket.y - 24 * unit,
                        paint
                );

                return;
            }

            line(c, ball, hit, Color.CYAN);
            line(c, hit, pocket, Color.GREEN);
            circle(c, hit, 6, Color.RED);
        }
    }
}
