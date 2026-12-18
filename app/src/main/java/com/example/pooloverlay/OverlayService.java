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
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public class OverlayService extends Service {

    private static final String TAG = "POOL_DEBUG";
    private static final String CHANNEL_ID = "pool_capture";

    private WindowManager wm;
    private TableView table;
    private LinearLayout bar;
    private TextView bubble;

    private WindowManager.LayoutParams tableParams;
    private WindowManager.LayoutParams barParams;
    private WindowManager.LayoutParams bubbleParams;


    // المسطرة بجانب عمود الشدة
    private RulerView ruler;
    private WindowManager.LayoutParams rulerParams;

    // بعد القفل تُعرض المسطرة في نافذتين على جانبي عصا اللعبة (فجوة)،
    // فلا تغطي أي نافذة منهما العصا ولا تعترض لمسها
    private View rulerL;
    private View rulerR;
    private float gapStart = -1;
    private float gapEnd = -1;
    private boolean rulerOn = false;
    private boolean editing = true;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;

    private Bitmap latestFrame;

    private int debugFrameCount = 0;
    private long lastFrameLogTime = 0;

    private int captureWidth;
    private int captureHeight;

    private boolean openCvInitialized = false;

    private boolean scanning = false;

    // ---- وضع القياس: تتبع الكرة ----
    private boolean tracking = false;
    private boolean editingBeforeTracking;
    private boolean ballMoved;
    private long lastMoveTime;
    private long trackStartTime;
    private float ballRadius;
    private int[] ballColor;
    // البيضاء بلونها، والملونة بصبغتها (لا تتأثر بالظل)، والسوداء بعتمتها
    private static final int WHITE_BALL = 0;
    private static final int COLOR_BALL = 1;
    private static final int DARK_BALL = 2;
    private int ballKind;
    // موضع البيضاء من آخر فحص (إحداثيات الشاشة)، أو null
    private PointF foundCue;
    // قطر الكرة مقيسا من الدوائر المكتشفة (بكسل الشاشة)، أو 0 إذا لم يُقس
    private float foundDiameter = 0;
    private final float[] ballHsv = new float[3];
    private final PointF start = new PointF();
    private final PointF position = new PointF();
    private final PointF velocity = new PointF();
    private int missed;
    private boolean potted;
    private RectF trackArea;
    private final List<PointF> trail = new ArrayList<>();
    private final List<Long> trailTimes = new ArrayList<>();
    private final Runnable watchdog = this::checkTracking;
    private final Runnable attachTracking = () -> {
        if (tracking && virtualDisplay != null && imageReader != null) {
            virtualDisplay.setSurface(imageReader.getSurface());
        }
    };

    private boolean bubbleOnLeft = true;

    // المهمة التي تنتظر الصورة، وتكون null عندما لا نلتقط شيئا
    private Runnable pendingCapture;

    private final Handler mainHandler =
            new Handler(Looper.getMainLooper());

    private final Runnable captureTimeout = this::finishCapture;

    // تستقبل صورة واحدة فقط بعد كل طلب
    private final ImageReader.OnImageAvailableListener frameListener =
            reader -> {

                Image image = null;

                try {

                    image = reader.acquireLatestImage();

                    if (image != null && tracking) {
                        trackFrame(image);
                        return;
                    }

                    if (image == null || pendingCapture == null) {
                        return;
                    }

                    int frameW = image.getWidth();
                    int frameH = image.getHeight();

                    Image.Plane plane = image.getPlanes()[0];

                    int pixelStride = plane.getPixelStride();
                    int rowPadding =
                            plane.getRowStride() - pixelStride * frameW;

                    Bitmap padded = Bitmap.createBitmap(
                            frameW + rowPadding / pixelStride,
                            frameH,
                            Bitmap.Config.ARGB_8888
                    );

                    ByteBuffer buffer = plane.getBuffer();
                    buffer.rewind();
                    padded.copyPixelsFromBuffer(buffer);

                    Bitmap frame = Bitmap.createBitmap(
                            padded, 0, 0, frameW, frameH
                    );

                    if (padded != frame) {
                        padded.recycle();
                    }

                    latestFrame = frame;

                    finishCapture();

                } catch (Exception ex) {

                    android.util.Log.e(TAG, "FRAME_PROCESSING_ERROR", ex);

                } finally {

                    if (image != null) {
                        image.close();
                    }
                }
            };

    // التقاط صورة واحدة ثم تنفيذ المهمة
    private void captureFrame(Runnable done) {

        if (pendingCapture != null || tracking) {
            return;
        }

        pendingCapture = done;

        if (latestFrame != null) {
            latestFrame.recycle();
            latestFrame = null;
        }

        if (virtualDisplay == null || imageReader == null) {
            finishCapture();
            return;
        }

        // التخلص من أي صورة قديمة
        Image old = imageReader.acquireLatestImage();

        if (old != null) {
            old.close();
        }

        virtualDisplay.setSurface(imageReader.getSurface());
        mainHandler.postDelayed(captureTimeout, 1000);
    }

    // إيقاف الالتقاط ثم تنفيذ المهمة
    private void finishCapture() {

        mainHandler.removeCallbacks(captureTimeout);

        if (virtualDisplay != null) {
            virtualDisplay.setSurface(null);
        }

        Runnable done = pendingCapture;

        if (done != null) {
            done.run();
            pendingCapture = null;
        }
    }

    // عند تدوير الشاشة: تغيير حجم الالتقاط ليطابقها
    @Override
    public void onConfigurationChanged(
            android.content.res.Configuration config) {

        super.onConfigurationChanged(config);

        stopTracking();

        // إعادة الفقاعة إلى الحافة بعد تدوير الشاشة
        snapBubble();

        if (virtualDisplay == null) {
            return;
        }

        android.util.DisplayMetrics m =
                new android.util.DisplayMetrics();

        wm.getDefaultDisplay().getRealMetrics(m);

        if (m.widthPixels == captureWidth &&
                m.heightPixels == captureHeight) {
            return;
        }

        captureWidth = m.widthPixels;
        captureHeight = m.heightPixels;

        synchronized (this) {
            if (latestFrame != null) {
                latestFrame.recycle();
                latestFrame = null;
            }
        }

        ImageReader old = imageReader;

        imageReader = ImageReader.newInstance(
                captureWidth,
                captureHeight,
                android.graphics.PixelFormat.RGBA_8888,
                2
        );

        imageReader.setOnImageAvailableListener(
                frameListener,
                new Handler(Looper.getMainLooper())
        );

        virtualDisplay.resize(
                captureWidth,
                captureHeight,
                m.densityDpi
        );

        virtualDisplay.setSurface(null);

        if (old != null) {
            old.close();
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();

        android.util.Log.d(TAG, "SERVICE_CREATED");

        wm = (WindowManager) getSystemService(WINDOW_SERVICE);

        tableParams = newParams(
                WindowManager.LayoutParams.MATCH_PARENT
        );

        tableParams.flags |=
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;

        table = new TableView(this);

        barParams = newParams(
                WindowManager.LayoutParams.WRAP_CONTENT
        );

        barParams.gravity =
                Gravity.LEFT | Gravity.CENTER_VERTICAL;

        bar = createBar();

        bubbleParams = newParams(
                WindowManager.LayoutParams.WRAP_CONTENT
        );

        bubbleParams.y = dp(120);

        // السماح للفقاعة بالخروج من حافة الشاشة
        bubbleParams.flags |=
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS |
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;

        if (Build.VERSION.SDK_INT >= 28) {
            bubbleParams.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams
                            .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        bubbleParams.x = -dp(23);

        bubble = createBubble();
        paintBubble();

        applyMode();
        showPanel();
    }

    @Override
    public int onStartCommand(
            Intent intent,
            int flags,
            int startId) {

        android.util.Log.d(TAG, "SERVICE_START_COMMAND");

        if (intent != null &&
                intent.hasExtra("projectionData")) {

            int resultCode = intent.getIntExtra(
                    "resultCode",
                    Activity.RESULT_CANCELED
            );

            Intent data;

            if (Build.VERSION.SDK_INT >= 33) {

                data = intent.getParcelableExtra(
                        "projectionData",
                        Intent.class
                );

            } else {

                data = intent.getParcelableExtra(
                        "projectionData"
                );
            }

            if (data != null) {

                android.util.Log.d(
                        TAG,
                        "PROJECTION_DATA_RECEIVED"
                );

                startCaptureForeground();

                MediaProjectionManager manager =
                        (MediaProjectionManager)
                                getSystemService(
                                        MEDIA_PROJECTION_SERVICE
                                );

                try {

                    projection = manager.getMediaProjection(
                            resultCode,
                            data
                    );

                    if (projection != null) {

                        android.util.Log.d(
                                TAG,
                                "MEDIA_PROJECTION_CREATED"
                        );

                        startScreenCapture();

                    } else {

                        android.util.Log.e(
                                TAG,
                                "MEDIA_PROJECTION_IS_NULL"
                        );
                    }

                } catch (Exception ex) {

                    android.util.Log.e(
                            TAG,
                            "PROJECTION_CREATION_ERROR",
                            ex
                    );
                }

            } else {

                android.util.Log.e(
                        TAG,
                        "PROJECTION_DATA_IS_NULL"
                );
            }

        } else {

            android.util.Log.e(
                    TAG,
                    "NO_PROJECTION_DATA_IN_INTENT"
            );
        }

        return START_NOT_STICKY;
    }

    private void startCaptureForeground() {

        NotificationManager nm =
                (NotificationManager)
                        getSystemService(NOTIFICATION_SERVICE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            NotificationChannel channel =
                    new NotificationChannel(
                            CHANNEL_ID,
                            "Pool screen capture",
                            NotificationManager.IMPORTANCE_LOW
                    );

            nm.createNotificationChannel(channel);
        }

        Notification notification;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            notification = new Notification.Builder(
                    this,
                    CHANNEL_ID
            )
                    .setContentTitle("DzakariaJ")
                    .setContentText("التقاط الشاشة نشط")
                    .setSmallIcon(
                            android.R.drawable.ic_menu_camera
                    )
                    .build();

        } else {

            notification = new Notification.Builder(this)
                    .setContentTitle("DzakariaJ")
                    .setContentText("التقاط الشاشة نشط")
                    .setSmallIcon(
                            android.R.drawable.ic_menu_camera
                    )
                    .build();
        }

        if (Build.VERSION.SDK_INT >= 29) {

            startForeground(
                    1,
                    notification,
                    android.content.pm.ServiceInfo
                            .FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            );

        } else {

            startForeground(1, notification);
        }
    }

    private void startScreenCapture() {

        android.util.Log.d(TAG, "CAPTURE_STARTING");

        try {

            android.util.DisplayMetrics metrics =
                    new android.util.DisplayMetrics();

            wm.getDefaultDisplay().getRealMetrics(metrics);

            int width = metrics.widthPixels;
            int height = metrics.heightPixels;
            int density = metrics.densityDpi;

            captureWidth = width;
            captureHeight = height;

            android.util.Log.d(
                    TAG,
                    "SCREEN_SIZE=" + width +
                            "x" + height +
                            " DENSITY=" + density
            );

            imageReader = ImageReader.newInstance(
                    width,
                    height,
                    android.graphics.PixelFormat.RGBA_8888,
                    2
            );

            Handler handler =
                    new Handler(Looper.getMainLooper());

            imageReader.setOnImageAvailableListener(
                    frameListener,
                    handler
            );

            projection.registerCallback(
                    new MediaProjection.Callback() {

                        @Override
                        public void onStop() {

                            android.util.Log.e(
                                    TAG,
                                    "PROJECTION_STOPPED"
                            );

                            stopCapture();
                        }
                    },
                    handler
            );

            virtualDisplay =
                    projection.createVirtualDisplay(
                            "PoolOverlayCapture",
                            width,
                            height,
                            density,
                            DisplayManager
                                    .VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            null,
                            null,
                            handler
                    );

            if (virtualDisplay != null) {

                android.util.Log.d(
                        TAG,
                        "VIRTUAL_DISPLAY_CREATED"
                );

            } else {

                android.util.Log.e(
                        TAG,
                        "VIRTUAL_DISPLAY_IS_NULL"
                );
            }

        } catch (Exception ex) {

            android.util.Log.e(
                    TAG,
                    "CAPTURE_START_ERROR",
                    ex
            );
        }
    }

    private void stopCapture() {

        android.util.Log.d(TAG, "STOP_CAPTURE_CALLED");

        tracking = false;
        mainHandler.removeCallbacks(watchdog);
        mainHandler.removeCallbacks(attachTracking);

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

                if (!latestFrame.isRecycled()) {
                    latestFrame.recycle();
                }

                latestFrame = null;
            }
        }
    }

    // اكتشاف أقرب دائرة حقيقية إلى موضع الإصبع
    private PointF detectCenter(
            float screenX,
            float screenY,
            float tableWidth) {

        android.util.Log.d(
                TAG,
                "DETECT_START SCREEN_X=" +
                        screenX +
                        " SCREEN_Y=" +
                        screenY
        );

        if (!openCvInitialized) {

            try {

                openCvInitialized =
                        OpenCVLoader.initLocal();

            } catch (Exception ex) {

                android.util.Log.e(
                        TAG,
                        "OPENCV_INIT_ERROR",
                        ex
                );

                return null;
            }
        }

        if (!openCvInitialized) {

            android.util.Log.e(
                    TAG,
                    "OPENCV_INIT_FAILED"
            );

            return null;
        }

        android.util.Log.d(TAG, "OPENCV_READY");

        Bitmap frame;

        synchronized (this) {

            if (latestFrame == null) {

                android.util.Log.e(
                        TAG,
                        "DETECT_FAILED: NO_FRAME_RECEIVED"
                );

                return null;
            }

            if (latestFrame.isRecycled()) {

                android.util.Log.e(
                        TAG,
                        "DETECT_FAILED: FRAME_RECYCLED"
                );

                return null;
            }

            frame = latestFrame.copy(
                    Bitmap.Config.ARGB_8888,
                    false
            );
        }

        if (frame == null) {

            android.util.Log.e(
                    TAG,
                    "DETECT_FAILED: FRAME_COPY_FAILED"
            );

            return null;
        }

        Mat source = new Mat();
        Mat region = null;
        Mat gray = new Mat();
        Mat circles = new Mat();

        try {

            android.util.Log.d(
                    TAG,
                    "DETECT_FRAME_SIZE=" +
                            frame.getWidth() +
                            "x" +
                            frame.getHeight()
            );

            org.opencv.android.Utils.bitmapToMat(
                    frame,
                    source
            );

            // تحويل إحداثيات الشاشة إلى إحداثيات الصورة
            android.util.DisplayMetrics metrics =
                    new android.util.DisplayMetrics();

            wm.getDefaultDisplay().getRealMetrics(metrics);

            float scaleX =
                    (float) source.cols() /
                            metrics.widthPixels;

            float scaleY =
                    (float) source.rows() /
                            metrics.heightPixels;

            float imageX = screenX * scaleX;
            float imageY = screenY * scaleY;

            int cx = Math.round(imageX);
            int cy = Math.round(imageY);

            // منطقة البحث حول الإصبع
            int radius = 110;

            int left = Math.max(0, cx - radius);
            int top = Math.max(0, cy - radius);

            int right = Math.min(
                    source.cols(),
                    cx + radius
            );

            int bottom = Math.min(
                    source.rows(),
                    cy + radius
            );

            android.util.Log.d(
                    TAG,
                    "DETECT_ROI left=" + left +
                            " top=" + top +
                            " right=" + right +
                            " bottom=" + bottom
            );

            android.util.Log.d(
                    TAG,
                    "TOUCH_IMAGE_COORDINATES X=" +
                            imageX +
                            " Y=" +
                            imageY
            );

            if (right <= left || bottom <= top) {

                android.util.Log.e(
                        TAG,
                        "DETECT_FAILED: INVALID_REGION"
                );

                return null;
            }

            region = source.submat(
                    top,
                    bottom,
                    left,
                    right
            );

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

            // حجم الكرة المتوقع نسبة إلى عرض الطاولة
            float ballScale = tableWidth * scaleX;
            int minR = Math.max(5, Math.round(ballScale / 80f));
            int maxR = Math.max(minR + 4, Math.round(ballScale / 58f));

            Imgproc.HoughCircles(
                    gray,
                    circles,
                    Imgproc.HOUGH_GRADIENT,
                    1.0,
                    minR * 2,
                    60,
                    12,
                    minR,
                    maxR
            );

            int circleCount = circles.cols();

            android.util.Log.d(
                    TAG,
                    "CIRCLES_FOUND=" + circleCount
            );

            double bestDistance = Double.MAX_VALUE;

            PointF best = null;

            for (int i = 0; i < circleCount; i++) {

                double[] circle = circles.get(0, i);

                if (circle == null || circle.length < 3) {
                    continue;
                }

                float foundX =
                        (float) (circle[0] + left);

                float foundY =
                        (float) (circle[1] + top);

                float foundRadius =
                        (float) circle[2];

                double distance = Math.hypot(
                        foundX - cx,
                        foundY - cy
                );

                android.util.Log.d(
                        TAG,
                        "CIRCLE #" + i +
                                " X=" + foundX +
                                " Y=" + foundY +
                                " R=" + foundRadius +
                                " DISTANCE=" + distance
                );

                // قبول أقرب دائرة فقط ضمن 90 بكسل من اللمس
                if (distance < bestDistance &&
                        distance < maxR * 1.8) {

                    bestDistance = distance;

                    best = new PointF(
                            foundX,
                            foundY
                    );
                }
            }

            if (best == null) {

                android.util.Log.e(
                        TAG,
                        "DETECT_FAILED: NO_CIRCLE_NEAR_TAP"
                );

                return null;
            }

            // إعادة الإحداثيات من الصورة إلى الشاشة
            float resultX = best.x / scaleX;
            float resultY = best.y / scaleY;

            PointF result = new PointF(
                    resultX,
                    resultY
            );

            android.util.Log.d(
                    TAG,
                    "DETECT_SUCCESS " +
                            "CENTER_X=" + result.x +
                            " CENTER_Y=" + result.y +
                            " DISTANCE=" + bestDistance
            );

            return result;

        } catch (Exception ex) {

            android.util.Log.e(
                    TAG,
                    "DETECTION_EXCEPTION",
                    ex
            );

            return null;

        } finally {

            if (region != null) {
                region.release();
            }

            source.release();
            gray.release();
            circles.release();

            frame.recycle();
        }
    }

    // إخفاء رسوماتنا ثم التقاط صورة والبحث عن كل الكرات
    private void scanBalls() {

        if (scanning || pendingCapture != null) {
            return;
        }

        scanning = true;
        table.setVisibility(View.INVISIBLE);
        bar.setVisibility(View.INVISIBLE);
        bubble.setVisibility(View.INVISIBLE);

        mainHandler.postDelayed(() -> {

            if (pendingCapture != null) {
                showAfterScan(null);
                return;
            }

            captureFrame(() -> showAfterScan(findBalls(table.screenRect())));

        }, 300);
    }

    private void showAfterScan(List<PointF> found) {

        scanning = false;
        table.setVisibility(View.VISIBLE);
        bar.setVisibility(View.VISIBLE);
        bubble.setVisibility(View.VISIBLE);
        table.measuredDiameter = found == null ? 0 : foundDiameter;
        table.setBalls(found, found == null ? null : foundCue);

        if (found == null) {
            Toast.makeText(
                    this,
                    "تعذّر فحص الكرات، اضغط الحافة مرة أخرى",
                    Toast.LENGTH_SHORT
            ).show();
        }
    }

    // كل الكرات داخل الطاولة (إحداثيات الشاشة)، أو null إذا فشل الفحص
    private List<PointF> findBalls(RectF area) {

        if (!openCvInitialized) {
            openCvInitialized = OpenCVLoader.initLocal();
        }

        if (!openCvInitialized ||
                latestFrame == null ||
                latestFrame.isRecycled()) {
            return null;
        }

        Bitmap frame = latestFrame.copy(Bitmap.Config.ARGB_8888, false);

        Mat source = new Mat();
        Mat gray = new Mat();
        Mat circles = new Mat();
        Mat region = null;

        try {

            org.opencv.android.Utils.bitmapToMat(frame, source);

            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(m);

            float scaleX = (float) source.cols() / m.widthPixels;
            float scaleY = (float) source.rows() / m.heightPixels;

            int left = Math.max(0, Math.round(area.left * scaleX));
            int top = Math.max(0, Math.round(area.top * scaleY));
            int right = Math.min(source.cols(), Math.round(area.right * scaleX));
            int bottom = Math.min(source.rows(), Math.round(area.bottom * scaleY));

            if (right <= left || bottom <= top) {
                return null;
            }

            region = source.submat(top, bottom, left, right);

            Imgproc.cvtColor(region, gray, Imgproc.COLOR_RGBA2GRAY);
            Imgproc.GaussianBlur(gray, gray, new Size(5, 5), 1.5);

            float ballScale = area.width() * scaleX;
            int minR = Math.max(5, Math.round(ballScale / 80f));
            int maxR = Math.max(minR + 4, Math.round(ballScale / 58f));

            Imgproc.HoughCircles(
                    gray, circles, Imgproc.HOUGH_GRADIENT,
                    1.0, minR * 2, 60, 15, minR, maxR);

            double[] felt = feltColor(region);
            List<PointF> result = new ArrayList<>();
            List<Double> radii = new ArrayList<>();
            foundCue = null;
            foundDiameter = 0;
            float whitest = 0.55f;
            for (int i = 0; i < circles.cols(); i++) {

                double[] c = circles.get(0, i);

                if (c == null || c.length < 3) {
                    continue;
                }

                // تجاهل الدوائر التي لونها مثل لون القماش
                if (!differsFromFelt(region, c, felt)) {
                    continue;
                }

                PointF found = new PointF(
                        (float) (c[0] + left) / scaleX,
                        (float) (c[1] + top) / scaleY);
                result.add(found);
                radii.add(c[2]);

                // البيضاء: أكثر الكرات بياضا
                float white = whiteShare(region, c);

                if (white > whitest) {
                    whitest = white;
                    foundCue = found;
                }
            }

            // قطر الكرة: وسيط أنصاف الأقطار المكتشفة (يتجاهل الخطأ العرضي)
            if (radii.size() >= 3) {
                java.util.Collections.sort(radii);
                float diameter = (float) (2 * radii.get(radii.size() / 2)
                        / scaleX);

                // نقبله فقط إذا كان قريبا من الحجم المتوقع
                if (diameter > area.width() * 0.026f &&
                        diameter < area.width() * 0.038f) {
                    foundDiameter = diameter;
                }
            }

            return result;

        } catch (Exception ex) {

            android.util.Log.e(TAG, "BALL_SCAN_ERROR", ex);
            return null;

        } finally {

            if (region != null) {
                region.release();
            }

            source.release();
            gray.release();
            circles.release();
            frame.recycle();
        }
    }

    // نسبة البياض داخل الدائرة
    private static float whiteShare(Mat region, double[] circle) {
        int r = (int) (circle[2] * 0.75);
        int white = 0;
        int total = 0;

        for (int dy = -r; dy <= r; dy += 2) {
            for (int dx = -r; dx <= r; dx += 2) {
                int x = (int) circle[0] + dx;
                int y = (int) circle[1] + dy;

                if (dx * dx + dy * dy > r * r ||
                        x < 0 || y < 0 ||
                        x >= region.cols() || y >= region.rows()) {
                    continue;
                }

                double[] px = region.get(y, x);
                double max = Math.max(px[0], Math.max(px[1], px[2]));
                double min = Math.min(px[0], Math.min(px[1], px[2]));
                total++;

                if (max > 150 && max - min < 0.3 * max) {
                    white++;
                }
            }
        }

        return total == 0 ? 0 : (float) white / total;
    }

    // لون القماش: وسيط عينات من كل أنحاء الطاولة
    private static double[] feltColor(Mat region) {

        double[] result = new double[3];
        double[][] samples = new double[3][400];

        for (int i = 0; i < 400; i++) {

            double[] px = region.get(
                    (i / 20) * (region.rows() - 1) / 19,
                    (i % 20) * (region.cols() - 1) / 19);

            for (int k = 0; k < 3; k++) {
                samples[k][i] = px[k];
            }
        }

        for (int k = 0; k < 3; k++) {
            java.util.Arrays.sort(samples[k]);
            result[k] = samples[k][200];
        }

        return result;
    }

    private static boolean differsFromFelt(
            Mat region, double[] circle, double[] felt) {

        int different = 0;
        int total = 0;
        double half = circle[2] * 0.6;

        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {

                int x = (int) Math.round(circle[0] + dx * half / 2);
                int y = (int) Math.round(circle[1] + dy * half / 2);

                if (x < 0 || y < 0 || x >= region.cols() || y >= region.rows()) {
                    continue;
                }

                double[] px = region.get(y, x);
                total++;

                if (Math.abs(px[0] - felt[0]) +
                        Math.abs(px[1] - felt[1]) +
                        Math.abs(px[2] - felt[2]) > 60) {
                    different++;
                }
            }
        }

        return total > 0 && different * 2 > total;
    }

    private void startTracking() {

        PointF ball = table.firstBallOnScreen();

        if (ball == null) {
            Toast.makeText(this, "ضع دائرة على الكرة أولا",
                    Toast.LENGTH_SHORT).show();
            return;
        }

        if (scanning || pendingCapture != null ||
                virtualDisplay == null || imageReader == null) {
            return;
        }

        trackArea = table.screenRect();
        ballRadius = trackArea.width() / 68f;
        ballColor = null;
        ballMoved = false;
        missed = 0;
        potted = false;
        start.set(ball.x, ball.y);
        position.set(ball.x, ball.y);
        velocity.set(0, 0);
        trail.clear();
        trailTimes.clear();
        trackStartTime = SystemClock.uptimeMillis();
        tracking = true;

        // إخفاء الرسوم وتمرير اللمس إلى اللعبة
        editingBeforeTracking = editing;
        editing = false;
        table.tracking = true;
        applyMode();

        // التخلص من أي صورة قديمة
        Image old = imageReader.acquireLatestImage();

        if (old != null) {
            old.close();
        }

        mainHandler.postDelayed(attachTracking, 300);
        mainHandler.postDelayed(watchdog, 500);

        Toast.makeText(this, "اضرب الكرة الآن", Toast.LENGTH_SHORT).show();
    }

    private void checkTracking() {

        if (!tracking) {
            return;
        }

        long now = SystemClock.uptimeMillis();

        if ((ballMoved && now - lastMoveTime > 1200) ||
                now - trackStartTime > 30000) {
            stopTracking();
        } else {
            mainHandler.postDelayed(watchdog, 300);
        }
    }

    private void stopTracking() {

        if (!tracking) {
            return;
        }

        tracking = false;
        mainHandler.removeCallbacks(watchdog);
        mainHandler.removeCallbacks(attachTracking);

        if (virtualDisplay != null) {
            virtualDisplay.setSurface(null);
        }

        table.tracking = false;
        editing = editingBeforeTracking;
        applyMode();

        if (ballMoved) {
            table.setTrail(trail);
            table.setReport(analyze(trail, trailTimes, trackArea));
            Toast.makeText(this, "سجلت " + trail.size() + " موضعا للكرة",
                    Toast.LENGTH_LONG).show();
        } else {
            // يظهر المستطيل دائما، حتى عند الفشل
            table.setReport(java.util.Arrays.asList(
                    "لم أر الكرة تتحرك",
                    "ضع الدائرة على مركز الكرة ثم أعد القياس"));
        }
    }

    // قراءة لون بكسل مباشرة من الصورة (أسرع من تحويلها كلها)
    private static void readPixel(Image.Plane plane, int x, int y, int[] out) {

        ByteBuffer buffer = plane.getBuffer();
        int i = y * plane.getRowStride() + x * plane.getPixelStride();

        out[0] = buffer.get(i) & 255;
        out[1] = buffer.get(i + 1) & 255;
        out[2] = buffer.get(i + 2) & 255;
    }

    // صبغة (0-360) وتشبع (0-1) وسطوع (0-255)
    private static void toHsv(int[] px, float[] out) {
        int max = Math.max(px[0], Math.max(px[1], px[2]));
        int min = Math.min(px[0], Math.min(px[1], px[2]));
        float delta = max - min;
        float hue = 0;
        if (delta > 0) {
            if (max == px[0]) {
                hue = 60 * ((px[1] - px[2]) / delta);
            } else if (max == px[1]) {
                hue = 60 * ((px[2] - px[0]) / delta + 2);
            } else {
                hue = 60 * ((px[0] - px[1]) / delta + 4);
            }
        }
        out[0] = hue < 0 ? hue + 360 : hue;
        out[1] = max == 0 ? 0 : delta / max;
        out[2] = max;
    }

    // القرص الأبيض الذي يحمل الرقم
    private static boolean isWhitish(float[] hsv) {
        return hsv[1] < 0.22f && hsv[2] > 165;
    }

    private boolean isBallColor(int[] px) {
        if (ballKind == WHITE_BALL) {
            return Math.abs(px[0] - ballColor[0]) +
                    Math.abs(px[1] - ballColor[1]) +
                    Math.abs(px[2] - ballColor[2]) < 90;
        }

        float[] hsv = new float[3];
        toHsv(px, hsv);

        if (ballKind == DARK_BALL) {
            return hsv[2] < 105 && (hsv[1] < 0.5f || hsv[2] < 60);
        }

        float difference = Math.abs(hsv[0] - ballHsv[0]);
        difference = Math.min(difference, 360 - difference);

        return difference < 13 && hsv[1] > 0.3f && hsv[2] > 55 &&
                Math.abs(hsv[1] - ballHsv[1]) < 0.35f;
    }

    // نوع الكرة ولونها الأساسي من كل وجهها، دون القرص الأبيض
    private void learnBall(Image.Plane plane, int w, int h) {
        List<float[]> colored = new ArrayList<>();
        int r = Math.round(ballRadius * 0.85f);
        int total = 0;
        int dark = 0;
        int[] px = new int[3];

        for (int dy = -r; dy <= r; dy += 2) {
            for (int dx = -r; dx <= r; dx += 2) {
                int x = Math.round(position.x) + dx;
                int y = Math.round(position.y) + dy;

                if (dx * dx + dy * dy > r * r ||
                        x < 0 || y < 0 || x >= w || y >= h) {
                    continue;
                }

                total++;
                readPixel(plane, x, y, px);
                float[] hsv = new float[3];
                toHsv(px, hsv);

                if (hsv[2] < 90) {
                    dark++;
                } else if (hsv[1] > 0.4f) {
                    colored.add(hsv);
                }
            }
        }

        ballKind = WHITE_BALL;

        if (total == 0) {
            return;
        }

        if (dark > total * 0.4f) {
            ballKind = DARK_BALL;
        } else if (colored.size() > total * 0.22f) {
            ballKind = COLOR_BALL;

            // الوسيط حول أول عينة حتى لا تنقسم الصبغة الحمراء بين 0 و360
            float base = colored.get(colored.size() / 2)[0];

            for (int k = 0; k < 3; k++) {
                float[] values = new float[colored.size()];

                for (int i = 0; i < values.length; i++) {
                    float v = colored.get(i)[k];

                    if (k == 0) {
                        v = ((v - base + 540) % 360) - 180;
                    }

                    values[i] = v;
                }

                java.util.Arrays.sort(values);
                ballHsv[k] = values[values.length / 2];
            }

            ballHsv[0] = (ballHsv[0] + base + 360) % 360;
        }
    }

    // مركز الكرة الملونة: لونها مع القرص الأبيض، حتى لا ينزاح المركز
    private void centerOnBall(Image.Plane plane, int w, int h, PointF center) {
        int[] px = new int[3];
        float[] hsv = new float[3];
        int r = Math.round(ballRadius * 1.1f);
        int found = 0;
        float sumX = 0;
        float sumY = 0;

        for (int dy = -r; dy <= r; dy += 2) {
            for (int dx = -r; dx <= r; dx += 2) {
                int x = Math.round(center.x) + dx;
                int y = Math.round(center.y) + dy;

                if (dx * dx + dy * dy > r * r ||
                        x < 0 || y < 0 || x >= w || y >= h) {
                    continue;
                }

                readPixel(plane, x, y, px);
                toHsv(px, hsv);

                if (isWhitish(hsv) || isBallColor(px)) {
                    found++;
                    sumX += x;
                    sumY += y;
                }
            }
        }

        if (found > 0) {
            center.set(sumX / found, sumY / found);
        }
    }

    // نسبة لون الكرة داخل دائرة، ومركز تلك البكسلات
    private float density(Image.Plane plane, int w, int h,
                          float cx, float cy, PointF center) {

        int[] px = new int[3];
        int r = Math.round(ballRadius);
        int total = 0;
        int found = 0;
        float sumX = 0;
        float sumY = 0;

        for (int dy = -r; dy <= r; dy += 2) {
            for (int dx = -r; dx <= r; dx += 2) {

                int x = Math.round(cx) + dx;
                int y = Math.round(cy) + dy;

                if (dx * dx + dy * dy > r * r ||
                        x < 0 || y < 0 || x >= w || y >= h) {
                    continue;
                }

                total++;
                readPixel(plane, x, y, px);

                if (isBallColor(px)) {
                    found++;
                    sumX += x;
                    sumY += y;
                }
            }
        }

        if (center != null && found > 0) {
            center.set(sumX / found, sumY / found);
        }

        return total == 0 ? 0 : (float) found / total;
    }

    // لون الكرة: وسيط البكسلات حول مركز الدائرة
    private int[] sampleColor(Image.Plane plane, int w, int h) {

        List<int[]> samples = new ArrayList<>();
        int r = Math.round(ballRadius * 0.6f);

        for (int dy = -r; dy <= r; dy += 2) {
            for (int dx = -r; dx <= r; dx += 2) {

                int x = Math.round(position.x) + dx;
                int y = Math.round(position.y) + dy;

                if (x >= 0 && y >= 0 && x < w && y < h) {
                    int[] px = new int[3];
                    readPixel(plane, x, y, px);
                    samples.add(px);
                }
            }
        }

        if (samples.isEmpty()) {
            return null;
        }

        int[] result = new int[3];

        for (int k = 0; k < 3; k++) {

            int[] values = new int[samples.size()];

            for (int i = 0; i < values.length; i++) {
                values[i] = samples.get(i)[k];
            }

            java.util.Arrays.sort(values);
            result[k] = values[values.length / 2];
        }

        return result;
    }

    private void trackFrame(Image image) {

        Image.Plane plane = image.getPlanes()[0];
        int w = image.getWidth();
        int h = image.getHeight();

        if (ballColor == null) {
            ballColor = sampleColor(plane, w, h);
            learnBall(plane, w, h);
            return;
        }

        // دخلت الحفرة: لا نتبع ما يظهر بعدها
        if (potted) {
            return;
        }

        float px = position.x + velocity.x;
        float py = position.y + velocity.y;
        // إذا أضعنا الكرة نبحث عنها في كل الطاولة
        float reach = missed >= 2
                ? trackArea.right - trackArea.left
                : ballRadius * 6 * (1 + missed);

        int left = Math.max(0, (int) Math.max(trackArea.left, px - reach));
        int right = Math.min(w - 1, (int) Math.min(trackArea.right, px + reach));
        int top = Math.max(0, (int) Math.max(trackArea.top, py - reach));
        int bottom = Math.min(h - 1, (int) Math.min(trackArea.bottom, py + reach));

        int[] color = new int[3];
        double bestDistance = Double.MAX_VALUE;
        PointF best = null;

        for (int y = top; y <= bottom; y += 4) {
            for (int x = left; x <= right; x += 4) {

                double d = Math.hypot(x - px, y - py);

                if (d >= bestDistance) {
                    continue;
                }

                readPixel(plane, x, y, color);

                if (isBallColor(color) &&
                        density(plane, w, h, x, y, null) >
                                (ballKind == WHITE_BALL ? 0.35f : 0.22f)) {
                    bestDistance = d;
                    best = new PointF(x, y);
                }
            }
        }

        // قرب حفرة، القفزة البعيدة ليست كرتنا (مثل عودة البيضاء)
        if (best != null && ballMoved && nearPocket(position, 3.5f) &&
                Math.hypot(best.x - position.x, best.y - position.y)
                        > ballRadius * 7) {
            best = null;
        }

        // فتحة الحفرة سوداء مثل الكرة 8
        if (best != null && ballKind == DARK_BALL && ballMoved &&
                nearPocket(best, 1.6f)) {
            best = null;
        }

        if (best == null) {
            missed++;

            if (ballMoved && missed >= 12 && nearPocket(position, 3.5f)) {
                potted = true;
                return;
            }

            // لا ننهي القياس بمجرد ضياع الكرة للحظة
            if (ballMoved && missed < 90) {
                lastMoveTime = SystemClock.uptimeMillis();
            }

            return;
        }

        // توسيط الموضع على الكرة
        for (int i = 0; i < 3; i++) {
            if (ballKind == WHITE_BALL) {
                density(plane, w, h, best.x, best.y, best);
            } else {
                centerOnBall(plane, w, h, best);
            }
        }

        float stepX = best.x - position.x;
        float stepY = best.y - position.y;

        velocity.set(stepX / (1 + missed), stepY / (1 + missed));
        position.set(best.x, best.y);
        missed = 0;

        if (Math.hypot(best.x - start.x, best.y - start.y) > ballRadius) {
            ballMoved = true;
        }

        if (Math.hypot(stepX, stepY) > 2) {
            lastMoveTime = SystemClock.uptimeMillis();
        }

        // لا نسجل الكرة وهي واقفة قبل الضربة
        if (ballMoved) {
            trail.add(new PointF(best.x, best.y));
            trailTimes.add(image.getTimestamp());
        }
    }

    private boolean nearPocket(PointF p, float radii) {
        float middle = (trackArea.left + trackArea.right) / 2;
        float[] xs = {trackArea.left, middle, trackArea.right};
        float[] ys = {trackArea.top, trackArea.bottom};

        for (float x : xs) {
            for (float y : ys) {
                if (Math.hypot(p.x - x, p.y - y) < ballRadius * radii) {
                    return true;
                }
            }
        }

        return false;
    }

    // تحليل الأثر: زوايا الارتداد والسرعة والتباطؤ
    static List<String> analyze(
            List<PointF> p, List<Long> times, RectF area) {

        List<String> report = new ArrayList<>();
        float width = area.right - area.left;
        float near = width * 0.045f;
        List<Integer> bounces = new ArrayList<>();
        List<Boolean> sideWall = new ArrayList<>();

        // الارتداد: انعكاس الاتجاه قرب حافة
        for (int i = 2; i + 2 < p.size(); i++) {

            PointF a = p.get(i - 2);
            PointF m = p.get(i);
            PointF b = p.get(i + 2);

            boolean x = (m.x - a.x) * (b.x - m.x) < 0 &&
                    Math.min(m.x - area.left, area.right - m.x) < near;

            boolean y = (m.y - a.y) * (b.y - m.y) < 0 &&
                    Math.min(m.y - area.top, area.bottom - m.y) < near;

            if ((x || y) && (bounces.isEmpty() ||
                    i - bounces.get(bounces.size() - 1) > 4)) {

                // نختار أقرب موضع إلى الحافة
                int best = i;

                for (int k = i - 1; k <= i + 1; k++) {
                    if (wallDistance(p.get(k), area, x) <
                            wallDistance(p.get(best), area, x)) {
                        best = k;
                    }
                }

                bounces.add(best);
                sideWall.add(x);
            }
        }

        double sumAngle = 0;
        double sumSpeed = 0;
        int angles = 0;
        int speeds = 0;

        for (int n = 0; n < bounces.size(); n++) {

            int i = bounces.get(n);
            int previous = n == 0 ? 0 : bounces.get(n - 1) + 1;
            int next = n + 1 == bounces.size()
                    ? p.size() - 1 : bounces.get(n + 1) - 1;

            int from = Math.max(previous, i - 6);
            int to = Math.min(next, i + 6);

            if (i - 1 - from < 2 || to - i - 1 < 2) {
                continue;
            }

            boolean x = sideWall.get(n);
            double in = angle(p.get(from), p.get(i - 1), x);
            double out = angle(p.get(i + 1), p.get(to), x);
            double v1 = speed(p, times, from, i - 1) / width;
            double v2 = speed(p, times, i + 1, to) / width;

            if (v1 <= 0) {
                continue;
            }

            report.add(String.format(java.util.Locale.US,
                    "%d) in %.1f°  out %.1f°  v %.2f>%.2f  (%.0f%%)",
                    n + 1, in, out, v1, v2, 100 * v2 / v1));

            sumSpeed += v2 / v1;
            speeds++;

            // النسبة غير موثوقة عندما تكون الزاوية صغيرة جدا
            if (in > 8 && in < 82) {
                sumAngle += Math.tan(Math.toRadians(out)) /
                        Math.tan(Math.toRadians(in));
                angles++;
            }
        }

        // التباطؤ: من الأجزاء المستقيمة الطويلة
        List<Double> slowing = new ArrayList<>();
        int begin = 0;

        for (int n = 0; n <= bounces.size(); n++) {

            int end = n == bounces.size() ? p.size() - 1 : bounces.get(n) - 1;
            int third = (end - begin) / 3;

            if (third >= 4) {

                double v1 = speed(p, times, begin, begin + third);
                double v2 = speed(p, times, end - third, end);
                double dt = ((times.get(end - third) + times.get(end)) -
                        (times.get(begin) + times.get(begin + third))) / 2e9;

                if (dt > 0) {
                    slowing.add((v1 - v2) / width / dt);
                }
            }

            if (n < bounces.size()) {
                begin = bounces.get(n) + 1;
            }
        }

        java.util.Collections.sort(slowing);

        report.add(String.format(java.util.Locale.US,
                "bounces %d  points %d", bounces.size(), p.size()));

        report.add(String.format(java.util.Locale.US,
                "distance %.2f", distance(p) / width));

        // سرعة الانطلاق والتباطؤ من أول مقطع قبل أي ارتداد:
        // v² = v0² - 2·a·x  (خط مستقيم بالمربعات الصغرى)
        int firstEnd = bounces.isEmpty()
                ? p.size() - 1 : bounces.get(0) - 1;

        if (firstEnd >= 8) {

            double[] cum = new double[firstEnd + 1];

            for (int i = 1; i <= firstEnd; i++) {
                cum[i] = cum[i - 1] + Math.hypot(
                        p.get(i).x - p.get(i - 1).x,
                        p.get(i).y - p.get(i - 1).y) / width;
            }

            double sx = 0, sy = 0, sxx = 0, sxy = 0;
            int n = 0;

            for (int k = 0; k + 3 <= firstEnd; k++) {

                double v = speed(p, times, k, k + 3) / width;
                double x = (cum[k] + cum[k + 3]) / 2;

                if (v <= 0) {
                    continue;
                }

                sx += x;
                sy += v * v;
                sxx += x * x;
                sxy += x * v * v;
                n++;
            }

            double denominator = n * sxx - sx * sx;

            if (n >= 6 && Math.abs(denominator) > 1e-9) {

                double slope = (n * sxy - sx * sy) / denominator;
                double intercept = (sy - slope * sx) / n;
                double v0 = Math.sqrt(Math.max(intercept, 0));
                double decel = -slope / 2;

                if (decel > 0.001) {
                    report.add(String.format(java.util.Locale.US,
                            "v0 %.2f  decel %.3f  free %.2f",
                            v0, decel, v0 * v0 / (2 * decel)));
                } else {
                    report.add(String.format(java.util.Locale.US,
                            "v0 %.2f", v0));
                }
            }
        }

        if (speeds > 0) {
            report.add(String.format(java.util.Locale.US,
                    "AVG speed kept %.0f%%", 100 * sumSpeed / speeds));
        }

        if (angles > 0) {
            report.add(String.format(java.util.Locale.US,
                    "AVG tan(out)/tan(in) %.3f", sumAngle / angles));
        }

        if (!slowing.isEmpty()) {
            report.add(String.format(java.util.Locale.US,
                    "friction %.3f", slowing.get(slowing.size() / 2)));
        }

        return report;
    }

    private static float distance(List<PointF> p) {

        float total = 0;

        for (int i = 1; i < p.size(); i++) {
            total += (float) Math.hypot(
                    p.get(i).x - p.get(i - 1).x,
                    p.get(i).y - p.get(i - 1).y);
        }

        return total;
    }

    private static float wallDistance(PointF p, RectF area, boolean x) {

        return x ? Math.min(p.x - area.left, area.right - p.x)
                : Math.min(p.y - area.top, area.bottom - p.y);
    }

    // الزاوية مع العمودي على الحافة
    private static double angle(PointF a, PointF b, boolean sideWall) {

        double dx = Math.abs(b.x - a.x);
        double dy = Math.abs(b.y - a.y);

        return Math.toDegrees(
                sideWall ? Math.atan2(dy, dx) : Math.atan2(dx, dy));
    }

    private static double speed(
            List<PointF> p, List<Long> times, int from, int to) {

        double seconds = (times.get(to) - times.get(from)) / 1e9;

        return seconds <= 0 ? 0 :
                Math.hypot(p.get(to).x - p.get(from).x,
                        p.get(to).y - p.get(from).y) / seconds;
    }

    private int dp(int value) {

        return Math.round(
                value *
                        getResources()
                                .getDisplayMetrics()
                                .density
        );
    }

    private WindowManager.LayoutParams newParams(int size) {

        int type =
                Build.VERSION.SDK_INT >=
                        Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams
                        .TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;

        WindowManager.LayoutParams p =
                new WindowManager.LayoutParams(
                        size,
                        size,
                        type,
                        WindowManager.LayoutParams
                                .FLAG_NOT_FOCUSABLE,
                        PixelFormat.TRANSLUCENT
                );

        p.gravity =
                Gravity.TOP | Gravity.LEFT;

        return p;
    }

    private Button addButton(
            LinearLayout parent,
            String text,
            int color,
            View.OnClickListener action) {

        Button b = new Button(this);

        b.setText(text);
        styleButton(b, color);
        b.setOnClickListener(action);

        LinearLayout.LayoutParams p =
                new LinearLayout.LayoutParams(dp(60), dp(34));

        p.setMargins(dp(4), dp(3), dp(4), dp(3));

        parent.addView(b, p);

        return b;
    }

    // كتابة كاملة داخل الزر، بدون الهوامش الافتراضية
    private void styleButton(Button b, int color) {

        b.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        paintButton(b, color, false);
    }

    private void paintButton(Button b, int color, boolean selected) {

        GradientDrawable shape = new GradientDrawable();

        shape.setColor(color);
        shape.setCornerRadius(dp(10));

        if (selected) {
            shape.setStroke(dp(2), Color.WHITE);
        }

        b.setBackground(shape);
    }

    // مقبض لسحب مستطيل الأزرار
    private void addDragHandle(LinearLayout parent) {

        TextView handle = new TextView(this);

        handle.setText("≡");
        handle.setTextColor(Color.WHITE);
        handle.setTextSize(18f);
        handle.setGravity(Gravity.CENTER);

        handle.setOnTouchListener(new View.OnTouchListener() {

            private int startX;
            private int startY;
            private float downX;
            private float downY;
            private boolean dragged;
            private int taps;
            private long tappedAt;

            @Override
            public boolean onTouch(View v, MotionEvent e) {

                if (e.getAction() == MotionEvent.ACTION_DOWN) {

                    startX = barParams.x;
                    startY = barParams.y;
                    downX = e.getRawX();
                    downY = e.getRawY();
                    dragged = false;

                } else if (e.getAction() == MotionEvent.ACTION_UP) {

                    // أربع ضغطات متتالية تغلق التطبيق
                    if (dragged) {
                        taps = 0;
                    } else {
                        taps = e.getEventTime() - tappedAt < 600
                                ? taps + 1 : 1;
                        tappedAt = e.getEventTime();

                        if (taps == 4) {
                            stopSelf();
                        }
                    }

                } else if (e.getAction() == MotionEvent.ACTION_MOVE) {

                    if (Math.hypot(e.getRawX() - downX,
                            e.getRawY() - downY) > dp(8)) {
                        dragged = true;
                    }

                    barParams.x = startX + (int) (e.getRawX() - downX);
                    barParams.y = startY + (int) (e.getRawY() - downY);
                    wm.updateViewLayout(bar, barParams);
                }

                return true;
            }
        });

        parent.addView(
                handle,
                new LinearLayout.LayoutParams(dp(60), dp(30))
        );
    }

    private LinearLayout createBar() {

        LinearLayout layout = new LinearLayout(this);

        layout.setOrientation(
                LinearLayout.VERTICAL
        );

        GradientDrawable panel = new GradientDrawable();
        panel.setColor(Color.argb(200, 22, 24, 28));
        panel.setCornerRadius(dp(14));
        layout.setBackground(panel);

        addDragHandle(layout);

        addButton(
                layout,
                "قياس",
                Color.rgb(0, 121, 107),
                v -> {

                    if (tracking) {
                        stopTracking();
                    } else {
                        startTracking();
                    }
                }
        );

        addButton(
                layout,
                "مسطرة",
                Color.rgb(69, 90, 100),
                v -> {

                    // الضغطات: إظهار ← ضبط (بدل اللمس المباشر) ← إخفاء
                    if (!rulerOn) {

                        rulerOn = true;
                        showRuler();

                    } else if (ruler != null && !ruler.isUnlocked()) {

                        ruler.unlockNow();

                    } else {

                        rulerOn = false;
                        hideRuler();
                    }

                    paintButton((Button) v, Color.rgb(69, 90, 100), rulerOn);
                }
        );

        Button tableBtn = addButton(
                layout,
                "الطاولة",
                Color.rgb(121, 85, 72),
                v -> {

                    table.showTable = !table.showTable;
                    paintButton((Button) v, Color.rgb(121, 85, 72),
                            table.showTable);

                    // السحب يحتاج وضع التعديل
                    if (table.showTable && !editing) {
                        editing = true;
                        applyMode();
                    }

                    table.invalidate();
                }
        );
        paintButton(tableBtn, Color.rgb(121, 85, 72), table.showTable);

        addButton(
                layout,
                "مسح",
                Color.rgb(97, 97, 97),
                v -> {
                    table.clear();
                }
        );

        addButton(
                layout,
                "إخفاء",
                Color.rgb(106, 27, 154),
                v -> showBubble()
        );

        return layout;
    }

    private void applyMode() {

        table.editing = editing;

        if (editing) {

            tableParams.flags &=
                    ~WindowManager.LayoutParams
                            .FLAG_NOT_TOUCHABLE;

            tableParams.alpha = 1f;


        } else {

            tableParams.flags |=
                    WindowManager.LayoutParams
                            .FLAG_NOT_TOUCHABLE;

            tableParams.alpha = 0.8f;

        }

        if (table.getParent() != null) {

            wm.updateViewLayout(
                    table,
                    tableParams
            );
        }

        paintBubble();
        table.invalidate();
    }

    // أخضر: تعديل، برتقالي: لعب
    private void paintBubble() {

        if (bubble == null) {
            return;
        }

        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(editing
                ? Color.rgb(46, 125, 50)
                : Color.rgb(230, 119, 0));
        circle.setStroke(dp(2), Color.WHITE);
        bubble.setBackground(circle);
    }

    private void showPanel() {

        remove(bubble);

        if (table.getParent() == null) {

            wm.addView(
                    table,
                    tableParams
            );
        }

        if (bar.getParent() == null) {

            wm.addView(
                    bar,
                    barParams
            );
        }

        if (rulerOn) {
            showRuler();
        }
    }

    // عمود الأرقام على يمين الخطوط (خارج المستطيلات)
    private int labelWidth() {
        return dp(44);
    }

    // أصغر عرض للنافذة: عمود الأرقام + شريط الخطوط
    private int rulerBase() {
        return labelWidth() + dp(34);
    }

    private void showRuler() {

        if (rulerParams == null) {

            rulerParams = newParams(dp(34));

            // أندرويد 12+ يحجب اللمس عن اللعبة إن مرّ عبر نافذة معتمة:
            // شفافية 0.8 أو أقل تسمح بمروره
            rulerParams.alpha = 0.79f;

            rulerParams.height =
                    WindowManager.LayoutParams.MATCH_PARENT;
            rulerParams.flags |=
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS |
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;

            if (Build.VERSION.SDK_INT >= 28) {
                rulerParams.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams
                                .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
        }

        if (ruler == null) {
            ruler = new RulerView(this);
        }

        // عرض النافذة: الخطوط + عمود الأرقام
        rulerParams.width = rulerBase() + ruler.extension();

        if (!rulerShowing()) {

            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(m);
            rulerParams.x = (int) (m.widthPixels *
                    getSharedPreferences("ruler", Context.MODE_PRIVATE)
                            .getFloat("x", 0.095f));

            // مقفولة: نافذتان بلا لمس وبفجوة على العصا. ضبط: نافذة واحدة
            ruler.applyMode();
        }
    }

    private boolean rulerShowing() {

        return (ruler != null && ruler.getParent() != null) ||
                (rulerL != null && rulerL.getParent() != null) ||
                (rulerR != null && rulerR.getParent() != null);
    }

    private void hideRuler() {

        remove(ruler);
        remove(rulerL);
        remove(rulerR);

        if (ruler != null) {
            ruler.resetLock();
        }
    }

    // نافذة جزء من المسطرة بين x1 وx2 على الشاشة، بلا لمس
    private void addPart(boolean left, int x1, int x2) {

        if (x2 - x1 < dp(6)) {
            return;
        }

        WindowManager.LayoutParams p = newParams(dp(34));
        p.width = x2 - x1;
        p.height = WindowManager.LayoutParams.MATCH_PARENT;
        p.x = x1;
        p.alpha = 0.79f;
        p.flags |= WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS |
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN |
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;

        if (Build.VERSION.SDK_INT >= 28) {
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                    .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        RulerPart part = new RulerPart(this, ruler, x1 - rulerParams.x);

        if (left) {
            rulerL = part;
        } else {
            rulerR = part;
        }

        wm.addView(part, p);
    }

    private void addParts() {

        remove(rulerL);
        remove(rulerR);
        rulerL = null;
        rulerR = null;

        int x = rulerParams.x;
        int right = x + rulerParams.width;
        int margin = dp(6);

        // حافتا العصا (الفجوة) مع هامش حتى لا تلمسها الخطوط
        float gs = Math.max(x, gapStart - margin);
        float ge = Math.min(right - labelWidth(), gapEnd + margin);

        if (ge <= gs) {
            // لا تقع العصا ضمن المسطرة: نافذة واحدة كاملة
            addPart(true, x, right);
        } else {
            addPart(true, x, (int) gs);
            addPart(false, (int) ge, right);
        }
    }

    private void removeParts() {

        remove(rulerL);
        remove(rulerR);
        rulerL = null;
        rulerR = null;
    }

    // تحريك المسطرة أفقيا
    private void moveRuler(int x) {

        rulerParams.x = x;

        if (ruler != null && ruler.getParent() != null) {
            wm.updateViewLayout(ruler, rulerParams);
        }
    }

    // جزء من المسطرة المقفولة: يرسم نفس المسطرة مزاحةً بمقدار offset
    class RulerPart extends View {

        private final RulerView owner;
        private final int offset;

        RulerPart(Context context, RulerView owner, int offset) {
            super(context);
            this.owner = owner;
            this.offset = offset;
        }

        @Override
        protected void onDraw(Canvas c) {

            c.save();
            c.translate(-offset, 0);
            owner.drawAll(c, rulerParams.width, getHeight());
            c.restore();
        }
    }

    // تدريجات الشدة: ست علامات رئيسية (0 إلى 5) تضبط كل واحدة على
    // مستطيلها، وبينها خطوط رفيعة تُحسب تلقائيا بعد انتهاء التحرير
    class RulerView extends View {

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float unit;

        // مواضع العلامات الست كنسبة من ارتفاع الشاشة
        private final float[] marks = new float[6];
        private final float[] startMarks = new float[6];

        // طول الجزء الممتد من الخطوط (بكسل)، يضبطه المستخدم بسحب المقبض
        private int extension;
        private int startWidth;

        private boolean unlocked;
        private int part;
        private float downX;
        private float downY;
        private int startX;
        private boolean dragged;
        private float startGapStart;
        private float startGapEnd;

        private final Runnable lock = () -> {
            unlocked = false;
            applyMode();
            invalidate();
        };

        RulerView(Context context) {

            super(context);

            unit = context.getResources().getDisplayMetrics().density;

            SharedPreferences prefs = context
                    .getSharedPreferences("ruler", Context.MODE_PRIVATE);

            if (prefs.contains("m0")) {
                for (int i = 0; i < 6; i++) {
                    marks[i] = prefs.getFloat("m" + i, 0.331f
                            + (0.827f - 0.331f) * i / 5f);
                }
            } else {
                // القديمة (طرفان فقط) أو أول مرة: توزيع متساو
                float top = prefs.getFloat("top", 0.331f);
                float bottom = prefs.getFloat("bottom", 0.827f);

                for (int i = 0; i < 6; i++) {
                    marks[i] = top + (bottom - top) * i / 5f;
                }
            }

            // الامتداد بالـdp (الافتراضي 120)
            extension = Math.round(prefs.getFloat("ext", 120f) * unit);

            // مكان عصا اللعبة (الفجوة): نسبتان من عرض الشاشة
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            gapStart = dm.widthPixels * prefs.getFloat("gs", 0.0625f);
            gapEnd = dm.widthPixels * prefs.getFloat("ge", 0.094f);

            // أول مرة: مفتوحة للضبط
            unlocked = !prefs.contains("top") && !prefs.contains("m0");
        }

        void resetLock() {
            removeCallbacks(lock);
            unlocked = false;
        }

        int extension() {
            return extension;
        }

        boolean isUnlocked() {
            return unlocked;
        }

        // ضبط: نافذة واحدة تلتقط اللمس. مقفولة: نافذتان بلا لمس وبينهما العصا
        void applyMode() {

            if (unlocked) {

                removeParts();

                rulerParams.flags &=
                        ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;

                if (getParent() == null) {
                    wm.addView(this, rulerParams);
                } else {
                    wm.updateViewLayout(this, rulerParams);
                }

            } else {

                remove(this);
                addParts();
            }
        }

        void unlockNow() {

            unlocked = true;
            applyMode();
            relockLater();
            invalidate();
        }

        private void save() {

            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(m);

            SharedPreferences.Editor edit = getSharedPreferences(
                    "ruler", Context.MODE_PRIVATE).edit();

            for (int i = 0; i < 6; i++) {
                edit.putFloat("m" + i, marks[i]);
            }

            edit.putFloat("top", marks[0])
                    .putFloat("bottom", marks[5])
                    .putFloat("ext", extension / unit)
                    .putFloat("gs", gapStart / m.widthPixels)
                    .putFloat("ge", gapEnd / m.widthPixels)
                    .putFloat("x", (float) rulerParams.x / m.widthPixels)
                    .apply();
        }

        // بعد 10 ثوان بلا لمس تنقفل وتتجمع الخطوط الرفيعة
        private void relockLater() {
            removeCallbacks(lock);
            postDelayed(lock, 10000);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {

            if (!unlocked) {
                return false;
            }

            int action = e.getAction();

            if (action == MotionEvent.ACTION_DOWN) {

                downX = e.getRawX();
                downY = e.getRawY();
                startX = rulerParams.x;
                startWidth = rulerParams.width;
                startGapStart = gapStart;
                startGapEnd = gapEnd;
                System.arraycopy(marks, 0, startMarks, 0, 6);
                dragged = false;
                removeCallbacks(lock);

                float x = e.getX();
                float y = e.getY();

                // مقبض الطول عند نهاية الخط الأول
                float gripX = getWidth() - labelWidth() - 14 * unit;
                float gripY = marks[5] * getHeight() + 18 * unit;

                // مقبض الطرف الأيسر تحت الخط الأخير
                float leftX = 14 * unit;
                float leftY = marks[0] * getHeight();

                // مقبضا حافتي العصا فوق الخط الأول
                float capY = marks[0] * getHeight() - 24 * unit;
                float capL = gapStart - rulerParams.x;
                float capR = gapEnd - rulerParams.x;

                if (Math.abs(y - capY) < 28 * unit &&
                        Math.abs(x - capL) < 28 * unit &&
                        Math.abs(x - capL) <= Math.abs(x - capR)) {

                    part = -3;

                } else if (Math.abs(y - capY) < 28 * unit &&
                        Math.abs(x - capR) < 28 * unit) {

                    part = -4;

                } else if (Math.abs(x - gripX) < 28 * unit &&
                        Math.abs(y - gripY) < 28 * unit) {

                    part = -1;

                } else if (Math.abs(x - leftX) < 28 * unit &&
                        Math.abs(y - leftY) < 28 * unit) {

                    part = -2;

                } else {

                    // أقرب علامة رئيسية (1 إلى 6)، أو 0 لتحريك المسطرة كلها
                    int nearest = 0;
                    float best = Float.MAX_VALUE;

                    for (int i = 0; i < 6; i++) {
                        float d = Math.abs(y - marks[i] * getHeight());
                        if (d < best) {
                            best = d;
                            nearest = i + 1;
                        }
                    }

                    part = best > 22 * unit ? 0 : nearest;
                }

            } else if (action == MotionEvent.ACTION_MOVE) {

                float dx = e.getRawX() - downX;
                float dy = e.getRawY() - downY;

                if (Math.hypot(dx, dy) > 8 * unit) {
                    dragged = true;
                }

                if (dragged && getHeight() > 0) {

                    if (part == -1) {

                        // تمديد الخطوط أو تقصيرها
                        android.util.DisplayMetrics m =
                                new android.util.DisplayMetrics();
                        wm.getDefaultDisplay().getRealMetrics(m);

                        int minWidth = rulerBase() + dp(30);
                        int maxWidth = Math.max(minWidth,
                                m.widthPixels - rulerParams.x);
                        int width = Math.max(minWidth, Math.min(maxWidth,
                                startWidth + (int) dx));

                        rulerParams.width = width;
                        extension = width - rulerBase();
                        wm.updateViewLayout(this, rulerParams);

                    } else if (part == -3) {

                        // حافة العصا اليسرى
                        gapStart = Math.max(0, Math.min(gapEnd - dp(20),
                                startGapStart + dx));

                    } else if (part == -4) {

                        // حافة العصا اليمنى
                        gapEnd = Math.max(gapStart + dp(20),
                                startGapEnd + dx);

                    } else if (part == -2) {

                        // تمديد الخطوط نحو اليسار: الطرف الأيمن ثابت
                        int minWidth = rulerBase() + dp(30);
                        int right = startX + startWidth;
                        int newX = Math.max(0, Math.min(right - minWidth,
                                startX + (int) dx));

                        rulerParams.width = right - newX;
                        extension = rulerParams.width - rulerBase();
                        moveRuler(newX);

                    } else if (part >= 1) {

                        float move = dy / getHeight();
                        float gap = 0.01f;
                        int k = part - 1;
                        float low = k == 0 ? 0 : marks[k - 1] + gap;
                        float high = k == 5 ? 1 : marks[k + 1] - gap;
                        marks[k] = Math.max(low,
                                Math.min(high, startMarks[k] + move));

                    } else {

                        float move = dy / getHeight();

                        move = Math.max(-startMarks[0],
                                Math.min(1 - startMarks[5], move));

                        for (int i = 0; i < 6; i++) {
                            marks[i] = startMarks[i] + move;
                        }

                        moveRuler(startX + (int) dx);
                    }

                    invalidate();
                }

            } else if (action == MotionEvent.ACTION_UP ||
                    action == MotionEvent.ACTION_CANCEL) {

                if (dragged) {
                    save();
                }

                relockLater();
            }

            return true;
        }

        // صندوق رقم في عمود الأرقام خارج الخطوط: مركزه cy وارتفاعه box
        private void label(Canvas c, String text, float left, float cy,
                           float box, int background, int color,
                           boolean bold) {

            paint.setFakeBoldText(bold);
            paint.setTextAlign(Paint.Align.CENTER);

            float width = Math.max(box, paint.measureText(text) + 8 * unit);
            float half = box / 2f;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(background);
            c.drawRoundRect(left, cy - half, left + width, cy + half,
                    4 * unit, 4 * unit, paint);

            paint.setColor(color);
            c.drawText(text, left + width / 2f,
                    cy + paint.getTextSize() * 0.35f, paint);

            paint.setFakeBoldText(false);
        }

        @Override
        protected void onDraw(Canvas c) {

            drawAll(c, getWidth(), getHeight());
        }

        // يرسم المسطرة كاملة بعرض w (تستعمله النافذتان المقفولتان أيضا)
        void drawAll(Canvas c, float w, float h) {

            float y0 = marks[0] * h;
            float y5 = marks[5] * h;

            // الخطوط تنتهي عند lineEnd، وبعدها عمود الأرقام خارج المستطيلات
            float lineEnd = w - labelWidth();

            paint.setStyle(Paint.Style.FILL);

            if (unlocked) {
                paint.setColor(Color.argb(90, 0, 0, 0));
                c.drawRect(0, y0 - 14 * unit, w, y5 + 14 * unit, paint);
            }

            int lineColor = unlocked ? Color.YELLOW : Color.BLACK;

            paint.setColor(lineColor);
            paint.setStrokeWidth(unit);
            c.drawLine(lineEnd, y0, lineEnd, y5, paint);

            // ارتفاع أصغر مستطيل بين فاصلين: يحدد حجم كل الأرقام
            float rect = Float.MAX_VALUE;

            for (int i = 0; i < 5; i++) {
                rect = Math.min(rect, (marks[i + 1] - marks[i]) * h / 4f);
            }

            float box = Math.max(10 * unit, Math.min(24 * unit, rect - 2 * unit));
            paint.setTextSize(box * 0.75f);

            float left = lineEnd + 4 * unit;

            for (int i = 0; i < 6; i++) {

                float y = marks[i] * h;

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(lineColor);
                paint.setStrokeWidth(1.5f * unit);
                c.drawLine(0, y, lineEnd, y, paint);

                // المستطيل الذي فوق الخط (الأول يستعير مستطيل أول فترة)
                float q = (i == 0 ? marks[1] - marks[0]
                        : marks[i] - marks[i - 1]) * h / 4f;

                // الوحدات: صندوق أسود برقم أبيض غليظ (بدون الرقم 5)
                if (i < 5) {
                    label(c, String.valueOf(i), left, y - q / 2f, box,
                            Color.BLACK, Color.WHITE, true);
                }

                // الخطوط الرفيعة بين كل علامتين، بعد القفل فقط
                if (!unlocked && i < 5) {

                    float next = marks[i + 1] * h;
                    float step = (next - y) / 4f;

                    for (int j = 1; j < 4; j++) {

                        float yy = y + step * j;
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(Color.YELLOW);
                        paint.setStrokeWidth(0.8f * unit);
                        c.drawLine(0, yy, lineEnd, yy, paint);

                        // قيمة الفاصل بعد حسابها من موضع العلامتين
                        String value = i + (j == 1 ? ".25"
                                : j == 2 ? ".5" : ".75");

                        label(c, value, left, yy - step / 2f, box,
                                Color.YELLOW, Color.BLACK, false);
                    }
                }
            }

            // أثناء الضبط: حافتا العصا وبينهما الفجوة التي لا تُرسم فيها خطوط
            if (unlocked) {

                float gl = gapStart - rulerParams.x;
                float gr = gapEnd - rulerParams.x;
                float cy = y0 - 24 * unit;

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.argb(70, 255, 255, 255));
                c.drawRect(gl, y0 - 14 * unit, gr, y5 + 14 * unit, paint);

                paint.setColor(Color.YELLOW);
                paint.setStrokeWidth(2 * unit);
                c.drawLine(gl, cy, gl, y5 + 14 * unit, paint);
                c.drawLine(gr, cy, gr, y5 + 14 * unit, paint);
                c.drawCircle(gl, cy, 8 * unit, paint);
                c.drawCircle(gr, cy, 8 * unit, paint);

                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(Color.BLACK);
                c.drawCircle(gl, cy, 8 * unit, paint);
                c.drawCircle(gr, cy, 8 * unit, paint);
            }

            // مقبض الطول أثناء الضبط
            if (unlocked) {

                float gx = w - labelWidth() - 14 * unit;
                float gy = y5 + 18 * unit;

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.YELLOW);
                c.drawCircle(gx, gy, 9 * unit, paint);

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2 * unit);
                paint.setColor(Color.BLACK);
                c.drawCircle(gx, gy, 9 * unit, paint);

                float lx = 14 * unit;
                float ly = y0;

                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.YELLOW);
                c.drawCircle(lx, ly, 9 * unit, paint);

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2 * unit);
                paint.setColor(Color.BLACK);
                c.drawCircle(lx, ly, 9 * unit, paint);

                paint.setStyle(Paint.Style.FILL);
            }
        }
    }

    private void showBubble() {

        stopTracking();

        remove(bar);

        if (bubble.getParent() == null) {

            wm.addView(
                    bubble,
                    bubbleParams
            );
        }
    }

    private void remove(View v) {

        if (v != null && v.getParent() != null) {

            wm.removeView(v);
        }
    }

    // نصف الفقاعة داخل الشاشة ونصفها خارجها
    private void snapBubble() {

        if (bubble == null) {
            return;
        }

        android.util.DisplayMetrics m = new android.util.DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(m);

        int half = dp(23);
        boolean onLeft = bubbleOnLeft;

        bubbleParams.x = onLeft ? -half : m.widthPixels - half;

        // تحريك الرقم إلى النصف الظاهر
        bubble.setPadding(onLeft ? half : 0, 0, onLeft ? 0 : half, 0);

        if (bubble.getParent() != null) {
            wm.updateViewLayout(bubble, bubbleParams);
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

        GradientDrawable circle =
                new GradientDrawable();

        circle.setShape(
                GradientDrawable.OVAL
        );

        circle.setColor(
                Color.argb(220, 20, 20, 20)
        );

        circle.setStroke(
                dp(2),
                Color.WHITE
        );

        view.setBackground(circle);
        view.setPadding(dp(23), 0, 0, 0);

        final int slop =
                ViewConfiguration
                        .get(this)
                        .getScaledTouchSlop();

        view.setOnTouchListener(
                new View.OnTouchListener() {

                    private int startX;
                    private int startY;

                    private float downX;
                    private float downY;

                    private boolean moved;
                    private boolean longPressed;

                    private final Runnable longPress = () -> {
                        longPressed = true;
                        showPanel();
                    };

                    @Override
                    public boolean onTouch(
                            View v,
                            MotionEvent e) {

                        switch (e.getAction()) {

                            case MotionEvent.ACTION_DOWN:

                                startX = bubbleParams.x;
                                startY = bubbleParams.y;

                                downX = e.getRawX();
                                downY = e.getRawY();

                                moved = false;
                                longPressed = false;
                                mainHandler.postDelayed(longPress, 500);

                                return true;

                            case MotionEvent.ACTION_MOVE:

                                float dx =
                                        e.getRawX() - downX;

                                float dy =
                                        e.getRawY() - downY;

                                if (Math.hypot(dx, dy) > slop) {
                                    moved = true;
                                    mainHandler.removeCallbacks(longPress);
                                }

                                if (moved && !longPressed) {

                                    bubbleParams.x =
                                            startX + (int) dx;

                                    bubbleParams.y =
                                            startY + (int) dy;

                                    wm.updateViewLayout(
                                            v,
                                            bubbleParams
                                    );
                                }

                                return true;

                            case MotionEvent.ACTION_CANCEL:

                                mainHandler.removeCallbacks(longPress);
                                return true;

                            case MotionEvent.ACTION_UP:

                                mainHandler.removeCallbacks(longPress);

                                if (longPressed) {
                                    return true;
                                }

                                if (!moved) {
                                    if (tracking) {
                                        stopTracking();
                                    } else {
                                        editing = !editing;
                                        applyMode();
                                    }
                                } else {
                                    bubbleOnLeft =
                                            bubbleParams.x + v.getWidth() / 2 <
                                                    getResources()
                                                            .getDisplayMetrics()
                                                            .widthPixels / 2;
                                    snapBubble();
                                }

                                return true;
                        }

                        return false;
                    }
                }
        );

        return view;
    }

    @Override
    public void onDestroy() {

        android.util.Log.d(
                TAG,
                "SERVICE_DESTROYED"
        );

        stopCapture();

        if (projection != null) {

            projection.stop();
            projection = null;
        }

        remove(table);
        remove(bar);
        remove(bubble);
        hideRuler();

        super.onDestroy();
    }

    // =====================================================
    // TABLE VIEW
    // =====================================================

    static class TableView extends View {

        private static final String TAG = "POOL_DEBUG";

        // الحواف المختارة بالترتيب: 0 أعلى، 1 أسفل، 2 يسار، 3 يمين
        private final List<Integer> cushions = new ArrayList<>();

        boolean direct = false;

        // أثناء القياس لا نرسم شيئا
        boolean tracking = false;

        private final List<PointF> trail = new ArrayList<>();

        private final List<String> report = new ArrayList<>();

        void setReport(List<String> lines) {

            report.clear();
            report.addAll(lines);
            invalidate();
        }

        PointF firstBallOnScreen() {

            if (points.isEmpty()) {
                return null;
            }

            int[] loc = new int[2];
            getLocationOnScreen(loc);

            return new PointF(loc[0] + points.get(0).x, loc[1] + points.get(0).y);
        }

        void setTrail(List<PointF> screenPoints) {

            clear();

            int[] loc = new int[2];
            getLocationOnScreen(loc);

            for (PointF p : screenPoints) {
                trail.add(new PointF(p.x - loc[0], p.y - loc[1]));
            }

            invalidate();
        }

        // الكرات الموجودة على الطاولة (إحداثيات هذه النافذة)
        private final List<PointF> balls = new ArrayList<>();

        private boolean scanned = false;

        boolean editing = false;

        private final PointF topLeft =
                new PointF();

        private final PointF bottomRight =
                new PointF();

        private final List<PointF> points =
                new ArrayList<>();

        private PointF dragged;

        // المستطيل يظهر ويسحب فقط عند تفعيل زر "الطاولة"
        boolean showTable;

        private PointF pocketFromTap;

        // ضغطتان على الكرة أو الخط تمحوان المسار
        private static final long DOUBLE_TAP_MS = 450;
        private final List<PointF> drawn = new ArrayList<>();
        private long hitAt;
        private float hitX;
        private float hitY;

        private float offsetX;
        private float offsetY;

        private float downX;
        private float downY;

        private boolean moved;

        private final Paint paint =
                new Paint(Paint.ANTI_ALIAS_FLAG);

        private final float unit;

        TableView(Context context) {

            super(context);

            unit = context.getResources()
                    .getDisplayMetrics()
                    .density;

            // أول تشغيل: لا يوجد مستطيل محفوظ فنظهره
            SharedPreferences prefs = context
                    .getSharedPreferences("table", Context.MODE_PRIVATE);
            showTable = !prefs.contains("land_l");
        }

        RectF screenRect() {

            int[] loc = new int[2];
            getLocationOnScreen(loc);

            return new RectF(
                    loc[0] + Math.min(topLeft.x, bottomRight.x),
                    loc[1] + Math.min(topLeft.y, bottomRight.y),
                    loc[0] + Math.max(topLeft.x, bottomRight.x),
                    loc[1] + Math.max(topLeft.y, bottomRight.y));
        }

        private PointF cue;

        void setBalls(List<PointF> found, PointF foundCue) {
            cue = null;
            if (foundCue != null) {
                int[] at = new int[2];
                getLocationOnScreen(at);
                cue = new PointF(foundCue.x - at[0], foundCue.y - at[1]);
            }

            balls.clear();
            scanned = found != null;

            if (found != null) {

                int[] loc = new int[2];
                getLocationOnScreen(loc);

                for (PointF p : found) {
                    balls.add(new PointF(p.x - loc[0], p.y - loc[1]));
                }
            }

            invalidate();
        }

        private void resetBank() {

            direct = false;
            cushions.clear();
            balls.clear();
            scanned = false;
            cue = null;
        }

        void clear() {

            points.clear();
            trail.clear();
            report.clear();
            drawn.clear();
            resetBank();

            dragged = null;

            invalidate();

            android.util.Log.d(
                    TAG,
                    "POINTS_CLEARED"
            );
        }

        @Override
        protected void onSizeChanged(
                int w,
                int h,
                int oldW,
                int oldH) {

            SharedPreferences prefs = getContext()
                    .getSharedPreferences("table", Context.MODE_PRIVATE);
            String key = w > h ? "land_" : "port_";

            topLeft.set(
                    w * prefs.getFloat(key + "l", 0.2f),
                    h * prefs.getFloat(key + "t", 0.2f)
            );

            bottomRight.set(
                    w * prefs.getFloat(key + "r", 0.85f),
                    h * prefs.getFloat(key + "b", 0.8f)
            );

            points.clear();
            resetBank();
        }

        private void saveTable() {

            float w = getWidth();
            float h = getHeight();

            if (w <= 0 || h <= 0) {
                return;
            }

            String key = w > h ? "land_" : "port_";

            getContext()
                    .getSharedPreferences("table", Context.MODE_PRIVATE)
                    .edit()
                    .putFloat(key + "l", topLeft.x / w)
                    .putFloat(key + "t", topLeft.y / h)
                    .putFloat(key + "r", bottomRight.x / w)
                    .putFloat(key + "b", bottomRight.y / h)
                    .apply();
        }

        private boolean near(
                PointF p,
                float x,
                float y) {

            return Math.hypot(
                    p.x - x,
                    p.y - y
            ) < 30 * unit;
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
                    dragged = null;

                    PointF corner = !showTable ? null
                            : near(topLeft, x, y) ? topLeft
                            : near(bottomRight, x, y) ? bottomRight : null;

                    pocketFromTap = null;

                    if (corner != null) {
                        dragged = corner;
                        offsetX = corner.x - x;
                        offsetY = corner.y - y;
                        invalidate();
                        return true;
                    }

                    // ضغطتان على الكرة أو خط المسار: حذف
                    boolean onPath = onBallOrLine(x, y);

                    if (onPath) {

                        if (e.getEventTime() - hitAt < DOUBLE_TAP_MS &&
                                Math.hypot(x - hitX, y - hitY) < 30 * unit) {
                            hitAt = 0;
                            clear();
                            return true;
                        }

                        hitAt = e.getEventTime();
                        hitX = x;
                        hitY = y;

                        // لمسة على الخط لا تختار حافة ولا كرة
                        if (points.isEmpty() || !near(points.get(0), x, y)) {
                            return true;
                        }
                    }

                    // تحريك دائرة موجودة
                    for (PointF p : points) {
                        if (near(p, x, y)) {
                            dragged = p;
                            break;
                        }
                    }

                    // النقطة الثانية: الضغط على حفرة يثبتها في مركزها
                    if (dragged == null && points.size() == 1) {

                        PointF pocket = findPocket(x, y);

                        if (pocket != null) {
                            dragged = pocket;
                            points.add(pocket);
                            pocketFromTap = pocket;

                        } else {

                            // لا حفرة قريبة: الدائرة الثانية توضع مكان الإصبع
                            float pad = 24 * getContext().getResources()
                                    .getDisplayMetrics().density;

                            if (x >= Math.min(topLeft.x, bottomRight.x) - pad &&
                                    x <= Math.max(topLeft.x, bottomRight.x) + pad &&
                                    y >= Math.min(topLeft.y, bottomRight.y) - pad &&
                                    y <= Math.max(topLeft.y, bottomRight.y) + pad) {

                                PointF free = new PointF(x, y);
                                dragged = free;
                                points.add(free);
                                pocketFromTap = free;
                            }
                        }
                    }

                    // حفرة أخرى: يمحى المسار السابق
                    if (dragged == null && points.size() == 2) {

                        PointF pocket = findPocket(x, y);
                        float reach = Math.abs(
                                bottomRight.x - topLeft.x) * 0.05f;

                        if (pocket != null && Math.hypot(
                                pocket.x - x, pocket.y - y) < reach) {
                            points.set(1, pocket);
                            dragged = pocket;
                            pocketFromTap = pocket;
                            trail.clear();
                            report.clear();
                            direct = false;
                            cushions.clear();
                            scanned = false;
                        }
                    }

                    // لمسة على الحافة أو قربها تختارها وتفحص الطريق
                    if (dragged == null && corner == null &&
                            points.size() == 2) {

                        int side = edgeAt(x, y);

                        if (side >= 0 &&
                                getContext() instanceof OverlayService) {

                            direct = false;
                            toggleCushion(side);
                            scanned = false;

                            if (!cushions.isEmpty()) {
                                ((OverlayService) getContext()).scanBalls();
                            }
                        }
                    }

                    // إنشاء دائرة جديدة مباشرة داخل الطاولة
                    if (dragged == null && corner == null &&
                            (points.size() < 2 || edgeAt(x, y) < 0) &&
                            x >= Math.min(topLeft.x, bottomRight.x) &&
                            x <= Math.max(topLeft.x, bottomRight.x) &&
                            y >= Math.min(topLeft.y, bottomRight.y) &&
                            y <= Math.max(topLeft.y, bottomRight.y)) {

                        requestBall(x, y);
                    }

                    if (dragged != null) {
                        offsetX = dragged.x - x;
                        offsetY = dragged.y - y;
                    }

                    invalidate();
                    return true;

                case MotionEvent.ACTION_MOVE:

                    if (Math.hypot(x - downX, y - downY) > 3 * unit) {
                        moved = true;
                    }

                    if (dragged != null && moved) {
                        dragged.set(x + offsetX, y + offsetY);
                        invalidate();
                    }

                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:

                    // ضغطة ثانية على نفس الحفرة: مباشر
                    if (e.getAction() == MotionEvent.ACTION_UP && !moved &&
                            points.size() == 2 && dragged == points.get(1) &&
                            dragged != pocketFromTap) {
                        direct = true;
                        cushions.clear();
                        scanned = false;

                        if (getContext() instanceof OverlayService) {
                            ((OverlayService) getContext()).scanBalls();
                        }
                    }

                    if (dragged == topLeft || dragged == bottomRight) {
                        saveTable();
                    }

                    dragged = null;
                    invalidate();
                    return true;
            }

            return true;
        }

        // رقم الحافة القريبة من اللمسة، أو -1
        private int edgeAt(float x, float y) {

            float left = Math.min(topLeft.x, bottomRight.x);
            float right = Math.max(topLeft.x, bottomRight.x);
            float top = Math.min(topLeft.y, bottomRight.y);
            float bottom = Math.max(topLeft.y, bottomRight.y);

            float reach = 24 * unit;

            if (x < left - reach || x > right + reach ||
                    y < top - reach || y > bottom + reach) {
                return -1;
            }

            float[] distance = {
                    Math.abs(y - top),
                    Math.abs(y - bottom),
                    Math.abs(x - left),
                    Math.abs(x - right)
            };

            int best = 0;

            for (int i = 1; i < 4; i++) {
                if (distance[i] < distance[best]) {
                    best = i;
                }
            }

            return distance[best] <= reach ? best : -1;
        }

        // الضغط على حافة مختارة يلغيها، وأقصى عدد حافتان
        private void toggleCushion(int side) {

            if (cushions.contains(side)) {
                cushions.remove(Integer.valueOf(side));
                return;
            }

            if (cushions.size() == 2) {
                cushions.remove(1);
            }

            cushions.add(side);
        }

        // وسط فتحة الحفرة: نقطة التصويب في الضربة المباشرة
        private PointF mouthOf(PointF pocket) {

            float left = Math.min(topLeft.x, bottomRight.x);
            float right = Math.max(topLeft.x, bottomRight.x);
            float top = Math.min(topLeft.y, bottomRight.y);
            float bottom = Math.max(topLeft.y, bottomRight.y);

            float w = right - left;
            float inward = w * 0.01f;
            float[][] pockets = pockets();

            for (int i = 0; i < pockets.length; i++) {

                if (Math.hypot(pockets[i][0] - pocket.x,
                        pockets[i][1] - pocket.y) > w * 0.02f) {
                    continue;
                }

                float y = i < 3 ? top : bottom;

                // الحفرتان الوسطيتان
                if (i == 1 || i == 4) {
                    return new PointF((left + right) / 2, y);
                }

                float x = (i == 0 || i == 3)
                        ? left + inward : right - inward;

                return new PointF(x, i < 3 ? y + inward : y - inward);
            }

            // حفرة حركها المستخدم بيده: تبقى كما هي
            return pocket;
        }

        // مواضع الحفر الست
        private float[][] pockets() {

            float left = Math.min(topLeft.x, bottomRight.x);
            float right = Math.max(topLeft.x, bottomRight.x);
            float top = Math.min(topLeft.y, bottomRight.y);
            float bottom = Math.max(topLeft.y, bottomRight.y);

            float w = right - left;
            float c = w * 0.0145f;
            float m = w * 0.028f;
            float middle = (left + right) / 2;

            return new float[][]{
                    {left - c, top - c},
                    {middle, top - m},
                    {right + c, top - c},
                    {left - c, bottom + c},
                    {middle, bottom + m},
                    {right + c, bottom + c}
            };
        }

        // المسافة من نقطة إلى قطعة مستقيمة
        private static float distanceToSegment(
                float px, float py, PointF a, PointF b) {

            float dx = b.x - a.x;
            float dy = b.y - a.y;
            float length = dx * dx + dy * dy;

            float t = length == 0 ? 0 :
                    ((px - a.x) * dx + (py - a.y) * dy) / length;

            t = Math.max(0f, Math.min(1f, t));

            return (float) Math.hypot(px - a.x - t * dx, py - a.y - t * dy);
        }

        // هل تسقط الكرة في حفرة غير المقصودة أثناء هذا الخط؟
        private boolean fallsInPocket(PointF a, PointF b, PointF target) {

            float reach = Math.abs(bottomRight.x - topLeft.x) * 0.035f;

            for (float[] p : pockets()) {

                boolean isTarget = target != null &&
                        Math.hypot(p[0] - target.x, p[1] - target.y) < reach;

                if (!isTarget &&
                        distanceToSegment(p[0], p[1], a, b) < reach) {
                    return true;
                }
            }

            return false;
        }

        // أقرب كرة تعترض الخط، غير الكرة المستهدفة
        private PointF blocker(PointF a, PointF b, PointF target) {

            float diameter = ballDiameter();

            PointF best = null;
            double bestDistance = Double.MAX_VALUE;

            for (PointF p : balls) {

                // تجاهل الكرة المستهدفة نفسها
                if (Math.hypot(p.x - target.x, p.y - target.y) < diameter * 0.8f) {
                    continue;
                }

                // ما خلف الكرة المستهدفة لا يعترضها (البيضاء ودائرة تصويب اللعبة)
                if (a == target &&
                        (p.x - a.x) * (b.x - a.x) +
                                (p.y - a.y) * (b.y - a.y) <= 0) {
                    continue;
                }

                if (distanceToSegment(p.x, p.y, a, b) < diameter) {

                    double d = Math.hypot(p.x - a.x, p.y - a.y);

                    if (d < bestDistance) {
                        bestDistance = d;
                        best = p;
                    }
                }
            }

            return best;
        }

        // ---- قاعدة الشدة (ثوابتها مقيسة من تجاربنا؛ الوحدة: أطوال الطاولة) ----
        // المسافة التي تقطعها الكرة حتى تقف = CAPACITY × الشدة²
        private static final float CAPACITY = 0.25f;
        // نسبة السرعة المحفوظة بعد ارتداد عمودي على الحافة (طاقتها مربعها)
        private static final float CUSHION_SPEED = 0.65f;
        // هامش ليصل الكرة إلى الحفرة بقليل من السرعة
        private static final float MARGIN = 1.10f;
        private static final float MAX_PULL = 5f;
        private static final float MIN_PULL = 0.5f;

        // مركز البيضاء لحظة لمس الكرة المستهدفة، أو null
        private static float[] ghost(PointF ball, PointF next, float diameter) {

            float length = (float) Math.hypot(
                    next.x - ball.x, next.y - ball.y);

            if (length < 1f) {
                return null;
            }

            return new float[]{
                    ball.x - diameter * (next.x - ball.x) / length,
                    ball.y - diameter * (next.y - ball.y) / length
            };
        }

        // زاوية القطع بإشارة (درجات): بين خط البيضاء وخط الكرة بعد الاصطدام
        static float signedCut(
                PointF cue, PointF ball, PointF next, float diameter) {

            // الدائرة على البيضاء نفسها: لا ميل
            if (cue == null || Math.hypot(
                    cue.x - ball.x, cue.y - ball.y) < diameter * 0.8f) {
                return 0;
            }

            float[] g = ghost(ball, next, diameter);

            if (g == null) {
                return 0;
            }

            float dx = g[0] - cue.x;
            float dy = g[1] - cue.y;

            if (Math.hypot(dx, dy) < 1f) {
                return 0;
            }

            float length = (float) Math.hypot(
                    next.x - ball.x, next.y - ball.y);
            float ux = (next.x - ball.x) / length;
            float uy = (next.y - ball.y) / length;

            double cross = dx * uy - dy * ux;
            double dot = dx * ux + dy * uy;

            return (float) Math.toDegrees(Math.atan2(cross, dot));
        }

        // زاوية ميل البيضاء على الكرة المستهدفة بالدرجات
        static float cutAngle(
                PointF cue, List<PointF> path, float diameter) {

            return Math.abs(signedCut(
                    cue, path.get(0), path.get(1), diameter));
        }

        // كم تبقى من طاقة الكرة بعد الارتداد عند هذه النقطة
        // (السرعة العمودية على الحافة تنقص، والمماسية تبقى)
        private float cushionKeep(PointF from, PointF at) {

            float dx = at.x - from.x;
            float dy = at.y - from.y;
            float length = (float) Math.hypot(dx, dy);
            float e2 = CUSHION_SPEED * CUSHION_SPEED;

            if (length < 1f) {
                return e2;
            }

            float left = Math.min(topLeft.x, bottomRight.x);
            float right = Math.max(topLeft.x, bottomRight.x);
            float top = Math.min(topLeft.y, bottomRight.y);
            float bottom = Math.max(topLeft.y, bottomRight.y);

            boolean sideWall = Math.min(at.x - left, right - at.x) <
                    Math.min(at.y - top, bottom - at.y);

            float n = sideWall ? dx / length : dy / length;
            float n2 = n * n;

            return e2 * n2 + (1 - n2);
        }

        private static float legLength(List<PointF> path, int i) {

            return (float) Math.hypot(
                    path.get(i + 1).x - path.get(i).x,
                    path.get(i + 1).y - path.get(i).y);
        }

        // الشدة اللازمة، أو -1 إذا كانت فوق الحد الأقصى
        //   الشدة = جذر( (مسافة البيضاء + مطلوب الملونة ÷ cos²θ) ÷ CAPACITY )
        private float pullFor(
                List<PointF> path, float cut, float diameter) {

            float width = tableWidth();

            if (cut > 75) {
                return -1;
            }

            // المسافة التي تقطعها البيضاء قبل الاصطدام
            float before = 0;

            if (cue != null) {

                PointF ball = path.get(0);

                if (Math.hypot(cue.x - ball.x, cue.y - ball.y)
                        >= diameter * 0.8f) {

                    float[] g = ghost(ball, path.get(1), diameter);

                    if (g != null) {
                        before = (float) Math.hypot(
                                g[0] - cue.x, g[1] - cue.y) / width;
                    }
                }
            }

            // نحسب من الحفرة إلى الخلف: القدرة المطلوبة عند بداية كل مقطع
            int legs = path.size() - 1;
            float need = legLength(path, legs - 1) / width * MARGIN;

            for (int i = legs - 2; i >= 0; i--) {
                need = need / cushionKeep(path.get(i), path.get(i + 1))
                        + legLength(path, i) / width;
            }

            // الملونة تأخذ cos²θ من قدرة البيضاء
            double cos = Math.cos(Math.toRadians(cut));
            double hit = need / Math.max(0.05, cos * cos);
            float pull = (float) Math.sqrt((before + hit) / CAPACITY);

            if (pull > MAX_PULL) {
                return -1;
            }

            return Math.max(MIN_PULL, pull);
        }

        // هامش الزاوية (±درجات) لو مرت الكرة من أي مكان في فم الحفرة
        private float cutMargin(List<PointF> path, float diameter) {

            if (cue == null || path.size() != 2) {
                return -1;
            }

            PointF ball = path.get(0);
            PointF pocket = path.get(1);
            float length = (float) Math.hypot(
                    pocket.x - ball.x, pocket.y - ball.y);

            if (length < 1f) {
                return -1;
            }

            float px = -(pocket.y - ball.y) / length;
            float py = (pocket.x - ball.x) / length;
            float half = diameter * 0.7f;

            float s1 = signedCut(cue, ball, new PointF(
                    pocket.x + px * half, pocket.y + py * half), diameter);
            float s2 = signedCut(cue, ball, new PointF(
                    pocket.x - px * half, pocket.y - py * half), diameter);

            return Math.abs(s1 - s2) / 2;
        }

        // اتجاه خط البيضاء إلى الكرة المحددة، بالنسبة للحافة الطويلة
        private void direction(Canvas c, PointF ball) {

            float diameter = ballDiameter();

            if (!scanned || cue == null || Math.hypot(
                    cue.x - ball.x, cue.y - ball.y) < diameter * 0.8f) {
                return;
            }

            double angle = Math.toDegrees(Math.atan2(
                    Math.abs(ball.y - cue.y), Math.abs(ball.x - cue.x)));

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.YELLOW);
            paint.setTextSize(14 * unit);
            paint.setTextAlign(Paint.Align.CENTER);
            c.drawText(
                    "اتجاه " + String.format(
                            java.util.Locale.US, "%.1f", angle) + "°",
                    (topLeft.x + bottomRight.x) / 2,
                    Math.min(topLeft.y, bottomRight.y) + 22 * unit,
                    paint
            );
        }

        private void advice(Canvas c, List<PointF> path) {

            float diameter = ballDiameter();
            float cut = cutAngle(cue, path, diameter);
            float pull = pullFor(path, cut, diameter);

            // خارج القاعدة: نعرض أقصى شدة بدل "لا توجد"
            if (pull < 0) {
                pull = MAX_PULL;
            }

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.YELLOW);
            paint.setTextSize(16 * unit);
            paint.setTextAlign(Paint.Align.CENTER);

            c.drawText(
                    "اسحب إلى " + String.format(
                            java.util.Locale.US, "%.1f", pull),
                    (topLeft.x + bottomRight.x) / 2,
                    Math.min(topLeft.y, bottomRight.y) + 22 * unit,
                    paint
            );

            {
                String text;

                if (cue == null) {
                    text = "لم أجد البيضاء: الزاوية غير محسوبة";
                } else {
                    text = "قطع " + String.format(
                            java.util.Locale.US, "%.1f", cut) + "°";

                    if (cut < 1f) {
                        text += " (مستقيم)";
                    }

                    float margin = cutMargin(path, diameter);

                    if (margin >= 0) {
                        text += "  ±" + String.format(
                                java.util.Locale.US, "%.1f", margin) + "°";
                    }
                }

                paint.setTextSize(12 * unit);
                c.drawText(
                        text,
                        (topLeft.x + bottomRight.x) / 2,
                        Math.min(topLeft.y, bottomRight.y) + 40 * unit,
                        paint
                );
            }
        }

        private void drawReport(Canvas c) {

            float x = Math.min(topLeft.x, bottomRight.x) + 20 * unit;
            float y = (topLeft.y + bottomRight.y) / 2 -
                    report.size() * 9 * unit;

            paint.setStyle(Paint.Style.FILL);
            paint.setTextAlign(Paint.Align.LEFT);
            paint.setTextSize(14 * unit);

            paint.setColor(Color.argb(210, 0, 0, 0));
            c.drawRect(x - 8 * unit, y - 18 * unit,
                    x + 330 * unit, y + report.size() * 18 * unit, paint);

            paint.setColor(Color.WHITE);

            for (String text : report) {
                c.drawText(text, x, y, paint);
                y += 18 * unit;
            }
        }

        private void message(Canvas c, String text, PointF at) {

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.RED);
            paint.setTextSize(16 * unit);
            paint.setTextAlign(Paint.Align.CENTER);

            c.drawText(
                    text,
                    (topLeft.x + bottomRight.x) / 2,
                    (topLeft.y + bottomRight.y) / 2,
                    paint
            );
        }

        // أقرب حفرة من الحفر الست، محسوبة من المستطيل
        private PointF findPocket(float x, float y) {

            float w = Math.abs(bottomRight.x - topLeft.x);
            float[][] pockets = pockets();

            PointF best = null;
            double bestDistance = w * 0.11f;

            for (float[] p : pockets) {
                double d = Math.hypot(p[0] - x, p[1] - y);
                if (d < bestDistance) {
                    bestDistance = d;
                    best = new PointF(p[0], p[1]);
                }
            }

            return best;
        }

        // التقاط صورة لحظة الضغط ثم وضع الدائرة على أقرب كرة
        private void requestBall(float x, float y) {

            if (!(getContext() instanceof OverlayService)) {
                return;
            }

            OverlayService service = (OverlayService) getContext();

            service.captureFrame(() -> {

                int[] loc = new int[2];
                getLocationOnScreen(loc);

                PointF found = service.detectCenter(
                        loc[0] + x,
                        loc[1] + y,
                        Math.abs(bottomRight.x - topLeft.x)
                );

                if (found == null) {

                    if (!points.isEmpty()) {
                        return;
                    }

                    Toast.makeText(
                            service,
                            "لا توجد كرة هنا",
                            Toast.LENGTH_SHORT
                    ).show();

                } else {

                    // المكان على كرة أخرى: مسار جديد
                    points.clear();
                    trail.clear();
                    report.clear();
                    resetBank();

                    points.add(new PointF(
                            found.x - loc[0],
                            found.y - loc[1]
                    ));

                    invalidate();
                }
            });
        }

        private void line(
                Canvas c,
                PointF a,
                PointF b,
                int color) {

            paint.setStyle(
                    Paint.Style.STROKE
            );

            paint.setStrokeWidth(2 * unit);
            paint.setColor(color);

            c.drawLine(
                    a.x,
                    a.y,
                    b.x,
                    b.y,
                    paint
            );
        }

        private void circle(
                Canvas c,
                PointF p,
                float radius,
                int color) {

            paint.setStyle(
                    Paint.Style.STROKE
            );

            paint.setStrokeWidth(unit);
            paint.setColor(color);

            c.drawCircle(
                    p.x,
                    p.y,
                    radius * unit,
                    paint
            );

            paint.setStyle(Paint.Style.FILL);
            c.drawCircle(p.x, p.y, unit, paint);
        }

        // مركز الكرة يرتد قبل خط الحافة بمقدار نصف قطرها
        private float wallAt(int side) {

            float inset = Math.abs(bottomRight.x - topLeft.x) * 0.0172f;

            return side == 0 ? Math.min(topLeft.y, bottomRight.y) + inset :
                    side == 1 ? Math.max(topLeft.y, bottomRight.y) - inset :
                    side == 2 ? Math.min(topLeft.x, bottomRight.x) + inset :
                    Math.max(topLeft.x, bottomRight.x) - inset;
        }

        // انعكاس نقطة خلف الحافة (طريقة المرآة)
        private PointF mirror(PointF p, int side, float k) {

            float wall = wallAt(side);

            return side < 2
                    ? new PointF(p.x, wall + k * (wall - p.y))
                    : new PointF(wall + k * (wall - p.x), p.y);
        }

        // الكرة ثم نقاط الارتداد ثم الحفرة، أو null إذا لم يمكن
        private List<PointF> bankPath(
                PointF ball, PointF pocket, List<Integer> cushions,
                float firstFactor) {

            int n = cushions.size();
            PointF[] images = new PointF[n];
            PointF image = pocket;

            for (int i = n - 1; i >= 0; i--) {
                image = mirror(image, cushions.get(i),
                        i == 0 ? firstFactor : 1f);
                images[i] = image;
            }

            List<PointF> path = new ArrayList<>();
            path.add(ball);

            PointF from = ball;

            for (int i = 0; i < n; i++) {

                int side = cushions.get(i);
                boolean horizontal = side < 2;
                float wall = wallAt(side);
                PointF aim = images[i];

                float a = horizontal ? from.y : from.x;
                float b = horizontal ? aim.y : aim.x;

                if (Math.abs(b - a) < 1f) {
                    return null;
                }

                float t = (wall - a) / (b - a);

                if (t <= 0.001f || t > 1f) {
                    return null;
                }

                PointF hit = new PointF(
                        horizontal ? from.x + t * (aim.x - from.x) : wall,
                        horizontal ? wall : from.y + t * (aim.y - from.y));

                float along = horizontal ? hit.x : hit.y;
                float low = wallAt(horizontal ? 2 : 0);
                float high = wallAt(horizontal ? 3 : 1);

                if (along < low || along > high) {
                    return null;
                }

                path.add(hit);
                from = hit;
            }

            path.add(pocket);
            return path;
        }

        private float tableWidth() {
            return Math.abs(bottomRight.x - topLeft.x);
        }

        // قطر الكرة المقيس من آخر فحص (0 إذا لم يُقس)
        float measuredDiameter = 0;

        private float ballDiameter() {
            return measuredDiameter > 0
                    ? measuredDiameter : tableWidth() * 0.032f;
        }

        private int pocketIndex(PointF pocket) {

            float[][] all = pockets();

            for (int i = 0; i < all.length; i++) {
                if (Math.hypot(all[i][0] - pocket.x,
                        all[i][1] - pocket.y) <= tableWidth() * 0.02f) {
                    return i;
                }
            }

            return -1;
        }

        // طرفا فتحة الحفرة (نهايتا الحافتين)
        private PointF[] jaws(int i) {

            float left = Math.min(topLeft.x, bottomRight.x);
            float right = Math.max(topLeft.x, bottomRight.x);
            float top = Math.min(topLeft.y, bottomRight.y);
            float bottom = Math.max(topLeft.y, bottomRight.y);

            float w = right - left;
            float corner = w * 0.034f;
            float half = w * 0.031f;
            float out = w * 0.007f;
            float y = i < 3 ? top - out : bottom + out;

            if (i == 1 || i == 4) {
                float middle = (left + right) / 2;
                return new PointF[]{
                        new PointF(middle - half, y),
                        new PointF(middle + half, y)};
            }

            boolean onLeft = i == 0 || i == 3;

            return new PointF[]{
                    new PointF(onLeft ? left + corner : right - corner, y),
                    new PointF(onLeft ? left - out : right + out,
                            i < 3 ? top + corner : bottom - corner)};
        }

        private static float side(PointF a, PointF b, PointF p) {
            return (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x);
        }

        // هل تدخل الكرة الفتحة دون لمس طرفيها؟
        private boolean entersCleanly(PointF from, PointF aim, int index) {

            float w = tableWidth();
            float length = (float) Math.hypot(aim.x - from.x, aim.y - from.y);

            if (length < 1f) {
                return false;
            }

            PointF end = new PointF(
                    aim.x + (aim.x - from.x) / length * w * 0.03f,
                    aim.y + (aim.y - from.y) / length * w * 0.03f);
            PointF[] jaw = jaws(index);
            float radius = ballDiameter() / 2;

            return distanceToSegment(jaw[0].x, jaw[0].y, from, end) >= radius &&
                    distanceToSegment(jaw[1].x, jaw[1].y, from, end) >= radius &&
                    side(from, end, jaw[0]) * side(from, end, jaw[1]) < 0 &&
                    side(jaw[0], jaw[1], from) * side(jaw[0], jaw[1], end) < 0;
        }

        // نقطة ارتداد تقع في فتحة حفرة ليست ارتدادا
        private boolean onPocketGap(PointF hit, int cushion) {

            float left = Math.min(topLeft.x, bottomRight.x);
            float right = Math.max(topLeft.x, bottomRight.x);
            float top = Math.min(topLeft.y, bottomRight.y);
            float bottom = Math.max(topLeft.y, bottomRight.y);

            float reach = tableWidth() * 0.034f + ballDiameter() / 2;

            if (cushion < 2) {
                return hit.x < left + reach || hit.x > right - reach ||
                        Math.abs(hit.x - (left + right) / 2) < reach;
            }

            return hit.y < top + reach || hit.y > bottom - reach;
        }

        // هل تستطيع البيضاء ضرب الكرة في هذا الاتجاه؟
        private boolean cueCanPlay(List<PointF> path) {

            PointF ball = path.get(0);
            float d = ballDiameter();

            if (cue == null || Math.hypot(
                    cue.x - ball.x, cue.y - ball.y) < d * 0.8f) {
                return true;
            }

            if (cutAngle(cue, path, d) > 75) {
                return false;
            }

            PointF next = path.get(1);
            float length = (float) Math.hypot(
                    next.x - ball.x, next.y - ball.y);
            PointF ghost = new PointF(
                    ball.x - (next.x - ball.x) / length * d,
                    ball.y - (next.y - ball.y) / length * d);

            for (PointF p : balls) {

                if (Math.hypot(p.x - cue.x, p.y - cue.y) < d * 0.8f ||
                        Math.hypot(p.x - ball.x, p.y - ball.y) < d * 1.2f ||
                        Math.hypot(p.x - ghost.x, p.y - ghost.y) < d * 1.2f) {
                    continue;
                }

                if (distanceToSegment(p.x, p.y, cue, ghost) < d) {
                    return false;
                }
            }

            return true;
        }

        private boolean isClear(
                List<PointF> path, List<Integer> sides,
                PointF pocket, int index) {

            for (int i = 0; i + 1 < path.size(); i++) {

                PointF from = path.get(i);
                PointF to = path.get(i + 1);
                boolean last = i + 2 == path.size();

                if (blocker(from, to, path.get(0)) != null ||
                        fallsInPocket(from, to, last ? pocket : null)) {
                    return false;
                }

                if (last) {
                    if (index >= 0 && !entersCleanly(from, to, index)) {
                        return false;
                    }
                } else if (onPocketGap(to, sides.get(i))) {
                    return false;
                }
            }

            return cueCanPlay(path);
        }

        // يبدأ من وسط الفتحة ثم يزيح الهدف قليلا إلى الجانبين
        private List<PointF> solve(
                PointF ball, PointF pocket, List<Integer> sides) {

            PointF mouth = mouthOf(pocket);
            int index = pocketIndex(pocket);
            float ux = 0;
            float uy = 0;

            if (index >= 0) {
                PointF[] jaw = jaws(index);
                float length = (float) Math.hypot(
                        jaw[1].x - jaw[0].x, jaw[1].y - jaw[0].y);
                ux = (jaw[1].x - jaw[0].x) / length;
                uy = (jaw[1].y - jaw[0].y) / length;
            }

            float step = tableWidth() * 0.002f;

            for (int k = 0; k <= (index >= 0 ? 24 : 0); k++) {

                // 0، +1، -1، +2، -2 ...
                float shift = (k % 2 == 1 ? (k + 1) / 2 : -k / 2) * step;
                PointF aim = new PointF(
                        mouth.x + ux * shift, mouth.y + uy * shift);
                List<PointF> path = bankPath(ball, aim, sides, 1f);

                if (path != null && isClear(path, sides, pocket, index)) {
                    return path;
                }
            }

            return null;
        }

        // هل اللمسة على دائرة الكرة أو على خط المسار (بعيدا عن الحفر)؟
        private boolean onBallOrLine(float x, float y) {

            if (points.isEmpty()) {
                return false;
            }

            if (near(points.get(0), x, y)) {
                return true;
            }

            if (findPocket(x, y) != null) {
                return false;
            }

            float reach = Math.max(ballDiameter() / 2, 14 * unit);

            for (int i = 1; i < drawn.size(); i++) {
                if (distanceToSegment(x, y,
                        drawn.get(i - 1), drawn.get(i)) <= reach) {
                    return true;
                }
            }

            return false;
        }

        // ممر بعرض الكرة وفي وسطه الخط
        private void lane(Canvas c, PointF a, PointF b, int color) {

            paint.setStyle(Paint.Style.STROKE);
            // عرض الممر قطر الكرة، يبدأ من مركزها
            paint.setStrokeWidth(ballDiameter());
            paint.setColor(Color.argb(65, Color.red(color),
                    Color.green(color), Color.blue(color)));
            c.drawLine(a.x, a.y, b.x, b.y, paint);
            line(c, a, b, color);
        }

        @Override
        protected void onDraw(Canvas c) {

            super.onDraw(c);

            if (tracking) {
                return;
            }

            // أثر الكرة المسجل
            for (int i = 0; i < trail.size(); i++) {

                if (i > 0) {
                    line(c, trail.get(i - 1), trail.get(i), Color.YELLOW);
                }

                circle(c, trail.get(i), 3, Color.WHITE);
            }

            if (!report.isEmpty()) {
                drawReport(c);
            }

            if (editing && showTable) {

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(unit);
                paint.setColor(Color.YELLOW);
                c.drawRect(
                        topLeft.x,
                        topLeft.y,
                        bottomRight.x,
                        bottomRight.y,
                        paint
                );

                circle(c, topLeft, 16, Color.YELLOW);
                circle(c, bottomRight, 16, Color.YELLOW);
            }

            drawn.clear();

            if (points.size() > 0) {

                circle(
                        c,
                        points.get(0),
                        7,
                        Color.CYAN
                );
            }

            if (points.size() == 1) {
                direction(c, points.get(0));
            }

            if (points.size() < 2) {
                return;
            }

            PointF ball = points.get(0);
            PointF pocket = points.get(1);

            circle(
                    c,
                    pocket,
                    9,
                    Color.YELLOW
            );

            if (!direct && cushions.isEmpty()) {
                message(c, "اضغط على حافة، أو الحفرة ثانية للمباشر", pocket);
                return;
            }

            // ننتظر انتهاء فحص الكرات قبل الرسم
            if (!scanned) {
                return;
            }

            List<Integer> chosen = direct
                    ? new ArrayList<Integer>() : cushions;
            List<PointF> path = solve(ball, pocket, chosen);

            boolean possible = path != null;

            if (!possible) {
                path = bankPath(ball, mouthOf(pocket), chosen, 1f);
            }

            if (path == null) {
                message(c, "غير ممكن", pocket);
                return;
            }

            for (int i = 0; i + 1 < path.size(); i++) {

                PointF from = path.get(i);
                PointF to = path.get(i + 1);

                if (i == 0) {
                    drawn.add(from);
                }

                drawn.add(to);

                lane(c, from, to,
                        !possible ? Color.RED :
                        i == 0 ? Color.CYAN :
                        i == 1 ? Color.GREEN : Color.MAGENTA);

                if (!possible) {
                    PointF obstacle = blocker(from, to, ball);

                    if (obstacle != null) {
                        circle(c, obstacle, 9, Color.RED);
                    }
                }

                if (i + 2 < path.size()) {
                    circle(c, to, 6, Color.RED);
                }
            }

            advice(c, path);

        }
    }
                    }