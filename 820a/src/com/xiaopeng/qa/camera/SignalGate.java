package com.xiaopeng.qa.camera;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 同一条 ADB 会话发布车辆状态，主线程根据状态有效期控制浮窗。 */
public final class SignalGate {
    private static final String TAG = "CameraAssist";
    private static final long CAR_MAX_AGE_MS = 1800;
    private static final long CAMERA_MAX_AGE_MS = 3200;
    private static final long CAMERA_POLL_MS = 1500;
    private static final long FOCUS_POLL_MS = 800;
    private static final long OFF_DEBOUNCE_MS = 2500;
    private static final String CMD_CAR =
            "dumpsys car_service | grep -E 'lastEvent: ?Property=(BCM_LRTURNLAMP_ACTIVE_ST|BCM_(L|R)TURNLAMP_ST|VCU_CURRENT_GEARLEV|AVM_DISPLAY_MODE|SCU_BSD_(LEFT|RIGHT)_WARNING)'";
    private static final String CMD_FOCUS =
            "dumpsys window | grep -E 'mCurrentFocus|mResumedActivity'";
    private static final String CMD_CAMERA =
            "dump=$(dumpsys media.camera) && printf '%s\\n' \"$dump\" | grep -E 'Service global info|Active Camera Clients|Camera service|Camera ID: 2[ ,].*Client Package Name'";
    private static final Pattern BOTH = Pattern.compile(
            "BCM_LRTURNLAMP_ACTIVE_ST.*?int32Values:\\s*\\[\\s*([01])\\s*,\\s*([01])\\s*\\]");
    private static final Pattern LEFT = property("BCM_LTURNLAMP_ST");
    private static final Pattern RIGHT = property("BCM_RTURNLAMP_ST");
    private static final Pattern GEAR = property("VCU_CURRENT_GEARLEV");
    private static final Pattern MODE = property("AVM_DISPLAY_MODE");
    private static final Pattern BSD_LEFT = property("SCU_BSD_LEFT_WARNING");
    private static final Pattern BSD_RIGHT = property("SCU_BSD_RIGHT_WARNING");
    private static final Pattern CLIENT = Pattern.compile("Client Package Name:\\s*([A-Za-z0-9_.]+)");
    private static final Pattern FOCUS = Pattern.compile("mCurrentFocus.*?\\bu\\d+\\s+([A-Za-z0-9_.]+)/");
    private static final Pattern RESUMED = Pattern.compile("mResumedActivity.*?\\bu\\d+\\s+([A-Za-z0-9_.]+)/");

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile SignalGate current;

    private final Context service;
    private final AdbClient adb;
    private final Method signalChanged;
    private final Method hideOverlay;
    private final Thread thread;
    private volatile boolean linkEnabled;
    private volatile CarState car;
    private volatile long adbAt;
    private volatile long cameraAt;
    private volatile boolean cameraBusy;
    private volatile long focusAt;
    private volatile String focus = "";
    private String displayedTurn;
    private boolean turnWasActive;

    private final Runnable updateOverlay = new Runnable() {
        @Override
        public void run() {
            if (current != SignalGate.this) {
                return;
            }
            CarState state = freshCar();
            boolean allowed = state != null && canUseCamera(service);
            String turn = allowed && linkEnabled ? state.turn : null;
            if (!allowed || (turn == null && displayedTurn != null)) {
                hide();
            }
            if (linkEnabled && state != null && state.turn == null && !state.hazard && turnWasActive) {
                sendSignal(null, false);
                turnWasActive = false;
            }
            if (turn != null && !turn.equals(displayedTurn)) {
                turnWasActive = true;
                sendSignal(turn, true);
            }
            displayedTurn = turn;
            SideWarning.update(service);
            MAIN.postDelayed(this, 200);
        }
    };

    private SignalGate(Context service, AdbClient adb) throws ReflectiveOperationException {
        this.service = service;
        this.adb = adb;
        signalChanged = service.getClass().getMethod("onSignalChanged", String.class, boolean.class);
        hideOverlay = service.getClass().getDeclaredMethod("hideOverlayAndCamera");
        hideOverlay.setAccessible(true);
        thread = new Thread(this::poll, "CameraAssist-VehicleState");
        thread.setDaemon(true);
    }

    public static void attach(Context service, AdbClient adb) {
        detach();
        try {
            SignalGate gate = new SignalGate(service, adb);
            current = gate;
            gate.thread.start();
            MAIN.post(gate.updateOverlay);
        } catch (ReflectiveOperationException e) {
            Log.e(TAG, "无法初始化车辆状态巡检", e);
        }
    }

    public static void detach() {
        SignalGate gate = current;
        current = null;
        if (gate != null) {
            MAIN.removeCallbacks(gate.updateOverlay);
            gate.adb.close();
            gate.thread.interrupt();
        }
        RearMirror.stopForService();
    }

    public static void startLink(Context service) {
        AdbClient configured = new AdbClient(service);
        SignalGate gate = current;
        if (gate == null || !gate.adb.matchesAddress(configured)) {
            attach(service, configured);
            RearMirror.restoreIfEnabled(service);
        }
        setLinkEnabled(true);
    }

    public static void setLinkEnabled(boolean enabled) {
        SignalGate gate = current;
        if (gate != null) {
            gate.linkEnabled = enabled;
            gate.displayedTurn = null;
            gate.turnWasActive = false;
        }
    }

    public static void refreshOverlay() {
        SignalGate gate = current;
        if (gate != null) {
            gate.displayedTurn = null;
        }
    }

    public static boolean shouldSuppress(Object service, String direction) {
        SignalGate gate = current;
        if (gate == null || gate.service != service || !canUseCamera((Context) service)) {
            return true;
        }
        if ("MANUAL".equals(direction)) {
            return false;
        }
        CarState state = gate.freshCar();
        return !gate.linkEnabled || state == null || !direction.equals(state.turn);
    }

    public static boolean canUseCamera(Context context) {
        SignalGate gate = current;
        if (gate == null || !gate.hasCameraStatus() || gate.cameraBusy) {
            return false;
        }
        CarState state = gate.freshCar();
        return state != null && !state.hazard && gearAllows(context, state)
                && context.checkSelfPermission("android.permission.CAMERA") == 0
                && Settings.canDrawOverlays(context);
    }

    public static boolean canUseRearCamera(Context context) {
        SignalGate gate = current;
        if (gate == null || !gate.hasCameraStatus() || gate.cameraBusy) {
            return false;
        }
        CarState state = gate.freshCar();
        return state != null && gearAllows(context, state)
                && (!gate.linkEnabled || state.turn == null);
    }

    public static boolean factoryActiveNow() {
        SignalGate gate = current;
        return gate == null || !gate.hasCameraStatus() || gate.cameraBusy;
    }

    public static boolean isDriveNow() {
        CarState state = latestCar();
        return state != null && state.gear == 1;
    }

    public static boolean isReverseNow() {
        CarState state = latestCar();
        return state != null && state.gear == 3;
    }

    public static boolean isBsdLeft() {
        CarState state = latestCar();
        return state != null && state.bsdLeft;
    }

    public static boolean isBsdRight() {
        CarState state = latestCar();
        return state != null && state.bsdRight;
    }

    public static boolean isPollOk() {
        SignalGate gate = current;
        return gate != null && fresh(gate.adbAt, CAR_MAX_AGE_MS);
    }

    public static String foregroundPackage() {
        SignalGate gate = current;
        return gate != null && fresh(gate.focusAt, CAR_MAX_AGE_MS) ? gate.focus : "";
    }

    public static int avmMode() {
        CarState state = latestCar();
        return state == null ? -1 : state.mode;
    }

    public static void requestHide(String reason) {
        SignalGate gate = current;
        if (gate != null) {
            gate.hide();
            Log.w(TAG, reason);
        }
    }

    private static boolean gearAllows(Context context, CarState state) {
        return state.gear == 1 || (state.gear == 4 && OverlayPresets.isDebugMode(context));
    }

    private static CarState latestCar() {
        SignalGate gate = current;
        return gate == null ? null : gate.freshCar();
    }

    private CarState freshCar() {
        CarState state = car;
        return state != null && fresh(state.at, CAR_MAX_AGE_MS) ? state : null;
    }

    private boolean hasCameraStatus() {
        return fresh(cameraAt, CAMERA_MAX_AGE_MS)
                && !"com.xiaopeng.xmart.camera".equals(foregroundPackage());
    }

    private static boolean fresh(long at, long maxAge) {
        return at > 0 && SystemClock.elapsedRealtime() - at <= maxAge;
    }

    private void poll() {
        long lastCamera = 0;
        long lastFocus = 0;
        boolean permissionsChecked = false;
        while (current == this) {
            try {
                long now = SystemClock.elapsedRealtime();
                if (lastCamera == 0 || now - lastCamera >= CAMERA_POLL_MS) {
                    lastCamera = now;
                    refreshCamera();
                }
                if (lastFocus == 0 || now - lastFocus >= FOCUS_POLL_MS) {
                    lastFocus = now;
                    refreshFocus();
                }
                long requestedAt = SystemClock.elapsedRealtime();
                String output = adb.exec(CMD_CAR);
                adbAt = SystemClock.elapsedRealtime();
                car = parseCar(output, requestedAt, freshCar());
                if (!permissionsChecked && current == this) {
                    adb.grantPermissions(service);
                    permissionsChecked = true;
                    Log.i(TAG, "ADB 已连接，车辆状态巡检已启动");
                }
            } catch (Exception e) {
                adbAt = 0;
                car = null;
                cameraAt = 0;
                focusAt = 0;
                lastCamera = 0;
                lastFocus = 0;
                permissionsChecked = false;
            }
            try {
                Thread.sleep(linkEnabled ? 250 : 500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void refreshCamera() throws Exception {
        long requestedAt = SystemClock.elapsedRealtime();
        String output = adb.exec(CMD_CAMERA);
        Matcher clients = CLIENT.matcher(output);
        boolean busy = false;
        boolean recognized = output.contains("Service global info")
                || output.contains("Active Camera Clients") || output.contains("Camera service");
        while (clients.find()) {
            recognized = true;
            if (!service.getPackageName().equals(clients.group(1))) {
                busy = true;
            }
        }
        cameraBusy = busy;
        cameraAt = recognized ? requestedAt : 0;
    }

    private void refreshFocus() throws Exception {
        long requestedAt = SystemClock.elapsedRealtime();
        String output = adb.exec(CMD_FOCUS);
        Matcher matcher = FOCUS.matcher(output);
        if (!matcher.find()) {
            matcher = RESUMED.matcher(output);
            if (!matcher.find()) {
                focusAt = 0;
                return;
            }
        }
        focus = matcher.group(1);
        focusAt = requestedAt;
    }

    private static CarState parseCar(String output, long now, CarState previous) {
        int gear = value(GEAR, output);
        if (gear < 1 || gear > 4) {
            return null;
        }
        Matcher both = BOTH.matcher(output);
        boolean stable = both.find();
        int left = stable ? Integer.parseInt(both.group(1)) : value(LEFT, output);
        int right = stable ? Integer.parseInt(both.group(2)) : value(RIGHT, output);
        if (left < 0 || left > 1 || right < 0 || right > 1) {
            return null;
        }
        boolean hazard = left == 1 && right == 1;
        String turn = left == right ? null : left == 1 ? "LEFT" : "RIGHT";
        long activeAt = left + right > 0 ? now : 0;
        if (!stable && activeAt == 0 && previous != null && previous.activeAt > 0
                && now - previous.activeAt < OFF_DEBOUNCE_MS) {
            turn = previous.turn;
            hazard = previous.hazard;
            activeAt = previous.activeAt;
        }
        return new CarState(now, gear, turn, hazard, activeAt, value(MODE, output),
                value(BSD_LEFT, output) == 1, value(BSD_RIGHT, output) == 1);
    }

    private static Pattern property(String name) {
        return Pattern.compile(name + ".*?int32Values:\\s*\\[\\s*(-?\\d+)\\s*\\]");
    }

    private static int value(Pattern pattern, String output) {
        Matcher matcher = pattern.matcher(output);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : -1;
    }

    private void sendSignal(String direction, boolean on) {
        try {
            signalChanged.invoke(service, direction, on);
        } catch (ReflectiveOperationException e) {
            Log.e(TAG, "无法更新打灯联动", e);
        }
    }

    private void hide() {
        try {
            hideOverlay.invoke(service);
        } catch (ReflectiveOperationException e) {
            Log.e(TAG, "无法收起侧视浮窗", e);
        }
    }

    private static final class CarState {
        final long at;
        final int gear;
        final String turn;
        final boolean hazard;
        final long activeAt;
        final int mode;
        final boolean bsdLeft;
        final boolean bsdRight;

        CarState(long at, int gear, String turn, boolean hazard, long activeAt, int mode,
                boolean bsdLeft, boolean bsdRight) {
            this.at = at;
            this.gear = gear;
            this.turn = turn;
            this.hazard = hazard;
            this.activeAt = activeAt;
            this.mode = mode;
            this.bsdLeft = bsdLeft;
            this.bsdRight = bsdRight;
        }
    }
}
