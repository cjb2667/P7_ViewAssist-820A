package com.xiaopeng.qa.camera;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** v1.228 侧视手势入口，服务仍由基础 APK 提供。 */
public final class OverlayTouch implements View.OnTouchListener {
    private final Object service;
    private Field overlayView;
    private Field windowManager;
    private Field direction;
    private Field editMode;
    private Field panX;
    private Field panY;
    private Field cameraScale;
    private Method render;
    private Method toggleEdit;
    private float downX;
    private float downY;
    private int initialX;
    private int initialY;
    private float initialPanX;
    private float initialPanY;
    private float initialSpan;
    private float initialScale;
    private boolean moved;
    private boolean pinching;
    private long lastTap;

    public OverlayTouch(Object service) {
        this.service = service;
        try {
            overlayView = field("overlayView");
            windowManager = field("wm");
            direction = field("direction");
            editMode = field("editMode");
            panX = field("panX");
            panY = field("panY");
            cameraScale = field("camScale");
            render = method("applyRenderTransform");
            toggleEdit = method("toggleEditMode");
        } catch (ReflectiveOperationException e) {
            Log.e("P7Touch", "无法初始化浮窗手势", e);
            toggleEdit = null;
        }
    }

    @Override
    public boolean onTouch(View view, MotionEvent event) {
        if (toggleEdit == null) {
            return false;
        }
        try {
            View root = (View) overlayView.get(service);
            if (root == null || !(root.getLayoutParams() instanceof WindowManager.LayoutParams)) {
                return false;
            }
            WindowManager.LayoutParams params = (WindowManager.LayoutParams) root.getLayoutParams();
            String side = (String) direction.get(service);
            boolean manual = "MANUAL".equals(side);
            boolean editing = !manual && editMode.getBoolean(service);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    downY = event.getRawY();
                    initialX = params.x;
                    initialY = params.y;
                    initialPanX = panX.getFloat(service);
                    initialPanY = panY.getFloat(service);
                    moved = false;
                    pinching = false;
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    if (editing && event.getPointerCount() == 2) {
                        initialSpan = span(event);
                        initialScale = cameraScale.getFloat(service);
                        pinching = true;
                        moved = true;
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (pinching && event.getPointerCount() >= 2) {
                        if (initialSpan > 0) {
                            cameraScale.setFloat(service, initialScale * span(event) / initialSpan);
                            render.invoke(service);
                        }
                    } else if (!pinching) {
                        float dx = event.getRawX() - downX;
                        float dy = event.getRawY() - downY;
                        moved = moved || Math.abs(dx) > 4 || Math.abs(dy) > 4;
                        if (moved && editing) {
                            panX.setFloat(service, initialPanX + dx);
                            panY.setFloat(service, initialPanY + dy);
                            render.invoke(service);
                        } else if (moved) {
                            params.x = initialX + Math.round(dx);
                            params.y = initialY + Math.round(dy);
                            ((WindowManager) windowManager.get(service)).updateViewLayout(root, params);
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (moved && !editing) {
                        savePosition(params, manual, side);
                    }
                    if (!moved && !manual && event.getActionMasked() == MotionEvent.ACTION_UP) {
                        long now = SystemClock.elapsedRealtime();
                        if (lastTap > 0 && now - lastTap < 400) {
                            lastTap = 0;
                            toggleEdit.invoke(service);
                        } else {
                            lastTap = now;
                        }
                    } else {
                        lastTap = 0;
                    }
                    return true;
                default:
                    return true;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w("P7Touch", "浮窗手势处理失败", e);
            return false;
        }
    }

    private void savePosition(WindowManager.LayoutParams params, boolean manual, String side) {
        String prefix = manual ? "" : "LEFT".equals(side) ? "left_" : "right_";
        ((Context) service).getSharedPreferences("cameraassist", 0).edit()
                .putInt(prefix + "overlay_pos_x", params.x)
                .putInt(prefix + "overlay_pos_y", params.y)
                .putBoolean(prefix + "overlay_pos_recorded", true)
                .apply();
    }

    private Field field(String name) throws NoSuchFieldException {
        Field field = service.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private Method method(String name) throws NoSuchMethodException {
        Method method = service.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        return method;
    }

    private static float span(MotionEvent event) {
        return (float) Math.hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1));
    }
}
