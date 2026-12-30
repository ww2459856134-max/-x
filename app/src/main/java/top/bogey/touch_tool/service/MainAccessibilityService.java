package top.bogey.touch_tool.service;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.view.ContextThemeWrapper;
import android.graphics.PixelFormat;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.hardware.HardwareBuffer;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.FileObserver;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.MutableLiveData;

import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.start.BroadcastStartAction;
import top.bogey.touch_tool.bean.action.start.ClipboardStartAction;
import top.bogey.touch_tool.bean.action.start.FileStartAction;
import top.bogey.touch_tool.bean.action.start.GeofenceStartAction;
import top.bogey.touch_tool.bean.action.start.NodeAppearStartAction;
import top.bogey.touch_tool.bean.action.start.NotificationButtonStartAction;
import top.bogey.touch_tool.bean.action.start.StartAction;
import top.bogey.touch_tool.bean.action.start.TimeStartAction;
import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.bean.other.log.NormalLog;
import top.bogey.touch_tool.bean.save.log.LogSaver;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.service.capture.CaptureService;
import top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager;
import top.bogey.touch_tool.service.receiver.BootCompletedReceiver;
import top.bogey.touch_tool.service.receiver.SystemEventReceiver;
import top.bogey.touch_tool.service.super_user.SuperUser;
import top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser;
import top.bogey.touch_tool.ui.InstantActivity;
import top.bogey.touch_tool.ui.MainActivity;
import top.bogey.touch_tool.ui.PermissionActivity;
import top.bogey.touch_tool.ui.custom.float_view.KeepAliveFloatView;
import top.bogey.touch_tool.ui.play.PlayFloatView;
import top.bogey.touch_tool.service.clipboard.ClipboardWatchManager;
import top.bogey.touch_tool.utils.AppLog;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.ThreadUtil;
import top.bogey.touch_tool.utils.callback.BooleanResultCallback;
import top.bogey.touch_tool.utils.float_window_manager.FloatWindow;

@SuppressLint("AccessibilityPolicy")
public class MainAccessibilityService extends AccessibilityService {
    static {
        System.loadLibrary("native");
    }

    public static final MutableLiveData<Boolean> enabled = new MutableLiveData<>(false);
    public static final MutableLiveData<Boolean> connected = new MutableLiveData<>(false);

    public static final String INTENT_KEY_DELETE_URI = "INTENT_KEY_DELETE_URI";
    public static final String URI = "URI";
    public static final String INTENT_KEY_AUTO_BACKUP = "INTENT_KEY_AUTO_BACKUP";

    private SystemEventReceiver systemEventReceiver;
    private final TaskInfoSummary taskInfoSummary = TaskInfoSummary.getInstance();
    /** 窗口变化兜底日志节流（2312）：相邻同内容 30s 只记一条 */
    private String lastFallbackLogKey;
    private long lastFallbackLogTime;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;

        // 剪贴板触发器检查放在最前：弹出菜单等无源事件的 className/packageName 可能为 null，
        // 不能让后面的空值保护拦掉剪贴板检查（v3 管理器内部自带节流、去重与抑制判断）
        if (hasEnabledActions(ClipboardStartAction.class)) {
            ClipboardWatchManager.getInstance().onEvent(this, event);
        }

        int eventType = event.getEventType();
        // 空值安全取值（恢复原版结构，2300 根因修复）：TYPE_WINDOWS_CHANGED 事件天生不带
        // className/packageName，之前的「空值提前 return」把窗口变化事件全部丢弃——
        // HyperOS 桌面不发窗口状态变化事件，桌面识别只能靠这个兜底，于是桌面永远识别不到。
        // 现改为各分支内部按需判空，无源事件不再被一刀切丢弃
        String packageName = event.getPackageName() == null ? null : event.getPackageName().toString();
        String className = event.getClassName() == null ? null : event.getClassName().toString();

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            // 控件出现触发器检查，方法内部自带节流与开关判断
            if (packageName != null && !packageName.isEmpty()) checkNodeAppear(packageName);
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (packageName == null || className == null) return;
            if (packageName.isEmpty() || className.isEmpty()) return;
            // 采集窗口事件供日志页排查（恢复原版行为）：桌面识别三轮修复后仍异常，
            // 需要安卓 17 设备上桌面切换时真实的包名/类名/判定结果来定位
            top.bogey.touch_tool.utils.AppLog.add(top.bogey.touch_tool.utils.AppLog.CATEGORY_ACTIVITY, packageName, className);
            // 桌面应用需要检查实际界面与事件是否匹配
            if (taskInfoSummary.isLauncherApp(packageName)) {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null && root.getPackageName() != null) {
                    if (!Objects.equals(packageName, root.getPackageName().toString())) {
                        // 界面不匹配直接退出
                        top.bogey.touch_tool.utils.AppLog.add(top.bogey.touch_tool.utils.AppLog.CATEGORY_ACTIVITY, packageName,
                                "桌面事件根不匹配，退出: root=" + root.getPackageName());
                        return;
                    }
                }
                // 桌面只按包名判定（2298）：安卓 17/HyperOS 桌面事件的类名与声明界面可能不符，
                // 走 enterActivity 的 isActivityClass 校验会被拒（桌面永远进不了），改走 enterLauncher
                taskInfoSummary.enterLauncher(packageName, className);
            } else {
                taskInfoSummary.enterActivity(packageName, className);
            }
        } else if (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // 恢复原版（2294）：部分桌面（MIUI）切回桌面不发窗口状态变化事件，按激活窗口兜底。
            // 2301：Android 17/HyperOS 桌面窗口的 root 包名被系统隐藏（2300 日志证据——桌面期间
            // 「窗口变化兜底 无激活应用窗口」），改为分层判定：激活窗口→全部应用窗口→窗口标题，
            // 并落全量窗口清点日志供后续排查
            String windowPackage = null;
            String activePackage = null;
            StringBuilder windowDump = new StringBuilder();
            for (android.view.accessibility.AccessibilityWindowInfo window : getWindows()) {
                if (window.getType() != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                String pkg = null;
                AccessibilityNodeInfo root = window.getRoot();
                if (root != null && root.getPackageName() != null) {
                    pkg = root.getPackageName().toString();
                } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU && window.getTitle() != null) {
                    pkg = window.getTitle().toString();
                }
                if (windowDump.length() > 0) windowDump.append(", ");
                windowDump.append("active=").append(window.isActive()).append("/pkg=").append(pkg == null ? "null" : pkg);
                if (pkg == null || pkg.isEmpty()) continue;
                if (window.isActive() && activePackage == null) activePackage = pkg;
            }
            // 2304 根因修复：应用内时桌面窗口虽不可见但仍存在于窗口列表（root=com.miui.home），
            // 旧逻辑「扫描全部窗口找桌面」会在应用内被后台桌面窗口误命中，把 packageActivity
            // 拉回桌面 → 手动执行悬浮窗在应用内隐藏后又被重新显示。激活窗口包名可识别且非桌面
            // 时（2300 日志已证明应用内激活窗口 root 可识别）必然处于应用内，直接放弃桌面判定
            if (activePackage != null && !taskInfoSummary.isLauncherApp(activePackage)) {
                // 日志节流（2312）：应用内每次 WINDOWS_CHANGED 都记一条会把日志缓冲刷满
                // （实测同一秒 4-5 条），相邻同包名 30s 内只记一次
                long now = System.currentTimeMillis();
                if (!activePackage.equals(lastFallbackLogKey) || now - lastFallbackLogTime > 30_000L) {
                    lastFallbackLogKey = activePackage;
                    lastFallbackLogTime = now;
                    top.bogey.touch_tool.utils.AppLog.add(top.bogey.touch_tool.utils.AppLog.CATEGORY_ACTIVITY, "窗口变化兜底",
                            "激活窗口=" + activePackage + "（非桌面，应用内不判定桌面）");
                }
            } else {
                // 激活窗口不可识别或本身就是桌面：按窗口列表找桌面窗口（原 2301 逻辑）。
                // 2306：桌面窗口必须处于激活态才采纳——从桌面进应用的过渡期桌面窗口已非激活，
                // 否则群友实测（米14/安卓17）「从桌面进应用会多检查出一次桌面」；且进入非桌面
                // 应用后 1.5s 内不做桌面判定（过渡去抖）
                for (android.view.accessibility.AccessibilityWindowInfo window : getWindows()) {
                    if (window.getType() != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                    if (!window.isActive()) continue;
                    AccessibilityNodeInfo root = window.getRoot();
                    String pkg = null;
                    if (root != null && root.getPackageName() != null) {
                        pkg = root.getPackageName().toString();
                    } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU && window.getTitle() != null) {
                        pkg = window.getTitle().toString();
                    }
                    if (pkg == null || pkg.isEmpty()) continue;
                    if (taskInfoSummary.isLauncherApp(pkg)) {
                        windowPackage = pkg;
                        break;
                    }
                }
                boolean enteringApp = System.currentTimeMillis() - taskInfoSummary.getLastEnterNonLauncherTime() < 1500;
                if (windowPackage != null && !enteringApp && taskInfoSummary.isLauncherApp(windowPackage)) {
                    taskInfoSummary.enterLauncher(windowPackage, null);
                } else {
                    // 兜底未命中桌面：记录全量窗口清点（激活态+包名），供日志页排查（同款节流）
                    String dumpKey = String.valueOf(windowPackage) + "|" + windowDump;
                    long now2 = System.currentTimeMillis();
                    if (!dumpKey.equals(lastFallbackLogKey) || now2 - lastFallbackLogTime > 30_000L) {
                        lastFallbackLogKey = dumpKey;
                        lastFallbackLogTime = now2;
                        top.bogey.touch_tool.utils.AppLog.add(top.bogey.touch_tool.utils.AppLog.CATEGORY_ACTIVITY, "窗口变化兜底",
                                (windowPackage == null ? "无可识别应用窗口" : windowPackage + "（非桌面）") + "｜窗口清点 [" + windowDump + "]");
                    }
                }
            }
        } else if (eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            Map<String, String> content = new HashMap<>();
            List<CharSequence> textList = event.getText();

            if (className.contains(Notification.class.getSimpleName())) {
                if (SettingSaver.PERMISSION_NOTIFICATION.get() != 0) return;

                Notification notification = (Notification) event.getParcelableData();
                if (notification != null && notification.extras != null) {
                    Bundle extras = notification.extras;
                    for (String key : extras.keySet()) {
                        String value = extras.getString(key);
                        content.put(key, value);
                    }
                } else if (!textList.isEmpty()) {
                    String s = textList.get(0).toString();
                    Pattern pattern = AppUtil.getPattern("^(.+?): (.+)$");
                    if (pattern != null) {
                        Matcher matcher = pattern.matcher(s);
                        if (matcher.find()) {
                            content.put(Notification.EXTRA_TITLE, matcher.group(1));
                            content.put(Notification.EXTRA_TEXT, matcher.group(2));
                        }
                    }
                }

                taskInfoSummary.setNotification(TaskInfoSummary.NotificationType.NOTIFICATION, packageName, content);
            } else if (className.contains(Toast.class.getSimpleName())) {
                if (textList.isEmpty()) return;
                String text = textList.get(0).toString();
                content.put(Notification.EXTRA_TEXT, text);
                taskInfoSummary.setNotification(TaskInfoSummary.NotificationType.TOAST, packageName, content);
            }
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        com.ybblab.ddremote.RemoteDiagnostics.INSTANCE.append(this, "a11y", "service connected");
        connected.setValue(true);
        setEnabled(SettingSaver.APP_SERVICE.get());
        // 副屏守护模式：进程被系统杀掉后 sticky 服务重连是恢复的必经之路，
        // 会话表为空且快照非空时按快照自动重建副屏并拉回应用
        top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                .recoverIfNeeded("无障碍服务重连");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        com.ybblab.ddremote.RemoteDiagnostics.INSTANCE.append(this, "a11y", "service unbind");
        connected.setValue(false);
        return super.onUnbind(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        MainApplication.getInstance().setService(this);
    }

    @Override
    public void onDestroy() {
        com.ybblab.ddremote.RemoteDiagnostics.INSTANCE.append(this, "a11y", "service destroy");
        super.onDestroy();
        if (virtualFloat != null) {
            virtualFloat.dismiss();
            virtualFloat = null;
        }
        connected.setValue(false);
        top.bogey.touch_tool.service.display.MainScreenMirror.stop();
        top.bogey.touch_tool.service.display.ShellFrameStream.stop();
        setEnabled(false);
        MainApplication.getInstance().setService(null);
        FloatWindow.reset();
    }

    // 虚拟屏悬浮窗（副屏触控指示层）
    private top.bogey.touch_tool.service.display.VirtualFloatController virtualFloat;

    public void showVirtualFloat(int displayId) {
        if (virtualFloat == null) virtualFloat = new top.bogey.touch_tool.service.display.VirtualFloatController(this);
        virtualFloat.attach(displayId);
    }

    public boolean isVirtualFloatShowing() {
        return virtualFloat != null && virtualFloat.isShowing();
    }

    public void retakeVirtualFloatListener() {
        if (virtualFloat != null) virtualFloat.retakeListener();
    }

    public void hideVirtualFloat() {
        if (virtualFloat != null) virtualFloat.dismiss();
    }

    public boolean isConnected() {
        return Boolean.TRUE.equals(connected.getValue());
    }

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled.getValue()) && isConnected();
    }

    /**
     * KeepAliveFloatView 是手动执行悬浮窗的宿主。之前由透明的 FloatViewActivity 自动启动创建，
     * 但那样会在无障碍重连时闪一下透明 Activity；现在由服务直接创建，避免闪烁又保证手动悬浮窗能显示。
     */
    private void ensureKeepAliveFloatView() {
        if (!isEnabled()) return;
        if (FloatWindow.getView(KeepAliveFloatView.class.getName()) != null) return;
        new Handler(Looper.getMainLooper()).post(() -> {
            if (!isEnabled()) return;
            if (FloatWindow.getView(KeepAliveFloatView.class.getName()) == null) {
                ContextThemeWrapper themed = new ContextThemeWrapper(this, R.style.Theme_TouchTool_DayNight);
                new KeepAliveFloatView(themed).show();
            }
        });
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    public void setEnabled(boolean bool) {
        enabled.setValue(bool);

        if (isEnabled()) {
            systemEventReceiver = new SystemEventReceiver(this);
            systemEventReceiver.register();

            resetAllAlarm();
            resetAllBroadcast();
            resetAllFileObservers();
            updateWebhookServer();
            updateCloudClient();
            updateClipboardWatcher();
            updateSensorWatcher();
            replaceNodeAppear(null);
            updateGeofenceListener();
            rebuildTaskButtons();
            updateVoiceRecognizer();
            initTTS();
            SuperUser.getInstance().init(result -> {
            });
            // 应用数据装载（2296）：resetApps 是 apps/launcherApps 两个缓存唯一的装载入口，
            // 原版靠自动拉起的透明 FloatViewActivity.onStart 触发；fork 改为服务直建悬浮窗后
            // 这条链断了——升级/进程重启/无障碍重连后 apps 与 launcherApps 恒为空，
            // isLauncherApp/isActivityClass 全部失效，导致桌面识别不到、桌面手动执行悬浮窗不显示。
            // 这里在服务连接时直接装载（后台线程），不再依赖透明 Activity。
            ThreadUtil.execute(() -> {
                if (isEnabled()) TaskInfoSummary.getInstance().resetApps();
            });
            ensureKeepAliveFloatView();
        } else {
            if (systemEventReceiver != null) systemEventReceiver.unregister();
            systemEventReceiver = null;

            if (tts != null) tts.shutdown();
            tts = null;

            stopAllTask();
            stopCapture();
            stopSound(null);
            cancelAllAlarm();
            cancelAllBroadcast();
            cancelAllFileObservers();
            stopVoiceListening();
            updateClipboardWatcher();
            updateSensorWatcher();
            top.bogey.touch_tool.service.webhook.WebhookServer.stop();
            top.bogey.touch_tool.service.cloud.CloudClient.stop();
            nodeAppearEnabled = false;
            if (geofenceListener != null && locationManager != null) locationManager.removeUpdates(geofenceListener);
            geofenceListener = null;
            cancelTaskButtons();
            destroyTTS();
            SuperUser.getInstance().exit();
            FloatWindow.dismiss(KeepAliveFloatView.class.getName());
        }
    }

    // 任务 ----------------------------------------------------------------------------- start
    private final Set<TaskRunnable> tasks = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<ITaskListener> listeners = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public void addListener(ITaskListener listener) {
        listeners.add(listener);
    }

    public void removeListener(ITaskListener listener) {
        listeners.remove(listener);
    }

    public void runTask(Task task, StartAction startAction) {
        runTask(task, startAction, null);
    }

    public TaskRunnable runTask(Task task, StartAction startAction, ITaskListener listener) {
        return runTask(task, startAction, listener, false);
    }

    /**
     * @param useBranchPool true 时提交到并行分支专用线程池（性能优化 #4），
     *                      避免父任务阻塞共享池线程、分支排队互锁
     */
    public TaskRunnable runTask(Task task, StartAction startAction, ITaskListener listener, boolean useBranchPool) {
        cleanInterruptTask();

        if (task == null || startAction == null) return null;
        if (!isEnabled()) return null;

        if (startAction.getRestartType() == StartAction.RestartType.CANCEL) {
            if (isTaskRunning(task, startAction)) return null;
        }

        TaskRunnable runnable = new TaskRunnable(task, startAction);
        if (listener != null) runnable.addListener(listener);

        runnable.addListener(new ITaskListener() {

            @Override
            public void onStart(TaskRunnable runnable) {
                StartAction action = runnable.getStartAction();
                if (!action.isShow()) return;

                ActionType actionType = action.getType();
                if (actionType == ActionType.MANUAL_START) return;
                if (actionType == ActionType.INNER_START) return;
                PlayFloatView.addRunningAction(runnable);
            }

            @Override
            public void onFinish(TaskRunnable runnable) {
                tasks.remove(runnable);
            }
        });

        // 直接加入到任务列表。如果在开始里加入，需要等待线程启动，当同时有多条开始进来时，重入策略会失效
        if (startAction.getRestartType() == StartAction.RestartType.RESTART) {
            TaskRunnable taskRunnable = getTaskRunnable(task.getId(), startAction.getId());
            if (taskRunnable != null) {
                taskRunnable.stop();
            }
        }
        tasks.add(runnable);

        listeners.stream().filter(Objects::nonNull).forEach(runnable::addListener);
        Future<?> future;
        try {
            future = useBranchPool ? ThreadUtil.submitBranchTask(runnable) : ThreadUtil.submitTask(runnable);
        } catch (RejectedExecutionException e) {
            // 线程池容量已满，任务没有真正提交，也就永远不会触发 onFinish，
            // 必须立刻从运行列表里移除，否则会被当成运行中的任务
            tasks.remove(runnable);
            Log.e("TAG", "runTask: 线程池已满，任务未能提交", e);
            return null;
        }
        if (future == null) {
            // 分支池已满（submitBranchTask 已兜住拒绝异常），同样要立刻移除
            tasks.remove(runnable);
            return null;
        }
        runnable.setFuture(future);
        return runnable;
    }

    public boolean isTaskRunning(Task task) {
        if (task == null) return false;
        TaskRunnable runnable = getTaskRunnable(task.getId(), null);
        return runnable != null && !runnable.isInterrupt();
    }

    public boolean isTaskRunning(Task task, Action action) {
        if (task == null || action == null) return false;
        TaskRunnable runnable = getTaskRunnable(task.getId(), action.getId());
        return runnable != null && !runnable.isInterrupt();
    }

    public TaskRunnable getTaskRunnable(String taskId, String actionId) {
        for (TaskRunnable runnable : tasks) {
            if (runnable.isInterrupt()) continue;

            Task startTask = runnable.getStartTask();
            if (taskId.equals(startTask.getId())) {
                if (actionId != null) {
                    Action action = runnable.getStartAction();
                    if (actionId.equals(action.getId())) {
                        return runnable;
                    }
                } else {
                    return runnable;
                }
            }
        }
        return null;
    }

    public List<TaskRunnable> getRunningTask() {
        // 任务中断后要等线程跑完 onFinish 才会从列表移除，
        // 这段窗口里已停止的任务不能算运行中，过滤掉才与 isTaskRunning 的判断一致
        List<TaskRunnable> runningTasks = new ArrayList<>(tasks);
        runningTasks.removeIf(TaskRunnable::isInterrupt);
        return runningTasks;
    }

    private void cleanInterruptTask() {
        tasks.removeIf(TaskRunnable::isInterrupt);
    }

    public void stopTask(Task task) {
        if (task == null) return;
        for (TaskRunnable runnable : tasks) {
            if (runnable.isInterrupt()) continue;

            Task startTask = runnable.getStartTask();
            if (task.equals(startTask)) {
                runnable.stop();
            }
        }
    }

    public void stopAllTask() {
        for (TaskRunnable runnable : tasks) {
            if (runnable.isInterrupt()) continue;
            runnable.stop();
        }
    }

    public void stopAllTask(Task excludeTask, StartAction excludeAction) {
        for (TaskRunnable runnable : tasks) {
            if (runnable.isInterrupt()) continue;
            if (runnable.getStartTask().equals(excludeTask) && runnable.getStartAction().equals(excludeAction)) continue;
            runnable.stop();
        }
    }
    // 任务 ----------------------------------------------------------------------------- end

    // 定时 ----------------------------------------------------------------------------- start
    private PendingIntent getAlarmPendingIntent(String taskId, String actionId) {
        Intent intent = new Intent(InstantActivity.INTENT_KEY_DO_ACTION);
        intent.putExtra(InstantActivity.TASK_ID, taskId);
        intent.putExtra(InstantActivity.ACTION_ID, actionId);

        return PendingIntent.getBroadcast(this, Objects.hashCode(taskId + actionId), intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent getAlarmPendingIntent(Uri uri) {
        Intent intent = new Intent(INTENT_KEY_DELETE_URI);
        intent.putExtra(URI, uri);
        return PendingIntent.getBroadcast(this, Objects.hashCode(uri.toString()), intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent getAlarmPendingIntent() {
        Intent intent = new Intent(INTENT_KEY_AUTO_BACKUP);
        return PendingIntent.getBroadcast(this, Objects.hashCode(INTENT_KEY_AUTO_BACKUP), intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    public void resetAllAlarm() {
        List<Task> tasks = TaskSaver.getInstance().getTasks(TimeStartAction.class);
        for (Task task : tasks) {
            for (Action action : task.getActions(TimeStartAction.class)) {
                TimeStartAction timeStartAction = (TimeStartAction) action;
                cancelAlarm(task, timeStartAction);
                if (timeStartAction.isEnable()) {
                    addAlarm(task, timeStartAction);
                }
            }
        }
        addAlarm();
        rebuildTimerControl();
    }

    public void cancelAllAlarm() {
        List<Task> tasks = TaskSaver.getInstance().getTasks(TimeStartAction.class);
        for (Task task : tasks) {
            for (Action action : task.getActions(TimeStartAction.class)) {
                TimeStartAction timeStartAction = (TimeStartAction) action;
                cancelAlarm(task, timeStartAction);
            }
        }
        cancelAlarm();
        rebuildTimerControl();
    }

    // 定时全局开关（通知栏） -------------------------------------------------------------- start

    private static final String ACTION_TIMER_TOGGLE = "top.bogey.touch_tool.TIMER_TOGGLE";
    private static final String CHANNEL_TIMER_CONTROL = "timer_control";
    private static final int NOTIFICATION_TIMER_CONTROL_ID = 10002;

    private BroadcastReceiver timerToggleReceiver;

    /** 定时控制通知：有启用的定时任务时挂起，一键暂停/恢复全部排期（配置不清，恢复时重排） */
    public void rebuildTimerControl() {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        boolean paused = SettingSaver.TIMERS_PAUSED.get();
        boolean hasTimers = hasEnabledActions(TimeStartAction.class);

        if (!hasTimers && !paused) {
            manager.cancel(NOTIFICATION_TIMER_CONTROL_ID);
            if (timerToggleReceiver != null) {
                try {
                    unregisterReceiver(timerToggleReceiver);
                } catch (IllegalArgumentException ignored) {
                }
                timerToggleReceiver = null;
            }
            return;
        }

        if (timerToggleReceiver == null) {
            timerToggleReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    toggleTimers();
                }
            };
            ContextCompat.registerReceiver(this, timerToggleReceiver, new IntentFilter(ACTION_TIMER_TOGGLE), ContextCompat.RECEIVER_EXPORTED);
        }

        manager.createNotificationChannel(new NotificationChannel(CHANNEL_TIMER_CONTROL, getString(R.string.timer_control_title), NotificationManager.IMPORTANCE_DEFAULT));
        PendingIntent toggleIntent = PendingIntent.getBroadcast(this, NOTIFICATION_TIMER_CONTROL_ID,
                new Intent(ACTION_TIMER_TOGGLE), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_TIMER_CONTROL)
                .setSmallIcon(R.drawable.icon_widgets)
                .setContentTitle(getString(R.string.timer_control_title))
                .setContentText(paused ? getString(R.string.timer_control_paused) : getString(R.string.timer_control_running))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(R.drawable.icon_widgets, paused ? getString(R.string.timer_control_resume) : getString(R.string.timer_control_pause), toggleIntent);
        try {
            manager.notify(NOTIFICATION_TIMER_CONTROL_ID, builder.build());
        } catch (SecurityException ignored) {
        }
    }

    /** 通知栏一键暂停/恢复全部定时 */
    private void toggleTimers() {
        boolean paused = SettingSaver.TIMERS_PAUSED.get();
        SettingSaver.TIMERS_PAUSED.set(!paused);
        if (!paused) {
            // 刚按下暂停：撤掉全部闹钟与倒计时通知（配置保留）
            List<Task> tasks = TaskSaver.getInstance().getTasks(TimeStartAction.class);
            for (Task task : tasks) {
                for (Action action : task.getActions(TimeStartAction.class)) {
                    cancelAlarm(task, (TimeStartAction) action);
                }
            }
            rebuildTimerControl();
        } else {
            // 恢复：重新排期全部启用的定时任务
            resetAllAlarm();
        }
    }

    // 定时全局开关（通知栏） -------------------------------------------------------------- end

    public void cancelAlarm(Task task, TimeStartAction timeStartAction) {
        if (task == null || timeStartAction == null) return;
        PendingIntent intent = getAlarmPendingIntent(task.getId(), timeStartAction.getId());
        if (intent == null) return;
        AlarmManager manager = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        manager.cancel(intent);
        cancelCountdownNotification(task.getId(), timeStartAction.getId());
    }

    public void cancelAlarm() {
        AlarmManager manager = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        PendingIntent pendingIntent = getAlarmPendingIntent();
        if (pendingIntent != null) manager.cancel(pendingIntent);
    }

    // 倒计时进度通知 -------------------------------------------------------------------- start

    private static final String CHANNEL_COUNTDOWN = "countdown_progress";
    private final Map<String, Long> countdownTriggers = new HashMap<>();
    private final Map<String, Runnable> countdownCleanups = new HashMap<>();
    private final Handler countdownHandler = new Handler(Looper.getMainLooper());

    /** 排期倒计时成功后挂起一条常驻进度通知；用系统 chronometer 自行倒数，只发一次，不再每秒刷新 */
    public void showCountdownNotification(Task task, TimeStartAction action, long triggerAt) {
        if (task == null || action == null) return;
        String key = task.getId() + "/" + action.getId();
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_COUNTDOWN, getString(R.string.countdown_notification_channel), NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);

        // 清掉旧的兜底清理任务，再发一条带系统倒计时的通知（右侧自动显示剩余时间）
        Runnable old = countdownCleanups.remove(key);
        if (old != null) countdownHandler.removeCallbacks(old);
        countdownTriggers.put(key, triggerAt);
        int id = notificationId(key);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_COUNTDOWN)
                .setSmallIcon(R.drawable.icon_widgets)
                .setContentTitle(getString(R.string.countdown_notification_title, task.getTitle() == null ? getString(R.string.app_name) : task.getTitle()))
                .setUsesChronometer(true)
                .setWhen(triggerAt)
                .setChronometerCountDown(true)
                .setShowWhen(true)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        try {
            manager.notify(id, builder.build());
        } catch (SecurityException ignored) {
        }

        // 兜底：到点 3 秒后仍未被触发链取消（如触发失败），自行收掉，避免倒计时显示负值
        Runnable cleanup = new Runnable() {
            @Override
            public void run() {
                if (countdownTriggers.remove(key) != null) manager.cancel(id);
                countdownCleanups.remove(key);
            }
        };
        countdownCleanups.put(key, cleanup);
        countdownHandler.postDelayed(cleanup, Math.max(1000, triggerAt - System.currentTimeMillis() + 3000));
    }

    /** 取消倒计时进度通知（触发执行 / 手动取消排期 / 任务停止时调用） */
    public void cancelCountdownNotification(String taskId, String actionId) {
        if (taskId == null || actionId == null) return;
        String key = taskId + "/" + actionId;
        countdownTriggers.remove(key);
        Runnable cleanup = countdownCleanups.remove(key);
        if (cleanup != null) countdownHandler.removeCallbacks(cleanup);
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(notificationId(key));
    }

    private static int notificationId(String key) {
        return Objects.hashCode(key) & 0x7fffffff;
    }

    // 倒计时进度通知 -------------------------------------------------------------------- end

    public void addAlarm(Uri uri, long periodic) {
        if (uri == null) return;
        if (periodic <= 0) return;

        PendingIntent pendingIntent = getAlarmPendingIntent(uri);
        AlarmManager manager = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        long nextStartTime = System.currentTimeMillis() + periodic;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (manager.canScheduleExactAlarms()) {
                AlarmManager.AlarmClockInfo clockInfo = new AlarmManager.AlarmClockInfo(nextStartTime, null);
                manager.setAlarmClock(clockInfo, pendingIntent);
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextStartTime, pendingIntent);
            }
        } else {
            AlarmManager.AlarmClockInfo clockInfo = new AlarmManager.AlarmClockInfo(nextStartTime, null);
            manager.setAlarmClock(clockInfo, pendingIntent);
        }
    }

    public void addAlarm() {
        if (SettingSaver.TASK_AUTO_BACKUP.get() == 0) {
            cancelAlarm();
            return;
        }

        AlarmManager manager = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        PendingIntent pendingIntent = getAlarmPendingIntent();
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(System.currentTimeMillis());
        calendar.set(Calendar.HOUR_OF_DAY, 0);
        calendar.set(Calendar.MINUTE, 0);
        calendar.set(Calendar.SECOND, 0);
        calendar.set(Calendar.MILLISECOND, 0);
        calendar.add(Calendar.DAY_OF_MONTH, 1);

        long nextStartTime = calendar.getTimeInMillis();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (manager.canScheduleExactAlarms()) {
                AlarmManager.AlarmClockInfo clockInfo = new AlarmManager.AlarmClockInfo(nextStartTime, null);
                manager.setAlarmClock(clockInfo, pendingIntent);
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextStartTime, pendingIntent);
            }
        } else {
            AlarmManager.AlarmClockInfo clockInfo = new AlarmManager.AlarmClockInfo(nextStartTime, null);
            manager.setAlarmClock(clockInfo, pendingIntent);
        }
    }

    public void addAlarm(Task task, TimeStartAction timeStartAction) {
        if (task == null || timeStartAction == null) return;
        if (!timeStartAction.isEnable()) return;
        // 通知栏一键全局暂停时跳过排期（配置保留，恢复后由 resetAllAlarm 重排）
        if (SettingSaver.TIMERS_PAUSED.get()) return;
        if (!isEnabled()) return;
        if (!SettingSaver.PERMISSION_EXACT_ALARM.get()) return;

        PendingIntent pendingIntent = getAlarmPendingIntent(task.getId(), timeStartAction.getId());
        AlarmManager manager = (AlarmManager) getSystemService(Context.ALARM_SERVICE);

        long timeMillis = System.currentTimeMillis();
        // 统一调度：倒计时 / 多时间点 / 固定时间+间隔 都由 TimeStartAction 计算下一次触发时间
        long nextStartTime = timeStartAction.getNextStartTime(timeMillis, task);
        if (nextStartTime < 0) {
            cancelCountdownNotification(task.getId(), timeStartAction.getId());
            return;
        }

        // 倒计时模式：挂起进度通知，实时显示剩余时间
        if (timeStartAction.isCountdownMode() && timeStartAction.hasCountdown()) {
            showCountdownNotification(task, timeStartAction, nextStartTime);
        } else {
            cancelCountdownNotification(task.getId(), timeStartAction.getId());
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (manager.canScheduleExactAlarms()) {
                AlarmManager.AlarmClockInfo clockInfo = new AlarmManager.AlarmClockInfo(nextStartTime, null);
                manager.setAlarmClock(clockInfo, pendingIntent);
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextStartTime, pendingIntent);
            }
        } else {
            AlarmManager.AlarmClockInfo clockInfo = new AlarmManager.AlarmClockInfo(nextStartTime, null);
            manager.setAlarmClock(clockInfo, pendingIntent);
        }
        if (timeStartAction.isShowTimeLog()) {
            LogSaver.getInstance().addLog(task.getId(), new LogInfo(new NormalLog(getString(R.string.time_start_action_set_tips, AppUtil.formatDateTime(this, nextStartTime, false, true)))), true);
        }
    }

    public void replaceAlarm(Task task) {
        if (task == null) return;
        Task originTask = TaskSaver.getInstance().getOriginTask(task.getId());
        List<Action> actions = task.getActions(TimeStartAction.class);

        if (originTask != null) {
            originTask.getActions(TimeStartAction.class).forEach(startAction -> {
                TimeStartAction timeStartAction = (TimeStartAction) startAction;
                if (!timeStartAction.isEnable()) return;

                boolean isExist = false;
                for (Action action : actions) {
                    if (action.getId().equals(timeStartAction.getId())) {
                        isExist = true;
                        break;
                    }
                }
                if (!isExist) {
                    cancelAlarm(task, timeStartAction);
                }
            });
        }

        actions.forEach(startAction -> {
            TimeStartAction timeStartAction = (TimeStartAction) startAction;
            if (timeStartAction.isEnable()) {
                addAlarm(task, timeStartAction);
            } else {
                cancelAlarm(task, timeStartAction);
            }
        });
        rebuildTimerControl();
    }

    // 定时 ----------------------------------------------------------------------------- end

    // 广播 ----------------------------------------------------------------------------- start

    private final Map<String, BroadcastReceiver> broadcastReceivers = new HashMap<>();

    private void resetAllBroadcast() {
        cancelAllBroadcast();
        for (Task task : TaskSaver.getInstance().getTasks(BroadcastStartAction.class)) {
            replaceBroadcast(task);
        }
    }

    private void cancelAllBroadcast() {
        for (BroadcastReceiver receiver : broadcastReceivers.values()) {
            unregisterReceiver(receiver);
        }
        broadcastReceivers.clear();
    }

    public void cancelBroadcast(Task task, BroadcastStartAction broadcastStartAction) {
        if (task == null || broadcastStartAction == null) return;
        String key = task.getId() + broadcastStartAction.getId();
        BroadcastReceiver receiver = broadcastReceivers.get(key);
        if (receiver == null) return;
        unregisterReceiver(receiver);
        broadcastReceivers.remove(key);
    }

    public void addBroadcast(Task task, BroadcastStartAction broadcastStartAction) {
        if (task == null || broadcastStartAction == null) return;
        if (!broadcastStartAction.isEnable()) return;
        if (broadcastStartAction.getAction() == null || broadcastStartAction.getAction().isEmpty()) return;
        if (!isEnabled()) return;

        String key = task.getId() + broadcastStartAction.getId();
        BroadcastReceiver receiver = broadcastReceivers.get(key);
        if (receiver != null) return;
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (action == null) return;
                Uri uri = intent.getData();
                String data = "";
                if (uri != null) data = uri.toString();
                Map<String, String> extras = new HashMap<>();
                Bundle bundle = intent.getExtras();
                if (bundle != null) {
                    for (String name : bundle.keySet()) {
                        extras.put(name, bundle.getString(name));
                    }
                }
                TaskInfoSummary.getInstance().setBroadcastInfo(action, data, extras);
            }
        };
        broadcastReceivers.put(key, receiver);
        IntentFilter filter = new IntentFilter(broadcastStartAction.getAction());
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED);
    }

    public void replaceBroadcast(Task task) {
        if (task == null) return;
        Task originTask = TaskSaver.getInstance().getOriginTask(task.getId());
        List<Action> actions = task.getActions(BroadcastStartAction.class);

        if (originTask != null) {
            originTask.getActions(BroadcastStartAction.class).forEach(startAction -> {
                BroadcastStartAction broadcastStartAction = (BroadcastStartAction) startAction;
                if (!broadcastStartAction.isEnable()) return;

                boolean isExist = false;
                for (Action action : actions) {
                    if (action.getId().equals(broadcastStartAction.getId())) {
                        isExist = true;
                        break;
                    }
                }
                if (!isExist) {
                    cancelBroadcast(task, broadcastStartAction);
                }
            });
        }

        actions.forEach(startAction -> {
            BroadcastStartAction broadcastStartAction = (BroadcastStartAction) startAction;
            if (broadcastStartAction.isEnable()) {
                addBroadcast(task, broadcastStartAction);
            } else {
                cancelBroadcast(task, broadcastStartAction);
            }
        });
    }

    // 广播 ----------------------------------------------------------------------------- end

    // 语音触发 --------------------------------------------------------------------------- start

    private android.speech.SpeechRecognizer speechRecognizer;
    private boolean voiceListening = false;
    private boolean voicePermissionRequested = false;
    private int voiceClientErrorStreak = 0;
    private String voiceLanguageModel = android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM;
    // 系统全部识别服务轮换：默认服务被厂商限制（报客户端错误）时，逐个显式绑定其他识别服务尝试
    private final java.util.List<android.content.ComponentName> voiceServices = new java.util.ArrayList<>();
    private int voiceServiceIndex = 0;
    private boolean voiceServiceListLoaded = false;
    // 当前绑定的识别服务（用于权限不足时给出具体应用的修复指引）
    private android.content.ComponentName voiceCurrentService = null;
    // 一次监听会话里识别服务可能连发两条 onError（如先客户端错误再权限不足），
    // 每条都轮换会一次跳过两个服务（日志证实 5 个服务只轮到 3 个，目标服务永远轮不到），
    // 因此一轮会话只轮换一次
    private boolean voiceErrorHandledInSession = false;
    // 语言错误（错误码 11/12/13）时改为不指定语言，用识别服务默认语言
    private boolean voiceSendLanguage = true;
    private final android.os.Handler voiceHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Map<String, Long> voiceTriggerTimes = new HashMap<>();
    private static final long VOICE_TRIGGER_INTERVAL = 3000;
    private final Runnable voiceRestartRunnable = this::startVoiceListening;

    public boolean hasEnabledVoiceActions() {
        for (Task task : TaskSaver.getInstance().getTasks(top.bogey.touch_tool.bean.action.start.VoiceStartAction.class)) {
            for (Action action : task.getActions(top.bogey.touch_tool.bean.action.start.VoiceStartAction.class)) {
                if (action instanceof top.bogey.touch_tool.bean.action.start.VoiceStartAction voice && voice.isEnable()) return true;
            }
        }
        return false;
    }

    // 语音识别管理（_6l）：存在启用的语音触发卡时用系统 SpeechRecognizer 持续监听，
    // 识别结果命中关键词即运行对应任务；无启用卡时自动停止
    public void updateVoiceRecognizer() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            voiceHandler.post(this::updateVoiceRecognizer);
            return;
        }
        boolean need = isEnabled() && hasEnabledVoiceActions()
                && android.speech.SpeechRecognizer.isRecognitionAvailable(this);
        if (need && !voiceListening) {
            startVoiceListening();
        } else if (!need && voiceListening) {
            stopVoiceListening();
            // 前台麦克风服务一并停掉，避免无语音卡时长期占着麦克风前台身份
            try {
                stopService(new Intent(this, top.bogey.touch_tool.service.VoiceMicService.class));
            } catch (Exception ignored) {
            }
        }
    }

    private void startVoiceListening() {
        voiceHandler.removeCallbacks(voiceRestartRunnable);
        if (!isEnabled() || !hasEnabledVoiceActions()) {
            voiceListening = false;
            return;
        }
        // 麦克风权限：MIUI 等厂商的语音识别服务要求调用方持有 RECORD_AUDIO，
        // 缺权限时报 ERROR_INSUFFICIENT_PERMISSIONS（表现为监听静默失败、说啥都不触发）。
        // 首次缺失时拉起透明 PermissionActivity 申请，拒绝后不再反复弹
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            AppLog.add(AppLog.CATEGORY_ERROR, "Voice", "语音触发需要麦克风权限，正在申请（请在弹窗中允许）");
            if (!voicePermissionRequested) {
                voicePermissionRequested = true;
                try {
                    android.content.Intent permIntent = new android.content.Intent(this, top.bogey.touch_tool.ui.PermissionActivity.class);
                    permIntent.putExtra(top.bogey.touch_tool.ui.PermissionActivity.VOICE_PERMISSION, true);
                    permIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(permIntent);
                } catch (Exception e) {
                    Log.e("TAG", "launch voice permission failed", e);
                }
            }
            voiceListening = false;
            voiceHandler.postDelayed(voiceRestartRunnable, 5000);
            return;
        }
        try {
            // 每轮销毁重建识别器（_6l 防御）：部分厂商识别服务复用旧实例会报 ERROR_CLIENT，
            // 重建后附带全量诊断：识别服务来源 + 可用性 + 参数
            if (speechRecognizer != null) {
                try {
                    speechRecognizer.destroy();
                } catch (Exception ignored) {
                }
                speechRecognizer = null;
            }
            if (!voiceServiceListLoaded) {
                voiceServiceListLoaded = true;
                try {
                    java.util.List<android.content.pm.ResolveInfo> infos = getPackageManager().queryIntentServices(
                            new android.content.Intent("android.speech.RecognitionService"),
                            android.content.pm.PackageManager.GET_META_DATA);
                    for (android.content.pm.ResolveInfo info : infos) {
                        if (info == null || info.serviceInfo == null) continue;
                        voiceServices.add(new android.content.ComponentName(info.serviceInfo.packageName, info.serviceInfo.name));
                    }
                } catch (Exception e) {
                    Log.e("TAG", "query voice services failed", e);
                }
                if (voiceServices.isEmpty()) {
                    AppLog.add(AppLog.CATEGORY_ERROR, "Voice", "系统没有任何语音识别服务，语音触发不可用。可在应用商店安装「Google 语音识别」或讯飞语音+后重试");
                    voiceListening = false;
                    return;
                }
                StringBuilder names = new StringBuilder();
                for (android.content.ComponentName cn : voiceServices) names.append(cn.flattenToShortString()).append(" ");
                AppLog.add(AppLog.CATEGORY_ACTIVITY, "Voice", "系统识别服务：" + names);
            }
            if (voiceServices.isEmpty()) {
                voiceListening = false;
                return;
            }
            // 轮流显式绑定识别服务（默认服务被小爱独占/限制时，其他服务可能可用）
            android.content.ComponentName service = voiceServices.get(Math.abs(voiceServiceIndex) % voiceServices.size());
            voiceCurrentService = service;
            voiceErrorHandledInSession = false;
            speechRecognizer = android.speech.SpeechRecognizer.createSpeechRecognizer(this, service);
            speechRecognizer.setRecognitionListener(voiceListener);
            android.content.Intent intent = new android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, voiceLanguageModel);
            if (voiceSendLanguage) intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
            // 部分结果参数在小米/讯飞等识别服务上常引发 ERROR_CLIENT，默认关闭；
            // 命中判定改为等说完的最终结果（连续说话每句结束都会回调一次）
            speechRecognizer.startListening(intent);
            voiceListening = true;
            AppLog.add(AppLog.CATEGORY_ACTIVITY, "Voice", "语音监听已启动（服务=" + service.flattenToShortString()
                    + " 模型=" + (voiceLanguageModel == android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM ? "FREE_FORM" : "WEB_SEARCH") + "）");
        } catch (Exception e) {
            Log.e("TAG", "voice listening failed", e);
            AppLog.add(AppLog.CATEGORY_ERROR, "Voice", "语音监听启动失败：" + e.getMessage());
            voiceListening = false;
            voiceHandler.postDelayed(voiceRestartRunnable, 5000);
        }
    }

    public void onVoicePermissionResult(boolean granted) {
        voicePermissionRequested = false;
        if (granted) {
            AppLog.add(AppLog.CATEGORY_ACTIVITY, "Voice", "麦克风权限已授予，重新启动语音监听");
            updateVoiceRecognizer();
        } else {
            AppLog.add(AppLog.CATEGORY_ERROR, "Voice", "麦克风权限被拒绝，语音触发无法工作；请在系统设置-应用权限里授予麦克风");
        }
    }

    private void stopVoiceListening() {
        voiceHandler.removeCallbacks(voiceRestartRunnable);
        if (speechRecognizer != null) {
            try {
                speechRecognizer.stopListening();
                speechRecognizer.destroy();
            } catch (Exception ignored) {
            }
            speechRecognizer = null;
        }
        voiceListening = false;
    }

    private void processVoiceResults(android.os.Bundle bundle, boolean isFinal) {
        java.util.ArrayList<String> results = bundle.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION);
        if (results == null || results.isEmpty()) return;
        String text = results.get(0);
        if (text == null || text.isEmpty()) return;
        boolean matched = false;
        long now = System.currentTimeMillis();
        for (Task task : TaskSaver.getInstance().getTasks(top.bogey.touch_tool.bean.action.start.VoiceStartAction.class)) {
            for (Action action : task.getActions(top.bogey.touch_tool.bean.action.start.VoiceStartAction.class)) {
                if (!(action instanceof top.bogey.touch_tool.bean.action.start.VoiceStartAction voice)) continue;
                if (!voice.isEnable() || !voice.matchKeywords(text)) continue;
                // 部分结果会先于最终结果命中同一条指令，短时间内去重，避免同一句话触发两次
                Long last = voiceTriggerTimes.get(voice.getId());
                if (last != null && now - last < VOICE_TRIGGER_INTERVAL) continue;
                voiceTriggerTimes.put(voice.getId(), now);
                matched = true;
                TaskInfoSummary.getInstance().putVoiceText(voice.getId(), text);
                AppLog.add(AppLog.CATEGORY_ACTIVITY, "Voice", "语音命中：" + text);
                runTask(task, voice);
            }
        }
        if (!matched && isFinal) {
            AppLog.add(AppLog.CATEGORY_ACTIVITY, "Voice", "识别到「" + text + "」，未命中关键词");
        }
    }

    private final android.speech.RecognitionListener voiceListener = new android.speech.RecognitionListener() {
        @Override
        public void onError(int error) {
            // 识别服务出错（无语音输入超时等是常态），退避后重新监听
            String name = switch (error) {
                case android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "权限不足（需麦克风）";
                case android.speech.SpeechRecognizer.ERROR_AUDIO -> "录音错误（麦克风被占用？）";
                case android.speech.SpeechRecognizer.ERROR_CLIENT -> "客户端错误";
                case android.speech.SpeechRecognizer.ERROR_NETWORK -> "网络错误";
                case android.speech.SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "网络超时";
                case android.speech.SpeechRecognizer.ERROR_SERVER -> "服务器错误";
                case android.speech.SpeechRecognizer.ERROR_NO_MATCH -> "没有匹配结果";
                case android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别器忙";
                case android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "未听到语音（超时）";
                case 11 -> "服务不支持指定语言";
                case 12 -> "服务不支持该语言";
                case 13 -> "语言资源不可用";
                default -> "错误码 " + error;
            };
            // 识别服务自身缺麦克风权限（如小爱语音引擎/macrodroid 的服务未开麦克风）：
            // 这不是本应用缺权限，是服务归属的应用缺权限，给出具体修复指引
            if (error == android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS && voiceCurrentService != null) {
                String label = "";
                try {
                    label = getPackageManager().getApplicationLabel(
                            getPackageManager().getApplicationInfo(voiceCurrentService.getPackageName(), 0)).toString();
                } catch (Exception ignored) {
                }
                AppLog.add(AppLog.CATEGORY_ERROR, "Voice", "识别服务「" + (label.isEmpty() ? voiceCurrentService.getPackageName() : label)
                        + "」缺少麦克风权限：请到系统设置-应用管理找到该应用并授予麦克风权限");
            }
            long delay = 3000;
            // 语言类错误（错误码 11/12/13，API31）切换"不指定语言"模式，用识别服务默认语言
            if (error == 11 || error == 12 || error == 13) {
                if (voiceSendLanguage) {
                    voiceSendLanguage = false;
                    AppLog.add(AppLog.CATEGORY_ACTIVITY, "Voice", "该服务不支持指定语言，改为使用服务默认语言重试");
                }
            }
            // 一轮会话只轮换一次（见 voiceErrorHandledInSession 注释）；
            // 全部服务两轮都失败则退避拉长到 10 秒，减少无谓重试与日志刷屏
            if (!voiceErrorHandledInSession) {
                voiceErrorHandledInSession = true;
                voiceServiceIndex++;
                int rounds = Math.abs(voiceServiceIndex) / Math.max(voiceServices.size(), 1);
                if (rounds >= 1 && voiceLanguageModel == android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM) {
                    voiceLanguageModel = android.speech.RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH;
                    AppLog.add(AppLog.CATEGORY_ACTIVITY, "Voice", "全部服务轮换一轮仍失败，语言模型降级为 WEB_SEARCH 重试");
                }
                if (rounds >= 2) delay = 10000;
            }
            AppLog.add(AppLog.CATEGORY_ACTIVITY, "Voice", "识别结束：" + name + "，" + (delay / 1000) + " 秒后重新监听");
            voiceListening = false;
            voiceHandler.postDelayed(voiceRestartRunnable, delay);
        }

        @Override
        public void onResults(android.os.Bundle results) {
            processVoiceResults(results, true);
            voiceListening = false;
            voiceHandler.postDelayed(voiceRestartRunnable, 500);
        }

        @Override
        public void onPartialResults(android.os.Bundle partialResults) {
            processVoiceResults(partialResults, false);
        }

        @Override
        public void onReadyForSpeech(android.os.Bundle params) {
            voiceClientErrorStreak = 0;
            AppLog.add(AppLog.CATEGORY_ACTIVITY, "Voice", "正在听……");
        }

        @Override
        public void onBeginningOfSpeech() {
        }

        @Override
        public void onRmsChanged(float rmsdB) {
        }

        @Override
        public void onBufferReceived(byte[] buffer) {
        }

        @Override
        public void onEndOfSpeech() {
        }

        @Override
        public void onEvent(int eventType, android.os.Bundle params) {
        }
    };

    // 语音触发 --------------------------------------------------------------------------- end

    // 文件监听 -------------------------------------------------------------------------- start

    private final Map<String, FileObserver> fileObservers = new HashMap<>();

    private void resetAllFileObservers() {
        cancelAllFileObservers();
        for (Task task : TaskSaver.getInstance().getTasks(FileStartAction.class)) {
            replaceFileObserver(task);
        }
    }

    private void cancelAllFileObservers() {
        for (FileObserver observer : fileObservers.values()) {
            observer.stopWatching();
        }
        fileObservers.clear();
    }

    // Webhook 触发器：存在启用中的 WebhookStartAction 时保持 HTTP 服务运行，否则停止
    public void updateWebhookServer() {
        boolean need = false;
        for (Task task : TaskSaver.getInstance().getTasks(top.bogey.touch_tool.bean.action.start.WebhookStartAction.class)) {
            for (Action action : task.getActions(top.bogey.touch_tool.bean.action.start.WebhookStartAction.class)) {
                if (action instanceof top.bogey.touch_tool.bean.action.start.WebhookStartAction webhook && webhook.isEnable()) {
                    need = true;
                    break;
                }
            }
            if (need) break;
        }
        if (need && !top.bogey.touch_tool.service.webhook.WebhookServer.isRunning()) {
            top.bogey.touch_tool.service.webhook.WebhookServer.start();
        } else if (!need && top.bogey.touch_tool.service.webhook.WebhookServer.isRunning()) {
            top.bogey.touch_tool.service.webhook.WebhookServer.stop();
        }
    }

    // 云端触发器：存在启用中的 CloudStartAction 时保持巴法云长连接，否则停止
    public void updateCloudClient() {
        top.bogey.touch_tool.service.cloud.CloudClient.update();
    }

    public void cancelFileObserver(Task task, FileStartAction fileStartAction) {
        if (task == null || fileStartAction == null) return;
        String key = task.getId() + fileStartAction.getId();
        FileObserver observer = fileObservers.get(key);
        if (observer == null) return;
        observer.stopWatching();
        fileObservers.remove(key);
    }

    public void addFileObserver(Task task, FileStartAction fileStartAction) {
        if (task == null || fileStartAction == null) return;
        if (!fileStartAction.isEnable()) return;
        if (fileStartAction.getPath() == null || fileStartAction.getPath().isEmpty()) return;
        if (!isEnabled()) return;

        String key = task.getId() + fileStartAction.getId();
        if (fileObservers.containsKey(key)) return;

        String watchPath = fileStartAction.getPath();
        int mask = fileStartAction.getMask();
        FileObserver observer = new FileObserver(watchPath, mask) {
            @Override
            public void onEvent(int event, String path) {
                if (path == null) return;
                TaskInfoSummary.getInstance().setFileEventInfo(watchPath + "/" + path, FileStartAction.eventName(event));
            }
        };
        fileObservers.put(key, observer);
        observer.startWatching();
    }

    public void replaceFileObserver(Task task) {
        if (task == null) return;
        Task originTask = TaskSaver.getInstance().getOriginTask(task.getId());
        List<Action> actions = task.getActions(FileStartAction.class);

        if (originTask != null) {
            originTask.getActions(FileStartAction.class).forEach(startAction -> {
                FileStartAction fileStartAction = (FileStartAction) startAction;
                if (!fileStartAction.isEnable()) return;

                boolean isExist = false;
                for (Action action : actions) {
                    if (action.getId().equals(fileStartAction.getId())) {
                        isExist = true;
                        break;
                    }
                }
                if (!isExist) {
                    cancelFileObserver(task, fileStartAction);
                }
            });
        }

        actions.forEach(startAction -> {
            FileStartAction fileStartAction = (FileStartAction) startAction;
            if (fileStartAction.isEnable()) {
                addFileObserver(task, fileStartAction);
            } else {
                cancelFileObserver(task, fileStartAction);
            }
        });
    }

    // 文件监听 -------------------------------------------------------------------------- end

    // 地理围栏 -------------------------------------------------------------------------- start

    private LocationManager locationManager;
    private LocationListener geofenceListener;

    // 判断某类开始动作是否有启用中的实例
    private boolean hasEnabledActions(Class<? extends StartAction> clazz) {
        for (Task task : TaskSaver.getInstance().getTasks(clazz)) {
            for (Action action : task.getActions(clazz)) {
                StartAction startAction = (StartAction) action;
                if (startAction.isEnable()) return true;
            }
        }
        return false;
    }

    // 任务变化后重新评估是否需要注册位置监听
    public void updateGeofenceListener() {
        boolean need = hasEnabledActions(GeofenceStartAction.class);
        if (need && geofenceListener == null) {
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            if (locationManager == null) locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
            geofenceListener = new LocationListener() {
                @Override
                public void onLocationChanged(@NonNull Location location) {
                    taskInfoSummary.setLocationInfo(location.getLatitude(), location.getLongitude());
                }
            };
            try {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 30000, 50, geofenceListener, getMainLooper());
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 30000, 50, geofenceListener, getMainLooper());
            } catch (SecurityException | IllegalArgumentException e) {
                geofenceListener = null;
            }
        } else if (!need && geofenceListener != null) {
            locationManager.removeUpdates(geofenceListener);
            geofenceListener = null;
        }
    }

    // 地理围栏 -------------------------------------------------------------------------- end

    // 控件出现 -------------------------------------------------------------------------- start

    private boolean nodeAppearEnabled = false;
    private long lastNodeCheckTime = 0;
    private static final long NODE_CHECK_INTERVAL = 500;

    // 任务变化后重新评估是否需要在无障碍事件中做控件检查
    public void replaceNodeAppear(Task task) {
        nodeAppearEnabled = hasEnabledActions(NodeAppearStartAction.class);
    }

    // 检查当前界面是否出现匹配的控件，带节流
    private void checkNodeAppear(String packageName) {
        if (!nodeAppearEnabled) return;
        long now = System.currentTimeMillis();
        if (now - lastNodeCheckTime < NODE_CHECK_INTERVAL) return;
        lastNodeCheckTime = now;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        for (Task task : TaskSaver.getInstance().getTasks(NodeAppearStartAction.class)) {
            for (Action action : task.getActions(NodeAppearStartAction.class)) {
                NodeAppearStartAction startAction = (NodeAppearStartAction) action;
                if (!startAction.isEnable()) continue;
                String text = startAction.getText();
                if (text == null || text.isEmpty()) continue;
                String filterPackage = startAction.getPackageName();
                if (filterPackage != null && !filterPackage.isEmpty() && !filterPackage.equals(packageName)) continue;
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(text);
                if (nodes != null && !nodes.isEmpty()) {
                    taskInfoSummary.setNodeAppearInfo(packageName, text);
                }
            }
        }
    }

    // 控件出现 -------------------------------------------------------------------------- end

    // 剪贴板触发器 ------------------------------------------------------------------------ start

    private long lastClipboardCheckTime = 0;
    private static final long CLIPBOARD_CHECK_INTERVAL = 500;
    // 去重基线在 ClipboardWatchManager（监听回调/无障碍信号/任务写剪贴板三方共用）

    /**
     * 剪贴板监听 v3（移植 ClipDitto 配方）：系统剪贴板变化回调作为主信号
     * （HyperOS 可能不下发，由无障碍信号兜底），注册后不再需要秒级轮询。
     */
    private boolean clipboardPolling = false;

    /** 当前生效的监听模式：-1 未启动，0 标准，1 Shizuku 反射（用于检测模式切换重注册） */
    private int clipListenMode = -1;

    private final ClipboardManager.OnPrimaryClipChangedListener clipChangedListener =
            () -> ClipboardWatchManager.getInstance().onSystemClipChanged(this);

    public void updateClipboardWatcher() {
        boolean need = hasEnabledActions(ClipboardStartAction.class);
        int mode = top.bogey.touch_tool.bean.save.setting.SettingSaver.CLIP_LISTEN_MODE.get();
        boolean modeChanged = clipboardPolling && clipListenMode != mode;
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        if (need && (!clipboardPolling || modeChanged)) {
            if (clipboardPolling) { // 模式切换：先解除旧注册
                try {
                    clipboard.removePrimaryClipChangedListener(clipChangedListener);
                } catch (Throwable t) {
                    Log.e("TAG", "removePrimaryClipChangedListener: " + t.getMessage());
                }
                top.bogey.touch_tool.service.clipboard.ClipListenerShizuku.getInstance().unbind();
            }
            clipboardPolling = true;
            clipListenMode = mode;
            ClipboardWatchManager.getInstance().onWatchStarted();
            boolean shizuku = mode == 1;
            AppLog.add("Clip", "监听开启", shizuku
                    ? "Shizuku 反射监听 + 标准回调信号（读取走 shell 直读，不弹窗）"
                    : "剪贴板回调 + 无障碍信号（v3）");
            // 标准回调两种模式都注册：HyperOS 不给 shell 进程下发剪贴板变化通知
            // （反射监听注册成功也收不到回调），标准回调是可靠的信号源；
            // 反射监听模式下它只作信号，读取走 shell 直读（无焦点窗口、不闪烁）
            try {
                clipboard.addPrimaryClipChangedListener(clipChangedListener);
            } catch (Throwable t) {
                Log.e("TAG", "addPrimaryClipChangedListener: " + t.getMessage());
            }
            if (shizuku) {
                top.bogey.touch_tool.service.clipboard.ClipListenerShizuku.getInstance().ensureBound(this);
                // 预热 shell 直读专用实例：复制信号到来前就把 binder 连好，
                // 避免首条信号触发懒绑定而错过直读（连上后弹窗兜底也不需要了）
                new Thread(() -> {
                    try {
                        top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser
                                .getClipInstance().getClipboardText();
                    } catch (Throwable ignored) {
                    }
                }, "clip-warmup").start();
            }
        } else if (!need && clipboardPolling) {
            clipboardPolling = false;
            clipListenMode = -1;
            AppLog.add("Clip", "监听停止", "没有启用的剪贴板触发任务");
            ClipboardWatchManager.getInstance().stopAll();
            try {
                clipboard.removePrimaryClipChangedListener(clipChangedListener);
            } catch (Throwable t) {
                Log.e("TAG", "removePrimaryClipChangedListener: " + t.getMessage());
            }
            top.bogey.touch_tool.service.clipboard.ClipListenerShizuku.getInstance().unbind();
        }
    }

    // 任务写剪贴板时记录，避免「写剪贴板 → 剪贴板触发器」自触发
    public void markClipboardWrite(String content) {
        ClipboardWatchManager.getInstance().markWrite(content);
    }

    // App 主动写图片剪贴板（写回的 URI shell 读回路径不同，哈希去重失效）：抑制下一次回调防回环
    public void markClipboardSelfWrite() {
        ClipboardWatchManager.getInstance().ignoreNextSelfWrite();
    }

    // 传感器触发 ------------------------------------------------------------------------ start

    /** 有启用的传感器触发任务时注册监听，没有则注销（任务保存钩子调用） */
    public void updateSensorWatcher() {
        top.bogey.touch_tool.service.sensor.SensorWatchManager.getInstance()
                .setEnabled(top.bogey.touch_tool.service.sensor.SensorWatchManager.collectRequiredEvents(), this);
    }

    // 传感器触发 ------------------------------------------------------------------------ end

    // 剪贴板触发器 ------------------------------------------------------------------------ end

    // 通知栏按钮 ------------------------------------------------------------------------ start

    private static final String ACTION_NOTIFICATION_BUTTON = "top.bogey.touch_tool.NOTIFICATION_BUTTON";
    private static final String EXTRA_TASK_ID = "task_id";
    private static final String EXTRA_ACTION_ID = "action_id";
    private static final String CHANNEL_TASK_BUTTON = "task_button";
    private static final int NOTIFICATION_BUTTON_ID = 10001;

    private BroadcastReceiver notificationButtonReceiver;

    // 任务变化后重建任务按钮通知
    public void rebuildTaskButtons() {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;

        List<NotificationButtonStartAction> buttonActions = new ArrayList<>();
        List<String> taskIds = new ArrayList<>();
        for (Task task : TaskSaver.getInstance().getTasks(NotificationButtonStartAction.class)) {
            for (Action action : task.getActions(NotificationButtonStartAction.class)) {
                NotificationButtonStartAction buttonAction = (NotificationButtonStartAction) action;
                if (buttonAction.isEnable()) {
                    buttonActions.add(buttonAction);
                    taskIds.add(task.getId());
                }
            }
        }

        if (buttonActions.isEmpty()) {
            cancelTaskButtons();
            return;
        }

        if (notificationButtonReceiver == null) {
            notificationButtonReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String taskId = intent.getStringExtra(EXTRA_TASK_ID);
                    String actionId = intent.getStringExtra(EXTRA_ACTION_ID);
                    Task task = TaskSaver.getInstance().getTask(taskId);
                    if (task == null) return;
                    for (Action action : task.getActions(NotificationButtonStartAction.class)) {
                        if (action.getId().equals(actionId)) {
                            runTask(task, (NotificationButtonStartAction) action);
                            return;
                        }
                    }
                }
            };
            ContextCompat.registerReceiver(this, notificationButtonReceiver, new IntentFilter(ACTION_NOTIFICATION_BUTTON), ContextCompat.RECEIVER_EXPORTED);
        }

        NotificationChannel channel = new NotificationChannel(CHANNEL_TASK_BUTTON, getString(R.string.notification_button_start_action), NotificationManager.IMPORTANCE_LOW);
        manager.createNotificationChannel(channel);

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_TASK_BUTTON)
                .setSmallIcon(R.drawable.icon_widgets)
                .setContentTitle(getString(R.string.notification_button_start_title))
                .setOngoing(true);

        // 系统通知最多支持三个操作按钮
        int added = 0;
        for (int i = 0; i < buttonActions.size() && added < 3; i++) {
            NotificationButtonStartAction buttonAction = buttonActions.get(i);
            String title = buttonAction.getName();
            if (title == null || title.isEmpty()) title = getString(R.string.app_name);
            Intent intent = new Intent(ACTION_NOTIFICATION_BUTTON)
                    .putExtra(EXTRA_TASK_ID, taskIds.get(i))
                    .putExtra(EXTRA_ACTION_ID, buttonAction.getId());
            PendingIntent pendingIntent = PendingIntent.getBroadcast(this, buttonAction.getId().hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(0, title, pendingIntent);
            added++;
        }

        try {
            manager.notify(NOTIFICATION_BUTTON_ID, builder.build());
        } catch (SecurityException ignored) {
            // 未授予通知权限时静默失败
        }
    }

    private void cancelTaskButtons() {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(NOTIFICATION_BUTTON_ID);
        if (notificationButtonReceiver != null) {
            unregisterReceiver(notificationButtonReceiver);
            notificationButtonReceiver = null;
        }
    }

    // 通知栏按钮 ------------------------------------------------------------------------ end

    // 录屏 ----------------------------------------------------------------------------- start
    private BooleanResultCallback captureCallback;
    private ServiceConnection captureConnection = null;
    private CaptureService.CaptureBinder captureBinder = null;

    public boolean isCaptureEnabled() {
        if (isEnabled()) {
            return captureBinder != null;
        }
        return false;
    }

    public boolean startCapture(BooleanResultCallback callback) {
        if (captureBinder == null) {
            captureCallback = callback;
            Intent intent = new Intent(this, PermissionActivity.class);
            intent.putExtra(PermissionActivity.CAPTURE_PERMISSION, true);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            return true;
        } else {
            if (callback != null) callback.onResult(true);
            return false;
        }
    }

    public void stopCapture() {
        if (captureConnection != null) {
            try {
                unbindService(captureConnection);
                captureConnection = null;
                stopService(new Intent(this, CaptureService.class));
            } catch (Exception ignored) {
            }
        }
        captureBinder = null;
    }

    public void bindCapture(boolean result, Intent data) {
        if (result) {
            captureConnection = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder service) {
                    captureBinder = (CaptureService.CaptureBinder) service;
                    callCaptureCallback(true);
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    stopCapture();
                }
            };

            Intent intent = new Intent(this, CaptureService.class);
            intent.putExtra(CaptureService.DATA, data);
            if (!bindService(intent, captureConnection, Context.BIND_AUTO_CREATE)) callCaptureCallback(false);
        } else {
            callCaptureCallback(false);
        }
    }

    private void callCaptureCallback(boolean result) {
        if (captureCallback != null) {
            captureCallback.onResult(result);
            captureCallback = null;
        }
    }

    // 录屏 ----------------------------------------------------------------------------- end

    // 截图 ----------------------------------------------------------------------------- start

    // 截图缓存：强引用 + 两代延迟回收。原 SoftReference 会被 GC 随时清空、旧图立即 recycle 会导致
    // 其他线程正在匹配时位图失效（native 崩溃/偶发识别失败），现改为：替换时保留上一帧，再下一帧才回收
    private final Object screenShotLock = new Object();
    private Bitmap screenShotBitmap = null;
    private Bitmap staleScreenShot = null;

    // 帧缓存时间窗（性能优化 #3）：找图/找色/OCR 等"截屏→匹配→失败→延时→再截屏"链路里，
    // 100ms 内的同帧请求直接复用缓存，截屏次数近乎减半。时间戳在 replaceScreenShot 里更新。
    private static final long SCREEN_SHOT_CACHE_MS = 100L;
    private volatile long screenShotAt = 0L;

    private static long bitmapBytes(Bitmap b) {
        return (b == null || b.isRecycled()) ? 0 : (long) b.getRowBytes() * b.getHeight();
    }

    /** 内存诊断（_53）：无障碍/巡逻截图缓存明细。
     *  返回 {现役+上一代字节, 巡逻 4 代字节, eco 硬件缓存字节}。 */
    public long[] screenshotCacheStats() {
        long hist = 0;
        synchronized (screenShotLock) {
            for (Bitmap b : patrolHistory) {
                if (b != null && !b.isRecycled() && b != screenShotBitmap && b != staleScreenShot) {
                    hist += bitmapBytes(b);
                }
            }
        }
        long hw;
        synchronized (hwLock) {
            hw = bitmapBytes(hwCache);
        }
        long main;
        synchronized (screenShotLock) {
            main = bitmapBytes(screenShotBitmap) + bitmapBytes(staleScreenShot);
        }
        return new long[]{main, hist, hw};
    }

    private void replaceScreenShot(Bitmap bitmap) {
        if (bitmap == null) return;
        Bitmap recycle = null;
        synchronized (screenShotLock) {
            if (bitmap == screenShotBitmap) return;
            if (staleScreenShot != null && staleScreenShot != screenShotBitmap) recycle = staleScreenShot;
            staleScreenShot = screenShotBitmap;
            screenShotBitmap = bitmap;
        }
        screenShotAt = SystemClock.elapsedRealtime();
        // 回收两代前的位图，且在锁外执行。录屏通道的 Bitmap 交给 CaptureService 复用池；
        // 其它通道（无障碍/镜像/直采）仍按原逻辑 recycle。
        if (recycle != null && !recycle.isRecycled()) {
            if (!CaptureService.recycleOrReuse(recycle)
                    && !top.bogey.touch_tool.service.display.MainScreenMirror.recycleOrReuse(recycle)) {
                recycle.recycle();
            }
        }
    }

    private Bitmap getCachedScreenShot() {
        synchronized (screenShotLock) {
            return screenShotBitmap;
        }
    }

    public Bitmap getScreenShotByCapture() {
        // 2263：不再用 cachedBitmap 冒充本次录屏结果。断连、无帧、输入后等不到新帧一律返回 null，
        // 让智能模式/录屏模式自动落到隐藏直采/无障碍/其它通道，避免「拿旧图报成功」。
        // 同时去掉方法级 synchronized：大拷贝已移到 CaptureService.frameLock 之外，并发分支不排队。
        CaptureService.CaptureBinder binderSnapshot;
        synchronized (this) {
            binderSnapshot = captureBinder;
        }
        if (binderSnapshot == null) return null;
        Bitmap bitmap;
        try {
            bitmap = binderSnapshot.getScreenShot();
        } catch (Throwable t) {
            top.bogey.touch_tool.utils.AppLog.e("录屏", "取帧失败（可能已断连）", t);
            return null;
        }
        if (bitmap == null || bitmap.isRecycled()) return null;
        replaceScreenShot(bitmap);
        return bitmap;
    }

    /**
     * 2265：优先用主屏镜像的原始 Image 直接找色（不转 Bitmap）；镜像不可用才走普通截图。
     * 返回 null=没取到图；空列表=有图但没找到颜色。
     */
    public java.util.List<android.graphics.Rect> matchColorFromScreenRaw(int color, android.graphics.Rect area, int similarity) {
        java.util.List<android.graphics.Rect> raw =
                top.bogey.touch_tool.service.display.MainScreenMirror.matchColorRaw(color, area, similarity);
        if (raw != null) return raw;
        Bitmap bitmap = tryGetScreenShot();
        if (bitmap == null || bitmap.isRecycled()) return null;
        java.util.List<android.graphics.Rect> result =
                top.bogey.touch_tool.utils.DisplayUtil.matchColor(bitmap, color, area, similarity);
        return result != null ? result : new java.util.ArrayList<>();
    }

    // 不能递归调用，会锁死
    public Bitmap getScreenShotByAccessibility() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            CompletableFuture<Bitmap> future = new CompletableFuture<>();
            TakeScreenshotCallback callback = new TakeScreenshotCallback() {
                @Override
                public void onSuccess(@NonNull ScreenshotResult result) {
                    try (HardwareBuffer hardwareBuffer = result.getHardwareBuffer()) {
                        Bitmap bitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, result.getColorSpace());
                        if (bitmap != null) {
                            Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, true);
                            bitmap.recycle();
                            replaceScreenShot(copy);
                            future.complete(copy);
                        } else {
                            // 位图转换失败也要完成 future，否则调用方永久阻塞
                            future.complete(getCachedScreenShot());
                        }
                    } catch (Exception e) {
                        future.complete(getCachedScreenShot());
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    future.complete(getCachedScreenShot());
                }
            };

            try {
                takeScreenshot(0, ThreadUtil.getExecutorService(), callback);
            } catch (RejectedExecutionException e) {
                // 线程池已满，截图请求没有提交，直接退回缓存的截图
                Log.e("TAG", "getScreenShotByAccessibility: 线程池已满，截图未能提交", e);
                return getCachedScreenShot();
            }
            return future.join();
        } else {
            return getScreenShotByCapture();
        }
    }

    // ===== 无障碍1（预截巡逻版，模式 7）：后台预截填缓存，取图命中新鲜帧，等效 ~0ms =====

    private static android.os.Handler patrolHandler;
    private static boolean patrolScheduled = false;
    /** 当前巡逻间隔（自适应：有人取图 1s 全速，闲置 2s 省电，连续频控失败再退避）。 */
    public static volatile long patrolInterval = 1000L;
    private static final long PATROL_BASE_MS = 1000L;
    private static final long PATROL_IDLE_MS = 2000L;
    /** 闲置超过此时长进入 eco 巡逻：只存 hardware bitmap 零拷贝，取图时才转软位图。 */
    private static final long PATROL_ECO_MS = 10000L;
    /** eco 巡逻标志（诊断可见）。 */
    public static volatile boolean patrolEco = false;
    /** 连续被系统频控拒绝的次数（≥2 时巡逻间隔 ×1.5 退避，成功即清零）。 */
    public static volatile int patrolFailStreak = 0;
    /** 最近一次有人调 V1 取图的时间（判定巡逻全速/省电）。 */
    private static volatile long lastV1FetchAt = 0L;
    /** eco 巡逻缓存的 hardware bitmap（零拷贝，取图时才 GPU 读回转软件位图）。 */
    private static final Object hwLock = new Object();
    private static Bitmap hwCache;
    private static long hwCacheAt = 0L;
    /** 进行中的阻塞兜底截屏（单飞：并发取图合并到同一次系统调用，避免互撞频控）。 */
    private static volatile java.util.concurrent.CompletableFuture<Bitmap> v1Inflight;
    /** 巡逻缓存保留代数：4 代（replaceScreenShot 只留 2 代，1s 巡逻下取出的位图 ~2s 就被回收，
     *  长任务持有会崩），第 5 代才回收，给任务侧 ~4s 的安全持有窗。 */
    private static final java.util.ArrayDeque<Bitmap> patrolHistory = new java.util.ArrayDeque<>();
    /** 巡逻预截最近一次结果（诊断用）。 */
    public static volatile long lastPatrolAt = 0L;

    /** 巡逻路径的缓存替换：4 代保留池，防取图方持有期间被回收。 */
    private void patrolReplace(Bitmap bitmap) {
        if (bitmap == null) return;
        Bitmap recycle = null;
        synchronized (screenShotLock) {
            if (bitmap == screenShotBitmap) return;
            screenShotBitmap = bitmap;
            patrolHistory.addLast(bitmap);
            while (patrolHistory.size() > 4) {
                Bitmap old = patrolHistory.pollFirst();
                // 现役或两代槽（无障碍/录屏通道共用）里的不回收
                if (old != screenShotBitmap && old != staleScreenShot) recycle = old;
            }
        }
        screenShotAt = SystemClock.elapsedRealtime();
        if (recycle != null && !recycle.isRecycled()) recycle.recycle();
    }

    /** 后台异步预截：不阻塞、不抛错。eco（长时间无人取图）时只存 hardware bitmap 零拷贝。 */
    private void takeScreenshotAsync() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        try {
            takeScreenshot(0, ThreadUtil.getExecutorService(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(@NonNull ScreenshotResult result) {
                    patrolFailStreak = 0;
                    lastPatrolAt = SystemClock.elapsedRealtime();
                    try (HardwareBuffer hb = result.getHardwareBuffer()) {
                        Bitmap bitmap = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                        if (bitmap == null) return;
                        if (patrolEco) {
                            // eco：不拷贝 12.8MB 软位图，零拷贝保留 hardware bitmap，取图时才转换
                            Bitmap old;
                            synchronized (hwLock) {
                                old = hwCache;
                                hwCache = bitmap;
                                hwCacheAt = lastPatrolAt;
                            }
                            if (old != null && !old.isRecycled() && old != bitmap) old.recycle();
                        } else {
                            // mutable=false 比 true 拷贝快（无需可写分配），缓存位图只读使用
                            Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, false);
                            bitmap.recycle();
                            patrolReplace(copy);
                        }
                    } catch (Exception ignored) {
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    // 频控/失败：保留旧缓存，连续失败计数供巡逻退避
                    patrolFailStreak++;
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** 清理 eco 硬件缓存（退出 eco / 巡逻停机时）。 */
    private static void clearHwCache() {
        Bitmap old;
        synchronized (hwLock) {
            old = hwCache;
            hwCache = null;
        }
        if (old != null && !old.isRecycled()) old.recycle();
    }

    /** 把 eco hardware 缓存转成软位图并落缓存（GPU 读回 ~15-25ms），返回 null 表示无缓存。 */
    private Bitmap convertHwCache() {
        Bitmap hw;
        synchronized (hwLock) {
            hw = hwCache;
            hwCache = null;
        }
        if (hw == null || hw.isRecycled()) return null;
        try {
            Bitmap soft = hw.copy(Bitmap.Config.ARGB_8888, false);
            patrolReplace(soft);
            return soft;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (!hw.isRecycled()) hw.recycle();
        }
    }

    /** 主动启动巡逻（选模式 7 / 首次 V1 取图时调用，立即拍第一帧预热缓存）。 */
    public synchronized void startShotPatrol() {
        if (patrolHandler == null) {
            android.os.HandlerThread ht = new android.os.HandlerThread("shot-patrol");
            ht.start();
            patrolHandler = new android.os.Handler(ht.getLooper());
        }
        if (!patrolScheduled) {
            patrolScheduled = true;
            patrolHandler.post(new Runnable() {
                @Override
                public void run() {
                    // 模式切走后巡逻自动停（不占系统频控资源），顺带清缓存池
                    if (top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_MAIN_SHOT_MODE.get() != 7) {
                        patrolScheduled = false;
                        clearHwCache();
                        synchronized (screenShotLock) {
                            patrolHistory.clear(); // 只丢引用让 GC 兜底，不主动 recycle（可能仍被两代槽引用）
                        }
                        return;
                    }
                    takeScreenshotAsync();
                    // 自适应节拍：5 秒内有人取图 → 1s 全速；闲置 → 2s 省电；连续频控失败 → 再 ×1.5 退避；
                    // 闲置 >10s 进入 eco：每拍省掉 12.8MB 软拷贝，取图时才 GPU 读回
                    long sinceFetch = SystemClock.elapsedRealtime() - lastV1FetchAt;
                    boolean eco = sinceFetch > PATROL_ECO_MS;
                    patrolEco = eco;
                    if (!eco) clearHwCache();
                    long interval = sinceFetch < 5000L ? PATROL_BASE_MS : PATROL_IDLE_MS;
                    if (patrolFailStreak >= 2) {
                        interval = Math.min((long) (interval * 1.5), 2500L);
                    }
                    patrolInterval = interval;
                    if (patrolHandler != null) patrolHandler.postDelayed(this, interval);
                }
            });
        }
    }

    /**
     * 无障碍1（预截巡逻版）：巡逻预截填缓存，取图直接命中新鲜缓存（~0ms）；
     * 缓存缺失/过期（巡逻刚启动）时做一次带超时保护的阻塞截屏兜底。
     * 与旧 getScreenShotByAccessibility 的区别：① 巡逻预消频控（命中 ~0ms）；
     * ② 2.5s 超时保护（旧实现 join() 无超时，回调丢失会永久阻塞调用线程）；
     * ③ 4 代保留池（旧路径 2 代回收，巡逻下取出的位图 2s 后即被回收，长任务会崩）；
     * ④ 自适应巡逻（闲置省电 + 频控退避）。
     */
    public Bitmap getScreenShotByAccessibilityV1() {
        lastV1FetchAt = SystemClock.elapsedRealtime();
        startShotPatrol();
        Bitmap cached = getCachedScreenShot();
        // 新鲜阈值收紧（2246）：原 patrolInterval+700ms 最坏拿 2.7s 前的旧帧，截图滞后明显。
        // 现在最多容忍一个巡逻拍 + 200ms 余量；超龄直接走单飞阻塞截屏兜底（单飞已合并并发，不撞频控）
        long fresh = Math.min(patrolInterval, 1000L) + 200L;
        long now = SystemClock.elapsedRealtime();
        if (cached != null && !cached.isRecycled() && now - screenShotAt < fresh) {
            return cached;
        }
        // eco 硬缓存新鲜：GPU 读回转软位图（~15-25ms），免一次系统截屏调用
        synchronized (hwLock) {
            if (hwCache != null && !hwCache.isRecycled() && now - hwCacheAt < fresh) {
                Bitmap soft = convertHwCache();
                if (soft != null && !soft.isRecycled()) return soft;
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return getScreenShotByCapture();
        // 单飞：已有阻塞截屏在途就合并等待，避免并发请求互撞 1 秒频控
        java.util.concurrent.CompletableFuture<Bitmap> inflight = v1Inflight;
        final java.util.concurrent.CompletableFuture<Bitmap> f;
        if (inflight != null && !inflight.isDone()) {
            f = inflight;
        } else {
            f = new java.util.concurrent.CompletableFuture<>();
            v1Inflight = f;
            TakeScreenshotCallback callback = new TakeScreenshotCallback() {
                @Override
                public void onSuccess(@NonNull ScreenshotResult result) {
                    patrolFailStreak = 0;
                    try (HardwareBuffer hb = result.getHardwareBuffer()) {
                        Bitmap bitmap = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                        if (bitmap != null) {
                            Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, false);
                            bitmap.recycle();
                            patrolReplace(copy);
                            lastPatrolAt = SystemClock.elapsedRealtime();
                            f.complete(copy);
                        } else {
                            f.complete(getCachedScreenShot());
                        }
                    } catch (Exception e) {
                        f.complete(getCachedScreenShot());
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    patrolFailStreak++;
                    f.complete(getCachedScreenShot());
                }
            };
            try {
                takeScreenshot(0, ThreadUtil.getExecutorService(), callback);
            } catch (RejectedExecutionException e) {
                v1Inflight = null;
                return getCachedScreenShot();
            }
            // 超时保护：到点未回调则以缓存完成（complete 对已完成 future 是 no-op）
            android.os.Handler h = patrolHandler;
            if (h != null) {
                h.postDelayed(() -> f.complete(getCachedScreenShot()), 2500L);
            }
        }
        Bitmap result = f.join();
        if (v1Inflight == f) v1Inflight = null;
        return result;
    }

    public Bitmap tryGetScreenShot() {
        // 截图跟随任务目标屏：副屏画面取镜像会话的最近一帧。
        // 设置了目标屏就不再回退主屏——拿主屏画面做图像匹配会匹配到相似内容并错误点击，
        // 宁可让动作明确失败（日志可查），也不悄悄用错屏的画面
        int shotDisplay = clearStaleTargetDisplay();
        if (shotDisplay > 0) {
            Bitmap mirrored = ShizukuVirtualDisplayManager.getLatestFrame(shotDisplay);
            if (mirrored == null) {
                // 会话冷启动兜底：进程刚重启/刚设目标屏时镜像首帧需要几百毫秒就绪。
                // 此前直接返回 null，识图卡第一轮全部截图失败、各自白烧一轮 200ms 重试。
                // 这里做有限等待（最多 300ms），就绪即返，超时仍按"无镜像帧"失败，
                // 不改变"宁可明确失败也不用错屏"的语义
                long deadline = android.os.SystemClock.elapsedRealtime() + 300;
                while (mirrored == null && android.os.SystemClock.elapsedRealtime() < deadline) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                    mirrored = ShizukuVirtualDisplayManager.getLatestFrame(shotDisplay);
                }
            }
            if (mirrored != null) return mirrored;
            top.bogey.touch_tool.utils.AppLog.add("截图", "目标副屏", "displayId=" + shotDisplay + " 无镜像帧，图像识别失败；请确认副屏存在且已启动应用");
            return null;
        }
        return tryGetMainScreenShot();
    }

    /** 主屏截图模式 8：隐藏 captureDisplay 按需直采（失败回退现有 shell raw 截屏）。 */
    public static final int SHOT_MODE_HIDDEN_CAPTURE = 8;
    /** 最近一次成功取图的实际来源（诊断用）：主屏镜像/隐藏直采/无障碍截屏/shell 截屏/录屏。 */
    public static String lastShotSource = "";
    /** 帧龄（ms，2248 埋点）：本次任务取到的画面从合成/解码到取出的真实延迟，-1=未知。    识别数值滞后时看运行日志里这一行即可分清是取图旧帧还是任务循环慢。 */
    public static volatile long lastShotFrameAgeMs = -1L;

    /** 任务取图统一出口：耗时进 ShotPerf 诊断卡，帧龄写运行日志——识别滞后时直接看日志定位旧帧来源。 */
    private void logShotOk(String channel, long ms) {
        top.bogey.touch_tool.utils.ShotPerf.ok(channel, ms);
        top.bogey.touch_tool.utils.AppLog.add("取图", channel,
                "帧龄 " + lastShotFrameAgeMs + "ms｜耗时 " + ms + "ms");
    }

    /** 帧流未命中时的原因快照（诊断用），成功命中则清空。 */
    public static volatile String lastShotFallback = "";

    /** 主屏截图：按 VD_MAIN_SHOT_MODE 取图（旧存量 5/6 归位智能；8=隐藏 captureDisplay 直采）。 */
    public Bitmap tryGetMainScreenShot() {
        int mode = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_MAIN_SHOT_MODE.get();
        if (mode == 5 || mode == 6) mode = 0;
        // 模式 3~8 单选通道：只用指定来源，失败不回退（模式 8 直采失败按需求回退 shell raw）
        if (mode >= 3) {
            switch (mode) {
                case 3: { // 仅主屏镜像
                    long t0 = SystemClock.elapsedRealtime();
                    String err = top.bogey.touch_tool.service.display.MainScreenMirror.start();
                    if (err == null) {
                        Bitmap mirrored = top.bogey.touch_tool.service.display.MainScreenMirror.getLatestMainFrame();
                        if (mirrored != null && !mirrored.isRecycled()) {
                            boolean timedOut = top.bogey.touch_tool.service.display.MainScreenMirror.lastFetchWaitTimedOut;
                            logShotOk("主屏镜像", SystemClock.elapsedRealtime() - t0);
                            lastShotSource = timedOut ? "主屏镜像(等新帧超时)" : "主屏镜像";
                            lastShotFrameAgeMs = top.bogey.touch_tool.service.display.MainScreenMirror.lastFrameLatencyMs;
                            lastShotFallback = timedOut ? "输入后等新帧超时，返回镜像当前最新帧" : "";
                            return mirrored;
                        }
                    } else {
                        top.bogey.touch_tool.service.display.MainScreenMirror.banForSession();
                    }
                    top.bogey.touch_tool.utils.ShotPerf.fail("主屏镜像");
                    lastShotFallback = "镜像单选未命中（" + (err == null ? "无帧" : err) + "）";
                    return null;
                }
                case 4: { // 仅 H.264 帧流
                    long t0 = SystemClock.elapsedRealtime();
                    String h264Err = top.bogey.touch_tool.service.display.ShellFrameStream.start();
                    if (h264Err == null) {
                        Bitmap streamed = top.bogey.touch_tool.service.display.ShellFrameStream.getLatestMainFrame();
                        if (streamed != null && !streamed.isRecycled()) {
                            logShotOk("H.264帧流", SystemClock.elapsedRealtime() - t0);
                            lastShotSource = "H.264帧流";
                            lastShotFrameAgeMs = top.bogey.touch_tool.service.display.ShellFrameStream.lastChainLatencyMs;
                            lastShotFallback = "";
                            return streamed;
                        }
                        top.bogey.touch_tool.utils.ShotPerf.fail("H.264帧流");
                        lastShotFallback = "帧流单选未命中（" + top.bogey.touch_tool.service.display.ShellFrameStream.diagSnapshot() + "）";
                    } else {
                        top.bogey.touch_tool.utils.ShotPerf.fail("H.264帧流");
                        lastShotFallback = "帧流单选启动失败（" + h264Err + "）";
                    }
                    return null;
                }
                case SHOT_MODE_HIDDEN_CAPTURE: { // 仅隐藏 captureDisplay 直采；失败按需求回退现有 shell raw
                    long td = SystemClock.elapsedRealtime();
                    Bitmap direct = top.bogey.touch_tool.service.display.HiddenDisplayCapture.capture();
                    if (direct != null && !direct.isRecycled()) {
                        logShotOk("隐藏直采", SystemClock.elapsedRealtime() - td);
                        lastShotSource = "隐藏直采";
                        lastShotFrameAgeMs = top.bogey.touch_tool.service.display.HiddenDisplayCapture.lastCostMs;
                        lastShotFallback = "";
                        return direct;
                    }
                    String directErr = top.bogey.touch_tool.service.display.HiddenDisplayCapture.lastError;
                    top.bogey.touch_tool.utils.ShotPerf.fail("隐藏直采");
                    long ts = SystemClock.elapsedRealtime();
                    Bitmap raw = getScreenShotByShellCap();
                    if (raw != null && !raw.isRecycled()) {
                        logShotOk("隐藏直采→shell raw", SystemClock.elapsedRealtime() - ts);
                        lastShotSource = "shell 截屏(直采回退)";
                        lastShotFrameAgeMs = 0L;
                        lastShotFallback = "隐藏直采失败：" + directErr;
                        return raw;
                    }
                    top.bogey.touch_tool.utils.ShotPerf.fail("shell 截屏(直采回退)");
                    lastShotSource = "";
                    lastShotFallback = "隐藏直采失败：" + directErr + "；shell raw 回退也失败";
                    return null;
                }
                case 7: { // 仅无障碍1（预截巡逻版）：后台每秒预截，取图命中新鲜缓存 ~0ms
                    long t0 = SystemClock.elapsedRealtime();
                    Bitmap shot = getScreenShotByAccessibilityV1();
                    if (shot != null && !shot.isRecycled()) {
                        logShotOk("无障碍1", SystemClock.elapsedRealtime() - t0);
                        lastShotSource = "无障碍1";
                        lastShotFrameAgeMs = SystemClock.elapsedRealtime() - screenShotAt;
                        lastShotFallback = "";
                    } else {
                        top.bogey.touch_tool.utils.ShotPerf.fail("无障碍1");
                        lastShotFallback = "无障碍1单选未命中（无缓存且系统截屏失败）";
                    }
                    return shot;
                }
                default:
                    break;
            }
        }
        // 模式 0 智能：无障碍截屏最快（实测 ~70ms），优先；触发系统 1 秒频控时
        // 回退 shell screencap（无频控，可连续调用）；最后才是录屏
        if (mode == 0) {
            // 镜像帧流最优先（DisplayManager 通道，毫秒级）；建屏失败/无帧看门狗会
            // 自动停机回退，不影响后续来源
            long t0 = SystemClock.elapsedRealtime();
            Bitmap mirrorStaleFallback = null;
            if (!top.bogey.touch_tool.utils.ShotPerf.circuitOpen("主屏镜像", 2, 30000L)
                    && !top.bogey.touch_tool.utils.ShotPerf.circuitOpen("主屏镜像(等新帧超时)", 2, 30000L)) {
                String err = top.bogey.touch_tool.service.display.MainScreenMirror.start();
                if (err == null) {
                    Bitmap mirrored = top.bogey.touch_tool.service.display.MainScreenMirror.getLatestMainFrame();
                    if (mirrored != null && !mirrored.isRecycled()) {
                        if (!top.bogey.touch_tool.service.display.MainScreenMirror.lastFetchWaitTimedOut) {
                            logShotOk("主屏镜像", SystemClock.elapsedRealtime() - t0);
                            lastShotSource = "主屏镜像";
                            lastShotFrameAgeMs = top.bogey.touch_tool.service.display.MainScreenMirror.lastFrameLatencyMs;
                            lastShotFallback = "";
                            return mirrored;
                        }
                        // 输入动作后的新帧栅栏超时：镜像可能被 ROM 停帧或是旧画面。先尝试隐藏直采拿当前帧；
                        // 直采也失败时仍把镜像 latest 作为旧行为兜底，不降低原有可用性。
                        mirrorStaleFallback = mirrored;
                        lastShotFallback = "主屏镜像输入后等新帧超时";
                        top.bogey.touch_tool.utils.ShotPerf.fail("主屏镜像(等新帧超时)");
                    } else {
                        lastShotFallback = "主屏镜像暂无帧";
                        top.bogey.touch_tool.utils.ShotPerf.fail("主屏镜像");
                    }
                } else {
                    // 建屏失败（ROM 拒绝 shell 虚拟屏）：本会话不再反复尝试
                    top.bogey.touch_tool.service.display.MainScreenMirror.banForSession();
                    lastShotFallback = "主屏镜像不可用：" + err;
                    top.bogey.touch_tool.utils.ShotPerf.fail("主屏镜像");
                }
            } else {
                lastShotFallback = "主屏镜像熔断中（连续失败/等新帧超时）";
            }
            // 隐藏 captureDisplay 直采（按需当前帧）：镜像失败/新帧超时后的紧邻兜底。
            // 连续失败 >=3 次则智能模式本会话不再白试；显式模式 8 仍可单独重测。
            if (!top.bogey.touch_tool.service.display.HiddenDisplayCapture.isSmartDisabled()
                    && !top.bogey.touch_tool.utils.ShotPerf.circuitOpen("隐藏直采", 2, 20000L)) {
                long tDirect = SystemClock.elapsedRealtime();
                Bitmap direct = top.bogey.touch_tool.service.display.HiddenDisplayCapture.capture();
                if (direct != null && !direct.isRecycled()) {
                    logShotOk("隐藏直采", SystemClock.elapsedRealtime() - tDirect);
                    lastShotSource = "隐藏直采";
                    lastShotFrameAgeMs = top.bogey.touch_tool.service.display.HiddenDisplayCapture.lastCostMs;
                    lastShotFallback = "";
                    return direct;
                }
                top.bogey.touch_tool.utils.ShotPerf.fail("隐藏直采");
                String dErr = top.bogey.touch_tool.service.display.HiddenDisplayCapture.lastError;
                lastShotFallback = dErr == null || dErr.isEmpty() ? lastShotFallback : dErr;
            }
            if (mirrorStaleFallback != null) {
                logShotOk("主屏镜像(等新帧超时回退)", SystemClock.elapsedRealtime() - t0);
                lastShotSource = "主屏镜像(等新帧超时)";
                lastShotFrameAgeMs = top.bogey.touch_tool.service.display.MainScreenMirror.lastFrameLatencyMs;
                return mirrorStaleFallback;
            }
            // H.264 帧流（screenrecord 通道，MIUI 未封）：常驻流硬件解码，取最新帧
            t0 = SystemClock.elapsedRealtime();
            if (!top.bogey.touch_tool.utils.ShotPerf.circuitOpen("H.264帧流", 2, 30000L)) {
                String h264Err = top.bogey.touch_tool.service.display.ShellFrameStream.start();
                if (h264Err == null) {
                    Bitmap streamed = top.bogey.touch_tool.service.display.ShellFrameStream.getLatestMainFrame();
                    if (streamed != null && !streamed.isRecycled()) {
                        logShotOk("H.264帧流", SystemClock.elapsedRealtime() - t0);
                        lastShotSource = "H.264帧流";
                        lastShotFrameAgeMs = top.bogey.touch_tool.service.display.ShellFrameStream.lastChainLatencyMs;
                        lastShotFallback = "";
                        return streamed;
                    }
                    top.bogey.touch_tool.utils.ShotPerf.fail("H.264帧流");
                    // 没取到：把帧流的实时状态留给诊断（分清是刚启动/重启中/真无帧）
                    lastShotFallback = "帧流未命中（" + top.bogey.touch_tool.service.display.ShellFrameStream.diagSnapshot() + "）";
                } else {
                    top.bogey.touch_tool.utils.ShotPerf.fail("H.264帧流");
                    lastShotFallback = "帧流启动失败（" + h264Err + "）";
                }
            } else {
                lastShotFallback = "H.264帧流熔断中（连续失败）";
            }
            long t1 = SystemClock.elapsedRealtime();
            Bitmap shot = null;
            // screenShotAt >= t1-100ms 说明是本次新截（或 100ms 内缓存），可直接用；
            // 更旧的图说明无障碍被 1 秒频控挡了（返回旧缓存），换 screencap 兜底
            if (!top.bogey.touch_tool.utils.ShotPerf.circuitOpen("无障碍截屏", 2, 15000L)) {
                shot = getScreenShotByAccessibility();
                if (shot != null && !shot.isRecycled() && screenShotAt >= t1 - SCREEN_SHOT_CACHE_MS) {
                    logShotOk("无障碍截屏", SystemClock.elapsedRealtime() - t1);
                    lastShotSource = "无障碍截屏";
                    lastShotFrameAgeMs = 0L;
                    return shot;
                }
                top.bogey.touch_tool.utils.ShotPerf.fail("无障碍截屏");
            } else {
                lastShotFallback = "无障碍截屏熔断中（连续失败）";
            }
            shot = getScreenShotByShellCap();
            if (shot != null) {
                logShotOk("shell 截屏", SystemClock.elapsedRealtime() - t1);
                lastShotSource = "shell 截屏";
                lastShotFrameAgeMs = 0L;
                return shot;
            }
            top.bogey.touch_tool.utils.ShotPerf.fail("shell 截屏");
        }
        // 模式 0/1 均可走录屏；模式 2 只用无障碍截屏
        if (mode != 2) {
            boolean captureEnabled = isCaptureEnabled();
            if (captureEnabled && !top.bogey.touch_tool.utils.ShotPerf.circuitOpen("录屏", 2, 15000L)) {
                long t0 = SystemClock.elapsedRealtime();
                Bitmap cap = getScreenShotByCapture();
                if (cap != null && !cap.isRecycled()) {
                    logShotOk("录屏", SystemClock.elapsedRealtime() - t0);
                    lastShotSource = "录屏";
                    lastShotFrameAgeMs = top.bogey.touch_tool.service.capture.CaptureService.lastFrameLatencyMs;
                    lastShotFallback = "";
                    return cap;
                }
                top.bogey.touch_tool.utils.ShotPerf.fail("录屏");
                lastShotFallback = "录屏取图失败/输入后无新帧（" + top.bogey.touch_tool.service.capture.CaptureService.diagSnapshot() + "）";
                // 已授权但本次没有可用的新录屏帧：不重复弹授权，直接走下面的无障碍兜底。
            } else if (captureEnabled) {
                lastShotFallback = "录屏熔断中（连续失败）";
            }
            // 录屏模式未授权：补弹一次授权（下次取图生效），本次先回退无障碍截屏
            if (!captureEnabled && mode == 1) {
                startCapture(result -> {
                    if (!result) top.bogey.touch_tool.utils.AppLog.add("截图", "录屏授权", "用户拒绝，已回退无障碍截屏");
                });
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lastShotSource = "无障碍截屏";
                lastShotFrameAgeMs = 0L;
            return getScreenShotByAccessibility();
        }

        return null;
    }

    /**
     * shell 截屏：优先 screencap 原始帧直读（Shizuku.newProcess，~150-300ms，
     * 参考「屏译」实现）；raw 通道不可用时回退 PNG 落盘 + base64 分块（300-700ms）。
     * 无弹窗、无频控、可连续调用，适合连续轮询场景。
     */
    public static boolean lastShellCapWasRaw = false;

    public Bitmap getScreenShotByShellCap() {
        // 快路径：raw 帧直读
        try {
            Bitmap raw = top.bogey.touch_tool.utils.ShellScreencap.capture();
            if (raw != null && !raw.isRecycled()) {
                lastShellCapWasRaw = true;
                replaceScreenShot(raw);
                return raw;
            }
            lastShellCapWasRaw = false;
        } catch (Throwable ignored) {
        }
        // 慢路径：PNG + base64 分块
        return getScreenShotByShellCapPng();
    }

    private Bitmap getScreenShotByShellCapPng() {
        // 权限通道可在运行中被切换，instanceof 与强转必须用同一次 getInstance() 快照
        top.bogey.touch_tool.service.super_user.ISuperUser suCheck = SuperUser.getInstance();
        if (!(suCheck instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser)) {
            return null;
        }
        top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser su =
                (top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser) suCheck;
        String file = "/data/local/tmp/.ttx_shot.png";
        try {
            top.bogey.touch_tool.service.super_user.CmdResult r =
                    su.runCommand("screencap -p " + file + " && wc -c < " + file);
            if (r == null || !r.getResult()) return null;
            long size = 0;
            try {
                size = Long.parseLong(r.getOutput().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
            if (size <= 0 || size > 64L * 1024 * 1024) return null;

            StringBuilder b64 = new StringBuilder((int) ((size + 3) / 3 * 4) + 16);
            long chunk = 400_000L;
            for (long off = 0; off < size; off += chunk) {
                top.bogey.touch_tool.service.super_user.CmdResult part = su.runCommand(
                        "tail -c +" + (off + 1) + " " + file + " | head -c " + chunk + " | base64 -w 0");
                if (part == null || !part.getResult()) {
                    su.runCommand("rm -f " + file);
                    return null;
                }
                b64.append(part.getOutput().trim());
            }
            su.runCommand("rm -f " + file);

            byte[] data = android.util.Base64.decode(b64.toString(), android.util.Base64.DEFAULT);
            Bitmap bitmap = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length);
            if (bitmap != null) replaceScreenShot(bitmap);
            return bitmap;
        } catch (Throwable throwable) {
            su.runCommand("rm -f " + file);
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return null;
        }
    }

    /**
     * 编辑器取图专用：在蓝图里选模板/框区域/取色时用。
     * 目标屏有镜像帧就用镜像帧（模板直接从副屏画面上框选，来源正确）；
     * 没有就回退主屏截图——此时用户正站在主屏上编辑任务，
     * 再严格下去浮窗里连画面都没有，模板根本选不了。
     * 任务运行时仍走 tryGetScreenShot 的严格策略，两者互不影响。
     */
    public Bitmap tryGetScreenShotForEdit() {
        int shotDisplay = clearStaleTargetDisplay();
        if (shotDisplay > 0) {
            Bitmap mirrored = ShizukuVirtualDisplayManager.getLatestFrame(shotDisplay);
            if (mirrored != null) return mirrored;
        }
        Bitmap shot = tryGetMainScreenShot();
        if (shot != null && !shot.isRecycled()) return shot;
        // 编辑器兜底：主屏截图按设置的单选模式可能失败不回退（模式 3~8），
        // 但选图浮窗没画面用户就完全选不了图（全屏透明空窗）——编辑场景
        // 不受"单选便于对比测试"约束，继续把可用通道试完
        Bitmap cache = getScreenShotByAccessibility();
        if (cache != null && !cache.isRecycled()) return cache;
        return getScreenShotByShellCap();
    }

    /**
     * 目标屏残留守卫：TARGET_DISPLAY_ID 是持久化设置，任务进程被杀、副屏提前关闭
     * 等异常路径下全局目标屏仍指向已不存在的会话——之后所有识别/编辑都会被这条
     * 死引用带偏（选图空白、识图失败）。读之前先校验会话存活，失效即归零回主屏。
     */
    private int clearStaleTargetDisplay() {
        int display = SettingSaver.TARGET_DISPLAY_ID.get();
        if (display > 0 && ShizukuVirtualDisplayManager.getSession(display) == null) {
            SettingSaver.TARGET_DISPLAY_ID.set(0);
            top.bogey.touch_tool.utils.AppLog.add("截图", "目标屏失效", "displayId=" + display + " 会话已不存在，自动切回主屏");
            display = 0;
        }
        return display;
    }

    // 截图 ----------------------------------------------------------------------------- end

    // 按键 ----------------------------------------------------------------------------- start
    private Handler handler;

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (!SettingSaver.TASK_VOLUME_KEY_STOP.get()) return super.onKeyEvent(event);
        if (handler == null) handler = new Handler(Looper.getMainLooper());

        if (event != null && event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                handler.postDelayed(() -> {
                    Toast.makeText(this, isEnabled() ? R.string.app_setting_disable : R.string.app_setting_enabled, Toast.LENGTH_SHORT).show();
                    setEnabled(!isEnabled());
                }, 2000);
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                handler.removeCallbacksAndMessages(null);
                if (isEnabled()) stopAllTask();
            }
        }
        return super.onKeyEvent(event);
    }
    // 按键 ----------------------------------------------------------------------------- end

    // 手势 ----------------------------------------------------------------------------- start
    public void runGesture(int x, int y, int time, BooleanResultCallback callback) {
        if (x >= 0 && y >= 0 && time > 0) {
            Path path = new Path();
            path.moveTo(x, y);
            runGesture(Collections.singleton(new GestureDescription.StrokeDescription(path, 0, time)), callback);
            return;
        }
        if (callback != null) callback.onResult(false);
    }

    public void runGesture(Set<GestureDescription.StrokeDescription> strokeDescriptions, BooleanResultCallback callback) {
        if (strokeDescriptions == null || strokeDescriptions.isEmpty()) {
            if (callback != null) callback.onResult(false);
            return;
        }

        GestureDescription.Builder builder = new GestureDescription.Builder();
        for (GestureDescription.StrokeDescription strokeDescription : strokeDescriptions) {
            builder.addStroke(strokeDescription);
        }
        // 2292：恢复原版 TouchTool 的手势注入（用户 A/B 对照）——移除目标副屏
        // displayId 指定与快速失败，主屏手势与原版行为完全一致
        // 输入动作前设“等新帧”栅栏：下一次识别取图必须拿到这张手势之后发布的新快照。
        top.bogey.touch_tool.service.display.MainScreenMirror.armInputBarrier();
        dispatchGesture(builder.build(), new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                super.onCompleted(gestureDescription);
                if (callback != null) callback.onResult(true);
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                super.onCancelled(gestureDescription);
                // 手势被系统静默取消（2289）：MIUI 未授予「模拟点击」权限时典型表现，
                // 不写日志用户完全无感知，只看到"执行手势没反应"
                top.bogey.touch_tool.utils.AppLog.add("手势", "无障碍手势被系统取消",
                        "常见原因：未授予模拟点击权限（MIUI/澎湃：开发者选项 → USB 调试（安全设置）），"
                                + "或系统拦截了无障碍注入（锁屏/安全界面）");
                if (callback != null) callback.onResult(false);
            }
        }, null);
    }

    public void runGesture(List<Set<GestureDescription.StrokeDescription>> strokeDescriptions, BooleanResultCallback callback) {
        if (strokeDescriptions == null || strokeDescriptions.isEmpty()) {
            if (callback != null) callback.onResult(false);
            return;
        }

        GestureHandler gestureHandler = new GestureHandler(strokeDescriptions, callback);
        gestureHandler.dispatchGesture();
    }

    private class GestureHandler {
        private final List<Set<GestureDescription.StrokeDescription>> strokeList;
        private final BooleanResultCallback callback;
        private final int totalSegments;
        private int completedSegments = 0;

        public GestureHandler(List<Set<GestureDescription.StrokeDescription>> strokeList, BooleanResultCallback callback) {
            this.strokeList = strokeList;
            this.callback = callback;
            this.totalSegments = strokeList.size();
        }

        private void dispatchGesture() {
            if (strokeList.isEmpty()) {
                // 分段手势全链路完成（2290）：带成功段数，方便与"没反应"类问题对照
                top.bogey.touch_tool.utils.AppLog.add("手势", "分段手势完成",
                        completedSegments + "/" + totalSegments + " 段成功");
                if (callback != null) callback.onResult(true);
                return;
            }
            int index = totalSegments - strokeList.size();
            runGesture(strokeList.remove(0), result -> {
                if (result) {
                    completedSegments++;
                    dispatchGesture();
                } else {
                    top.bogey.touch_tool.utils.AppLog.add("手势", "分段手势中断",
                            "第 " + (index + 1) + "/" + totalSegments + " 段被系统取消，后续段全部放弃");
                    if (callback != null) callback.onResult(false);
                }
            });
        }
    }
    // 手势 ----------------------------------------------------------------------------- end

    // 播放声音 ----------------------------------------------------------------------------- start
    private final Map<String, MediaPlayer> playerMap = new HashMap<>();

    public void playSound(String path, int index) {
        stopSound(path);
        try {
            MediaPlayer mediaPlayer = new MediaPlayer();
            mediaPlayer.setDataSource(this, Uri.parse(path));
            mediaPlayer.setAudioAttributes(new AudioAttributes.Builder().setUsage(index == 0 ? AudioAttributes.USAGE_MEDIA : AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(index == 0 ? AudioAttributes.CONTENT_TYPE_MUSIC : AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            mediaPlayer.setOnPreparedListener(mp -> {
                playerMap.put(path, mp);
                mp.start();
                int duration = mp.getDuration();
                new Handler(Looper.getMainLooper()).postDelayed(() -> stopSound(path), duration);
            });
            mediaPlayer.prepareAsync();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public void stopSound(String path) {
        if (path == null || path.isEmpty()) {
            playerMap.forEach((s, mediaPlayer) -> {
                mediaPlayer.stop();
                mediaPlayer.release();
            });
            playerMap.clear();
            return;
        }

        MediaPlayer mediaPlayer = playerMap.remove(path);
        if (mediaPlayer != null) {
            mediaPlayer.stop();
            mediaPlayer.release();
        }
    }

    private TextToSpeech tts;
    private final Map<String, BooleanResultCallback> speakCallbacks = new HashMap<>();

    private void initTTS() {
        if (tts != null) return;
        TextToSpeech local = new TextToSpeech(this, status -> {
            // 回调异步到达，期间 destroyTTS 可能已把 tts 置 null，用局部引用防崩
            if (status == TextToSpeech.SUCCESS && tts != null) {
                tts.setLanguage(Locale.CHINA);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onDone(String utteranceId) {
                        BooleanResultCallback callback = speakCallbacks.remove(utteranceId);
                        if (callback != null) callback.onResult(true);
                    }

                    @Override
                    public void onError(String utteranceId) {
                        BooleanResultCallback callback = speakCallbacks.remove(utteranceId);
                        if (callback != null) callback.onResult(false);
                    }

                    @Override
                    public void onStart(String utteranceId) {

                    }
                });
            }
        });
    }

    private void destroyTTS() {
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
    }

    public void speak(String text, BooleanResultCallback callback) {
        if (tts == null) return;
        String id = UUID.randomUUID().toString();
        speakCallbacks.put(id, callback);

        Bundle params = new Bundle();
        params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id);

        tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, id);
    }

    // 播放声音 ----------------------------------------------------------------------------- end

    // 震动 ----------------------------------------------------------------------------- start
    public void vibrate(long duration) {
        Vibrator vibrator;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager manager = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            vibrator = manager.getDefaultVibrator();
        } else {
            vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        }
        if (vibrator == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE));
        } else {
            vibrator.vibrate(duration);
        }
    }
    // 震动 ----------------------------------------------------------------------------- end
}
