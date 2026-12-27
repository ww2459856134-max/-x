package top.bogey.touch_tool.service.sensor;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.start.SensorStartAction;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.utils.AppLog;

/**
 * 传感器触发监听：加速度计（摇一摇/翻转）+ 距离/光感/陀螺仪/计步。
 *
 * 事件设计：
 *  - 摇一摇：重力低通滤波后的加速度偏移量超过宽松阈值（8 m/s²）即上报，
 *    触发器按「灵敏度」针脚过滤（阈值越小越灵敏）
 *  - 翻转朝下 / 翻回正面：滤波重力 z 轴 + 滞回判定（<-7 朝下，>+7 朝上），
 *    边缘触发且优先于摇动判定——翻正动作的动态加速度不会吞掉翻转事件
 *  - 靠近遮挡 / 离开遮挡：距离传感器（on-change 型，事件只在状态变化瞬间发一次，
 *    因此不走节流；注册后的首个事件只记录基准，避免开启监听瞬间误触发）
 *  - 光线变暗 / 光线变亮：光照值相对基准突变（减半/翻倍）触发，1.5 秒冷却
 *  - 快速旋转：陀螺仪任一轴角速度超过阈值上报，触发器按灵敏度过滤
 *  - 计步：步数计数器（TYPE_STEP_COUNTER）累计步数变化即上报（detail=累计步数），
 *    触发器按「步数间隔」针脚过滤
 *
 * 只有存在启用的传感器触发任务时才按需注册所需传感器（updateSensorWatcher 调用）；
 * 所有状态仅传感器线程读写（单 listener 回调串行），无锁。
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
    public static final int EVENT_LIGHT_DARK = 5;
    public static final int EVENT_LIGHT_BRIGHT = 6;
    public static final int EVENT_GYRO_SPIN = 7;
    public static final int EVENT_STEP = 8;

    private static final long SHAKE_COOLDOWN_MS = 800;
    private static final long GYRO_COOLDOWN_MS = 800;
    private static final long LIGHT_COOLDOWN_MS = 1500;
    private static final float SHAKE_REPORT_THRESHOLD = 8f;   // 宽松上报阈值，触发器自行过滤
    private static final float GYRO_REPORT_THRESHOLD = 3f;    // rad/s，触发器按灵敏度过滤
    private static final float FLIP_DOWN_Z = -7f;             // 重力 z 低于此值视为屏幕朝下
    private static final float FLIP_UP_Z = 7f;                // 高于此值视为屏幕朝上（滞回）

    private SensorManager sensorManager = null;
    private boolean registered = false;

    private final float[] gravity = new float[3];
    private boolean gravityInit = false;
    private boolean faceDown = false;
    private long lastShakeAt = 0;
    private long lastGyroAt = 0;
    private long lastLightAt = 0;
    private float lightBase = 0;
    private boolean lightInit = false;
    private int stepBase = 0;
    private boolean stepInit = false;
    private boolean proxInit = false;

    /** 由 MainAccessibilityService.updateSensorWatcher 调用：按启用触发器所需事件按需注册传感器 */
    public synchronized void setEnabled(Set<Integer> requiredEvents, Context context) {
        boolean need = requiredEvents != null && !requiredEvents.isEmpty();
        if (need && !registered) {
            try {
                if (sensorManager == null) {
                    sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
                }
                SensorManager mgr = sensorManager;
                if (mgr == null) return;
                resetState();
                registered = true;
                StringBuilder log = new StringBuilder();
                if (needAny(requiredEvents, EVENT_SHAKE, EVENT_FLIP_DOWN, EVENT_FLIP_UP)) {
                    Sensor s = mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                    if (s != null) mgr.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL);
                    log.append(" 加速度计").append(s != null ? "✓" : "✗(不支持)");
                }
                if (needAny(requiredEvents, EVENT_PROXIMITY_NEAR, EVENT_PROXIMITY_FAR)) {
                    Sensor s = mgr.getDefaultSensor(Sensor.TYPE_PROXIMITY);
                    if (s != null) mgr.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL);
                    log.append(" 距离传感器").append(s != null ? "✓" : "✗(不支持)");
                }
                if (needAny(requiredEvents, EVENT_LIGHT_DARK, EVENT_LIGHT_BRIGHT)) {
                    Sensor s = mgr.getDefaultSensor(Sensor.TYPE_LIGHT);
                    if (s != null) mgr.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL);
                    log.append(" 光线传感器").append(s != null ? "✓" : "✗(不支持)");
                }
                if (needAny(requiredEvents, EVENT_GYRO_SPIN)) {
                    Sensor s = mgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
                    if (s != null) mgr.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL);
                    log.append(" 陀螺仪").append(s != null ? "✓" : "✗(不支持)");
                }
                if (needAny(requiredEvents, EVENT_STEP)) {
                    Sensor s = mgr.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);
                    if (s != null) mgr.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL);
                    log.append(" 计步器").append(s != null ? "✓" : "✗(不支持)");
                }
                AppLog.add("Sensor", "监听开启", log.toString().trim());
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

    private boolean needAny(Set<Integer> events, int... types) {
        for (int t : types) if (events.contains(t)) return true;
        return false;
    }

    private void resetState() {
        gravityInit = false;
        faceDown = false;
        lightInit = false;
        stepInit = false;
        proxInit = false;
        lastShakeAt = 0;
        lastGyroAt = 0;
        lastLightAt = 0;
    }

    /** 收集当前启用的传感器触发器所需要的事件类型集合 */
    public static Set<Integer> collectRequiredEvents() {
        Set<Integer> events = new HashSet<>();
        try {
            List<Task> tasks = TaskSaver.getInstance().getTasks(SensorStartAction.class);
            for (Task task : tasks) {
                List<Action> actions = task.getActions(SensorStartAction.class);
                for (Action action : actions) {
                    if (action instanceof SensorStartAction) {
                        SensorStartAction sensorAction = (SensorStartAction) action;
                        if (sensorAction.isEnable()) events.add(sensorAction.getSelectedEventIndex());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return events;
    }

    public boolean isEnabled() {
        return registered;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        try {
            switch (event.sensor.getType()) {
                case Sensor.TYPE_ACCELEROMETER:
                    handleAccelerometer(event, SystemClock.uptimeMillis());
                    break;
                case Sensor.TYPE_PROXIMITY:
                    handleProximity(event.values[0], SystemClock.uptimeMillis());
                    break;
                case Sensor.TYPE_LIGHT:
                    handleLight(event.values[0], SystemClock.uptimeMillis());
                    break;
                case Sensor.TYPE_GYROSCOPE:
                    handleGyro(event, SystemClock.uptimeMillis());
                    break;
                case Sensor.TYPE_STEP_COUNTER:
                    handleStep(event.values[0], SystemClock.uptimeMillis());
                    break;
                default:
                    break;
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

        // 翻转判定优先于摇动：用滞回（<-7 朝下，>+7 朝上）防临界抖动，
        // 且不受摇动事件 return 影响——翻正动作的动态加速度不会吞掉翻转边缘
        if (!faceDown && gravity[2] < FLIP_DOWN_Z) {
            faceDown = true;
            TaskInfoSummary.getInstance().setSensorInfo(EVENT_FLIP_DOWN, String.format("%.1f", gravity[2]));
        } else if (faceDown && gravity[2] > FLIP_UP_Z) {
            faceDown = false;
            TaskInfoSummary.getInstance().setSensorInfo(EVENT_FLIP_UP, String.format("%.1f", gravity[2]));
        }

        // 摇一摇：偏移量超宽松阈值即上报（冷却防单次摇动多次触发），触发器按灵敏度过滤
        float dx = x - gravity[0], dy = y - gravity[1], dz = z - gravity[2];
        float deviation = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (deviation > SHAKE_REPORT_THRESHOLD && now - lastShakeAt > SHAKE_COOLDOWN_MS) {
            lastShakeAt = now;
            TaskInfoSummary.getInstance().setSensorInfo(EVENT_SHAKE, String.format("%.1f", deviation));
        }
    }

    private void handleProximity(float value, long now) {
        float max = Float.MAX_VALUE;
        try {
            Sensor s = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);
            if (s != null) max = s.getMaximumRange();
        } catch (Throwable ignored) {
        }
        boolean near;
        if (max <= 1f) near = value > 0;                     // 二值传感器：0=远，最大值=近
        else near = value < max * 0.5f;
        // on-change 传感器：注册后首个事件只记录基准，避免开启监听瞬间误触发
        if (!proxInit) {
            proxInit = true;
            return;
        }
        TaskInfoSummary.getInstance().setSensorInfo(near ? EVENT_PROXIMITY_NEAR : EVENT_PROXIMITY_FAR,
                String.format("%.1f", value));
    }

    private void handleLight(float lux, long now) {
        // 首个事件只记录基准
        if (!lightInit) {
            lightBase = lux;
            lightInit = true;
            return;
        }
        if (now - lastLightAt < LIGHT_COOLDOWN_MS) return;
        // 相对基准减半/翻倍视为突变
        if (lux < lightBase * 0.5f) {
            lastLightAt = now;
            lightBase = lux;
            TaskInfoSummary.getInstance().setSensorInfo(EVENT_LIGHT_DARK, String.format("%.0f", lux));
        } else if (lux > lightBase * 2f) {
            lastLightAt = now;
            lightBase = lux;
            TaskInfoSummary.getInstance().setSensorInfo(EVENT_LIGHT_BRIGHT, String.format("%.0f", lux));
        }
    }

    private void handleGyro(SensorEvent event, long now) {
        float mag = Math.max(Math.max(Math.abs(event.values[0]), Math.abs(event.values[1])), Math.abs(event.values[2]));
        if (mag > GYRO_REPORT_THRESHOLD && now - lastGyroAt > GYRO_COOLDOWN_MS) {
            lastGyroAt = now;
            TaskInfoSummary.getInstance().setSensorInfo(EVENT_GYRO_SPIN, String.format("%.2f", mag));
        }
    }

    private void handleStep(float total, long now) {
        int steps = (int) total;
        // 首个事件只记录基准（counter 是开机以来累计值）
        if (!stepInit) {
            stepBase = steps;
            stepInit = true;
            return;
        }
        if (steps > stepBase) {
            stepBase = steps;
            TaskInfoSummary.getInstance().setSensorInfo(EVENT_STEP, String.valueOf(steps));
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
