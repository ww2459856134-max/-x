package top.bogey.touch_tool.service.sensor;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;

import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.utils.AppLog;

/**
 * 传感器触发监听：加速度计（摇一摇/翻转）+ 距离传感器（靠近/离开）。
 *
 * 事件设计：
 *  - 摇一摇：重力低通滤波后的加速度偏移量超过宽松阈值（10 m/s²）即上报原始事件，
 *    各触发器再按自己的「灵敏度」针脚过滤（阈值越小越灵敏）
 *  - 翻转朝下 / 翻回正面：加速度 z 轴估计屏幕朝向，±边缘触发（放桌面翻面即可触发）
 *  - 靠近遮挡 / 离开遮挡：距离传感器边缘触发
 *
 * 只有存在启用的传感器触发任务时才注册监听（update 由任务保存钩子调用）；
 * 加速度计用 SENSOR_DELAY_NORMAL（约 50Hz），功耗可忽略。所有事件上报前做
 * 400ms 全局节流，防止任务执行写剪贴板等连锁动作引发事件风暴。
 */
public final class SensorWatchManager implements SensorEventListener {
    private static final SensorWatchManager INSTANCE = new SensorWatchManager();

    public static SensorWatchManager getInstance() {
        return INSTANCE;
    }

    private SensorWatchManager() {
    }

    /** 事件类型索引（与 R.array.sensor_events 一一对应） */
    public static final int EVENT_SHAKE = 0;
    public static final int EVENT_FLIP_DOWN = 1;
    public static final int EVENT_FLIP_UP = 2;
    public static final int EVENT_PROXIMITY_NEAR = 3;
    public static final int EVENT_PROXIMITY_FAR = 4;

    private static final long GLOBAL_THROTTLE_MS = 400;
    private static final long SHAKE_COOLDOWN_MS = 800;
    private static final float SHAKE_REPORT_THRESHOLD = 10f; // 宽松上报阈值，触发器自行过滤
    private static final float FLIP_DOWN_Z = -8f;            // z 轴低于此值视为屏幕朝下

    private SensorManager sensorManager = null;
    private boolean registered = false;

    private final float[] gravity = new float[3];
    private boolean gravityInit = false;
    private boolean faceDown = false;
    private long lastShakeAt = 0;
    private long lastEventAt = 0;

    /** 由 MainAccessibilityService.updateSensorWatcher 调用：按是否有启用任务启停监听 */
    public synchronized void setEnabled(boolean need, Context context) {
        if (need && !registered) {
            try {
                if (sensorManager == null) {
                    sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
                }
                if (sensorManager == null) return;
                gravityInit = false;
                registered = true;
                SensorManager mgr = sensorManager;
                Sensor accel = mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                if (accel != null) mgr.registerListener(this, accel, SensorManager.SENSOR_DELAY_NORMAL);
                Sensor proximity = mgr.getDefaultSensor(Sensor.TYPE_PROXIMITY);
                if (proximity != null) mgr.registerListener(this, proximity, SensorManager.SENSOR_DELAY_NORMAL);
                AppLog.add("Sensor", "监听开启", "加速度计"
                        + (accel != null ? "✓" : "✗(不支持)") + " 距离传感器" + (proximity != null ? "✓" : "✗(不支持)"));
            } catch (Throwable t) {
                registered = false;
                AppLog.add("Sensor", "监听失败", String.valueOf(t));
            }
        } else if (!need && registered) {
            try {
                if (sensorManager != null) sensorManager.unregisterListener(this);
            } catch (Throwable ignored) {
            }
            registered = false;
            AppLog.add("Sensor", "监听停止", "没有启用的传感器触发任务");
        }
    }

    public boolean isEnabled() {
        return registered;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        long now = SystemClock.uptimeMillis();
        if (now - lastEventAt < GLOBAL_THROTTLE_MS) return;
        try {
            if (event.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                handleAccelerometer(event, now);
            } else if (event.sensor.getType() == Sensor.TYPE_PROXIMITY) {
                handleProximity(event, now);
            }
        } catch (Throwable ignored) {
        }
    }

    private void handleAccelerometer(SensorEvent event, long now) {
        float x = event.values[0], y = event.values[1], z = event.values[2];
        // 重力低通滤波：分离静态重力与动态加速度
        if (!gravityInit) {
            gravity[0] = x;
            gravity[1] = y;
            gravity[2] = z;
            gravityInit = true;
            return;
        }
        gravity[0] = gravity[0] * 0.9f + x * 0.1f;
        gravity[1] = gravity[1] * 0.9f + y * 0.1f;
        gravity[2] = gravity[2] * 0.9f + z * 0.1f;

        float dx = x - gravity[0], dy = y - gravity[1], dz = z - gravity[2];
        float deviation = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);

        // 摇一摇：偏移量超宽松阈值即上报，触发器按灵敏度过滤
        if (deviation > SHAKE_REPORT_THRESHOLD && now - lastShakeAt > SHAKE_COOLDOWN_MS) {
            lastShakeAt = now;
            lastEventAt = now;
            TaskInfoSummary.getInstance().setSensorInfo(EVENT_SHAKE, String.format("%.1f", deviation));
            return;
        }
        // 翻转：z 轴（重力方向）估计屏幕朝上/朝下，边缘触发
        boolean fd = gravity[2] < FLIP_DOWN_Z;
        if (fd != faceDown) {
            faceDown = fd;
            lastEventAt = now;
            TaskInfoSummary.getInstance().setSensorInfo(fd ? EVENT_FLIP_DOWN : EVENT_FLIP_UP,
                    String.format("%.1f", gravity[2]));
        }
    }

    private void handleProximity(SensorEvent event, long now) {
        float value = event.values[0];
        float max = event.sensor.getMaximumRange();
        boolean near = value < max && value > 0;
        if (max <= 0) near = value > 0;
        lastEventAt = now;
        TaskInfoSummary.getInstance().setSensorInfo(near ? EVENT_PROXIMITY_NEAR : EVENT_PROXIMITY_FAR,
                String.format("%.1f", value));
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
