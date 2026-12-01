package com.xiaopeng.qa.camera;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Camera1（旧版 Camera API）预览通路。
 *
 * 原厂 360 程序在 820A 车机上并不使用 Camera2，而是：
 *   Camera.open(2) -> 1280x720 / NV21 -> Camera.Parameters 里的 display-mode 选择视角
 * 本类复刻这一通路，供悬浮窗直接显示单侧摄像头画面。
 *
 * 所有 Xpeng 私有方法（setAvmDisplayMode / setCmdControlParameters 等）均通过反射调用，
 * 因此在标准 API 28 上可以编译，在缺少私有接口的设备上会安全降级。
 */
public final class Camera1Preview {

    private static final String TAG = "CameraAssist";

    private static final int AVM_CAMERA_ID = 2;
    private static final int SIDE_MODE = 8;
    private static final int MANUAL_MODE = 22;
    private static final long PREVIEW_TIMEOUT_MS = 3000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Context sContext;
    private static Camera sCamera;
    private static TextureView sTextureView;
    private static String sDirection;
    private static PreviewStart sPendingPreview;
    private static int sWidth = 1280;
    private static int sHeight = 720;
    private static Method sServiceLogMethod;

    private static final boolean DEBUG_LOG = false;

    private Camera1Preview() {
    }

    /** 侧视裁切依赖 2 号 AVM 输出。无法打开或设置视角时收起浮窗。 */
    public static boolean open(Context context, TextureView textureView, String direction) {
        if (textureView == null || context.checkSelfPermission("android.permission.CAMERA")
                != PackageManager.PERMISSION_GRANTED || SignalGate.shouldSuppress(context, direction)) {
            return false;
        }
        int mode = "MANUAL".equals(direction) ? MANUAL_MODE : SIDE_MODE;
        if (sCamera != null && sTextureView == textureView
                && ("MANUAL".equals(sDirection) == "MANUAL".equals(direction))) {
            sDirection = direction;
            return true;
        }

        long requestedAt = SystemClock.elapsedRealtime();
        RearMirror.hide();
        release();
        sContext = context;
        sTextureView = textureView;
        sDirection = direction;
        applyRoundedCorners(textureView);
        setRootVisible(false);
        try {
            long openingAt = SystemClock.elapsedRealtime();
            Camera camera = Camera.open(AVM_CAMERA_ID);
            long openedAt = SystemClock.elapsedRealtime();
            sCamera = camera;
            if (camera == null) {
                return false;
            }
            configure(camera);
            if (!applyMode(camera, mode)) {
                release();
                return false;
            }
            long configuredAt = SystemClock.elapsedRealtime();
            camera.setErrorCallback((error, failedCamera) -> MAIN.post(() -> {
                if (failedCamera == sCamera) {
                    SignalGate.requestHide("AVM 预览已中断");
                }
            }));
            Log.i(TAG, "侧视打开 direction=" + direction
                    + " 让位和准备=" + (openingAt - requestedAt) + "ms"
                    + " 打开相机=" + (openedAt - openingAt) + "ms"
                    + " 设置视角=" + (configuredAt - openedAt) + "ms");
            sPendingPreview = new PreviewStart(camera, textureView, configuredAt);
            sPendingPreview.start();
            return true;
        } catch (Exception e) {
            log("无法打开 AVM 摄像头：" + e);
            release();
            return false;
        }
    }

    public static boolean isActive() {
        return sCamera != null;
    }

    /** 让位时仅释放自己的相机会话，由原厂重新设置视角。 */
    public static void release() {
        PreviewStart pending = sPendingPreview;
        sPendingPreview = null;
        if (pending != null) {
            pending.cancel();
        }
        Camera camera = sCamera;
        sCamera = null;
        sTextureView = null;
        sContext = null;
        sDirection = null;
        if (camera != null) {
            closeCamera(camera);
        }
    }

    private static void closeCamera(Camera camera) {
        try {
            camera.stopPreview();
        } catch (Throwable ignored) {
        }
        try {
            camera.setPreviewTexture(null);
        } catch (Throwable ignored) {
        }
        try {
            camera.setPreviewCallback(null);
        } catch (Throwable ignored) {
        }
        try {
            camera.release();
        } catch (Throwable ignored) {
        }
    }

    private static void configure(Camera camera) {
        try {
            Camera.Parameters parameters = camera.getParameters();
            if (parameters == null) {
                log("Camera1: getParameters() 返回 null");
                return;
            }
            List<Camera.Size> sizes = parameters.getSupportedPreviewSizes();
            int width = 0;
            int height = 0;
            if (sizes != null && !sizes.isEmpty()) {
                Camera.Size best = null;
                int bestScore = Integer.MAX_VALUE;
                for (Camera.Size size : sizes) {
                    if (size.width == 1280 && size.height == 720) {
                        best = size;
                        bestScore = 0;
                        break;
                    }
                    int score = Math.abs(size.width - 1280) + Math.abs(size.height - 720);
                    if (size.width * 9 == size.height * 16) {
                        score -= 400; // 优先 16:9
                    }
                    if (score < bestScore) {
                        bestScore = score;
                        best = size;
                    }
                }
                if (best != null) {
                    width = best.width;
                    height = best.height;
                }
            }
            if (width <= 0 || height <= 0) {
                width = 1280;
                height = 720;
            }
            sWidth = width;
            sHeight = height;
            try {
                parameters.setPreviewSize(width, height);
                parameters.setPreviewFormat(ImageFormat.NV21);
            } catch (Throwable t) {
                log("Camera1: 设置预览尺寸/格式失败: " + t);
            }
            try {
                Camera.CameraInfo info = new Camera.CameraInfo();
                Camera.getCameraInfo(AVM_CAMERA_ID, info);
                log("Camera1: 参数 id=" + AVM_CAMERA_ID + " size=" + width + "x" + height
                        + " orientation=" + info.orientation + " facing=" + info.facing);
            } catch (Throwable ignored) {
            }
            log("Camera1: 支持尺寸=" + describeSizes(sizes));
            log("Camera1: 支持格式=" + parameters.getSupportedPreviewFormats());
            camera.setParameters(parameters);
        } catch (Throwable t) {
            log("Camera1: 配置异常: " + t);
        }
    }

    private static void setRootVisible(boolean visible) {
        try {
            TextureView view = sTextureView;
            if (view == null) {
                return;
            }
            final View root = view.getRootView();
            if (root == null) {
                return;
            }
            setWindowVisible(root, visible);
        } catch (Throwable ignored) {
        }
    }

    private static void setWindowVisible(View root, boolean visible) {
        try {
            android.view.ViewGroup.LayoutParams params = root.getLayoutParams();
            if (!(params instanceof android.view.WindowManager.LayoutParams)) {
                return;
            }
            android.view.WindowManager.LayoutParams lp =
                    (android.view.WindowManager.LayoutParams) params;
            int flag = android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (visible) {
                lp.flags &= ~flag;
            } else {
                lp.flags |= flag;
            }
            // 保留极低的窗口透明度，让 TextureView 仍可绘制并报告首帧。
            lp.alpha = visible ? 1f : 0.01f;
            android.view.WindowManager wm = (android.view.WindowManager)
                    root.getContext().getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                wm.updateViewLayout(root, lp);
            }
        } catch (Throwable ignored) {
        }
    }

    private static int dp(Context context, int value) {
        return (int) (value * context.getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 侧视浮窗也做成圆角：纹理自身 outline 裁剪 + 四角遮罩（兼容 TextureView 不跟随 outline 裁剪的情况）。 */
    private static void applyRoundedCorners(TextureView tv) {
        try {
            if (tv == null) {
                return;
            }
            final float radius = dp(tv.getContext(), 24);
            // 对整个浮窗（含视频子 View）做圆角裁剪，和流媒体后视镜同一套做法
            View parent = (View) tv.getParent();
            View clip = parent != null ? parent : tv;
            clip.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                }
            });
            clip.setClipToOutline(true);
            tv.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                }
            });
            tv.setClipToOutline(true);
        } catch (Throwable ignored) {
        }
    }

    /** 只在四个圆角外绘制面板色，把直角画面“盖”成圆角。 */
    static final class CornerMask extends View {
        private final float radius;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        CornerMask(Context context, float radius, int color) {
            super(context);
            this.radius = radius;
            paint.setColor(color);
            // 关键：纯自定义绘制的 View 默认可能被标记为不绘制
            setWillNotDraw(false);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            path.reset();
            path.addRect(0, 0, w, h, Path.Direction.CW);
            Path inner = new Path();
            inner.addRoundRect(0, 0, w, h, radius, radius, Path.Direction.CW);
            path.op(inner, Path.Op.DIFFERENCE);
            canvas.drawPath(path, paint);
        }
    }

    private static boolean applyMode(Camera camera, int mode) {
        if (SignalGate.shouldSuppress(sContext, sDirection)) {
            return false;
        }
        try {
            Camera.Parameters parameters = camera.getParameters();
            try {
                parameters.getClass().getMethod("setAvmDisplayMode", Integer.TYPE)
                        .invoke(parameters, mode);
            } catch (ReflectiveOperationException e) {
                parameters.set("display-mode", Integer.toString(mode));
            }
            setVendorParameter(parameters, "setAvmOverlayWorkSt", 255);
            setVendorParameter(parameters, "setAvmOutMode", 0);
            setVendorParameter(parameters, "setAvmCalibration", 0);
            camera.setParameters(parameters);
            return sendCmdControl(camera, parameters)
                    || Integer.toString(mode).equals(camera.getParameters().get("display-mode"));
        } catch (Exception e) {
            log("设置 AVM 视角失败：" + e);
            return false;
        }
    }

    private static void setVendorParameter(Camera.Parameters parameters, String name, int value) {
        try {
            parameters.getClass().getMethod(name, Integer.TYPE).invoke(parameters, value);
        } catch (ReflectiveOperationException ignored) {
        }
    }

    private static boolean sendCmdControl(Camera camera, Camera.Parameters parameters) {
        try {
            Method target = null;
            for (Method method : camera.getClass().getMethods()) {
                if ("setCmdControlParameters".equals(method.getName())
                        && method.getParameterTypes().length == 1
                        && method.getParameterTypes()[0].isInstance(parameters)) {
                    target = method;
                    break;
                }
            }
            if (target == null) {
                return false;
            }
            target.invoke(camera, parameters);
            return true;
        } catch (Throwable t) {
            log("Camera1: setCmdControlParameters 失败: " + t);
            return false;
        }
    }

    private static final class PreviewStart implements TextureView.SurfaceTextureListener {
        private final Camera camera;
        private final TextureView texture;
        private final TextureView.SurfaceTextureListener original;
        private final long configuredAt;
        private final Runnable timeout = () -> {
            if (sPendingPreview == this) {
                SignalGate.requestHide("AVM 预览首帧超时");
            }
        };
        private long previewStartedAt;
        private long previousTimestamp;
        private boolean framePending;

        PreviewStart(Camera camera, TextureView texture, long configuredAt) {
            this.camera = camera;
            this.texture = texture;
            this.configuredAt = configuredAt;
            original = texture.getSurfaceTextureListener();
        }

        void start() {
            texture.setSurfaceTextureListener(this);
            MAIN.postDelayed(timeout, PREVIEW_TIMEOUT_MS);
            SurfaceTexture surface = texture.getSurfaceTexture();
            if (surface != null) {
                startPreview(surface);
            }
        }

        void cancel() {
            MAIN.removeCallbacks(timeout);
            if (texture.getSurfaceTextureListener() == this) {
                texture.setSurfaceTextureListener(original);
            }
        }

        private void startPreview(SurfaceTexture surface) {
            if (sPendingPreview != this || previewStartedAt != 0) {
                return;
            }
            if (SignalGate.shouldSuppress(sContext, sDirection)) {
                SignalGate.requestHide("车机状态已变化，取消 AVM 预览");
                return;
            }
            try {
                long attachingAt = SystemClock.elapsedRealtime();
                previousTimestamp = surface.getTimestamp();
                surface.setDefaultBufferSize(sWidth, sHeight);
                camera.setPreviewTexture(surface);
                camera.startPreview();
                previewStartedAt = SystemClock.elapsedRealtime();
                Log.i(TAG, "侧视预览 direction=" + sDirection
                        + " 等待纹理=" + (attachingAt - configuredAt) + "ms"
                        + " 启动预览=" + (previewStartedAt - attachingAt) + "ms");
            } catch (Exception e) {
                SignalGate.requestHide("启动 AVM 预览失败：" + e);
            }
        }

        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            if (original != null) {
                original.onSurfaceTextureAvailable(surface, width, height);
            }
            MAIN.post(() -> startPreview(surface));
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
            if (original != null) {
                original.onSurfaceTextureSizeChanged(surface, width, height);
            }
            if (sPendingPreview == this && previewStartedAt != 0) {
                surface.setDefaultBufferSize(sWidth, sHeight);
            }
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
            return original == null || original.onSurfaceTextureDestroyed(surface);
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture surface) {
            if (original != null) {
                original.onSurfaceTextureUpdated(surface);
            }
            if (sPendingPreview != this || previewStartedAt == 0 || framePending
                    || surface.getTimestamp() == previousTimestamp) {
                return;
            }
            framePending = true;
            long firstFrameAt = SystemClock.elapsedRealtime();
            MAIN.post(() -> {
                if (sPendingPreview != this) {
                    return;
                }
                if (SignalGate.shouldSuppress(sContext, sDirection)) {
                    SignalGate.requestHide("车机状态已变化，取消 AVM 预览");
                    return;
                }
                setRootVisible(true);
                sPendingPreview = null;
                cancel();
                Log.i(TAG, "侧视首帧 direction=" + sDirection
                        + " 预览到首帧=" + (firstFrameAt - previewStartedAt) + "ms");
            });
        }
    }

    private static String describeSizes(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) {
            return "无";
        }
        StringBuilder builder = new StringBuilder();
        int count = Math.min(sizes.size(), 12);
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(sizes.get(i).width).append('x').append(sizes.get(i).height);
        }
        if (sizes.size() > count) {
            builder.append("...共").append(sizes.size()).append("项");
        }
        return builder.toString();
    }

    private static void log(String message) {
        if (!DEBUG_LOG) {
            return;
        }
        try {
            Method method = sServiceLogMethod;
            if (method == null) {
                Class<?> cls = Class.forName("com.xiaopeng.qa.camera.CameraOverlayService");
                method = cls.getMethod("serviceLog", String.class);
                sServiceLogMethod = method;
            }
            method.invoke(null, message);
        } catch (Throwable t) {
            Log.i(TAG, message);
        }
    }
}
