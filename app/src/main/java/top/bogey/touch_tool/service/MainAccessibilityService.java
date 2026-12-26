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

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;

        // 剪贴板触发器检查放在最前：弹出菜单等无源事件的 className/packageName 可能为 null，
        // 不能让后面的空值保护拦掉剪贴板检查（方法内部自带节流、去重与开关判断）
        int eventType = event.getEventType();
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            checkClipboard();
        }

        // 复制动作捕获：点击「复制」菜单项的瞬间弹 1px 透明可获焦悬浮窗抢焦点，
        // 让本应用短暂成为焦点应用后读取剪贴板（Tasker 同款方案，详见 tryFocusClipboardRead）
        // QQ 等自绘菜单的点击事件不带文本，需两条补充路径：
        //   1. 点击事件带源节点时，向上遍历父节点找「复制」文本
        //   2. 检测到 Menu/Popup 类窗口时开启 3 秒「菜单窗口期」，期间无文本点击也视为复制点击
        if (hasEnabledActions(ClipboardStartAction.class)) {
            if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                StringBuilder clickedText = new StringBuilder();
                for (CharSequence c : event.getText()) clickedText.append(c).append(' ');
                String clicked = clickedText.toString().trim();
                boolean matched = clicked.contains("复制") || clicked.toLowerCase().contains("copy");
                String matchSource = null;
                if (!matched) {
                    // 路径 1：源节点向上遍历
                    AccessibilityNodeInfo src = event.getSource();
                    for (int i = 0; src != null && i < 5; i++) {
                        String t = nodeTextOf(src);
                        if (t.contains("复制") || t.toLowerCase().contains("copy")) {
                            matched = true;
                            matchSource = "节点:" + t;
                            break;
                        }
                        src = src.getParent();
                    }
                }
                if (!matched && System.currentTimeMillis() < menuCopyWindowUntil) {
                    // 路径 2：菜单窗口期内的点击
                    matched = true;
                    matchSource = "菜单窗口期";
                }
                if (matched) {
                    top.bogey.touch_tool.utils.AppLog.add("Clip", "焦点读取", "捕获复制点击" + (matchSource != null ? "（" + matchSource + "）" : "：" + clicked));
                    tryFocusClipboardRead();
                } else {
                    // 诊断：未匹配点击节流记录（含空文本点击），便于定位自绘菜单的事件形态
                    long now = System.currentTimeMillis();
                    if (now - lastEmptyClickLog > 10000) {
                        lastEmptyClickLog = now;
                        String cls = event.getClassName() != null ? event.getClassName().toString() : "?";
                        top.bogey.touch_tool.utils.AppLog.add("Clip", "焦点读取", "点击事件未匹配（文本:\"" + clicked + "\" 类:" + cls + " 菜单窗口期:" + (menuCopyWindowUntil > now) + "）");
                    }
                }
            } else if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                String cls = event.getClassName() != null ? event.getClassName().toString() : "";
                long now = System.currentTimeMillis();
                if (cls.contains("Menu") || cls.contains("Popup") || cls.contains("Overflow")) {
                    // 疑似弹出菜单：开 3 秒菜单窗口期
                    menuCopyWindowUntil = now + 3000;
                } else if (now - lastMenuScanLog > 1000) {
                    // QQ 等自绘菜单类名不含 Menu/Popup：节流扫描当前窗口节点树，
                    // 找到「复制」节点同样开 3 秒菜单窗口期
                    lastMenuScanLog = now;
                    if (scanWindowForCopyNode()) {
                        menuCopyWindowUntil = now + 3000;
                        top.bogey.touch_tool.utils.AppLog.add("Clip", "焦点读取", "检测到含「复制」的窗口（" + cls + "），开启菜单窗口期");
                    }
                }
            } else if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                // 内容变化也节流扫描（自绘菜单展开常只发 content 事件）
                long now = System.currentTimeMillis();
                if (now - lastMenuScanLog > 1000) {
                    lastMenuScanLog = now;
                    if (scanWindowForCopyNode()) {
                        menuCopyWindowUntil = now + 3000;
                        top.bogey.touch_tool.utils.AppLog.add("Clip", "焦点读取", "检测到含「复制」的内容变化，开启菜单窗口期");
                    }
                }
            } else if (eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                // 路径 3：复制成功的「已复制」Toast 提示——QQ/MIUI 复制后都会弹，
                // Toast 事件必带文本，是自绘菜单之外最可靠的复制信号
                if (hasEnabledActions(ClipboardStartAction.class)) {
                    CharSequence cn = event.getClassName();
                    if (cn != null && cn.toString().contains("Toast")) {
                        StringBuilder toastText = new StringBuilder();
                        for (CharSequence c : event.getText()) toastText.append(c).append(' ');
                        String toast = toastText.toString();
                        if (toast.contains("复制") || toast.toLowerCase().contains("copied") || toast.toLowerCase().contains("copy")) {
                            top.bogey.touch_tool.utils.AppLog.add("Clip", "焦点读取", "捕获复制提示：" + toast.trim());
                            tryFocusClipboardRead();
                        }
                    }
                }
            }
        }
        if (event.getClassName() == null) return;
        // 无源事件（系统界面等）packageName 可为 null，直接解引用会崩
        if (event.getPackageName() == null) return;

        String packageName = event.getPackageName().toString();
        String className = event.getClassName().toString();
        if (packageName.isEmpty() || className.isEmpty()) return;

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            // 控件出现触发器检查，方法内部自带节流与开关判断
            checkNodeAppear(packageName);
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // 桌面应用需要检查实际界面与事件是否匹配
            if (taskInfoSummary.isLauncherApp(packageName)) {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null && root.getPackageName() != null) {
                    if (!Objects.equals(packageName, root.getPackageName().toString())) {
                        // 界面不匹配直接退出
                        return;
                    }
                }
            }
            taskInfoSummary.enterActivity(packageName, className);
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
            replaceNodeAppear(null);
            updateGeofenceListener();
            rebuildTaskButtons();
            initTTS();
            SuperUser.getInstance().init(result -> {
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
            updateClipboardWatcher();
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
    private String lastClipboardContent = null;

    // 每秒轮询兜底：部分场景（如应用内复制菜单关闭）不派发可靠的窗口事件，
    // 仅靠事件驱动会漏检；有启用的剪贴板触发任务时才轮询，代价为每秒一次 Binder 读
    private final Handler clipboardHandler = new Handler(Looper.getMainLooper());
    private boolean clipboardPolling = false;
    private final Runnable clipboardPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!clipboardPolling) return;
            checkClipboard();
            clipboardHandler.postDelayed(this, 1000);
        }
    };

    public void updateClipboardWatcher() {
        boolean need = hasEnabledActions(ClipboardStartAction.class);
        if (need && !clipboardPolling) {
            clipboardPolling = true;
            top.bogey.touch_tool.utils.AppLog.add("Clip", "轮询开启", "每秒检测一次剪贴板");
            ensureClipboardAppOps();
            clipboardHandler.post(clipboardPollRunnable);
        } else if (!need && clipboardPolling) {
            clipboardPolling = false;
            top.bogey.touch_tool.utils.AppLog.add("Clip", "轮询停止", "没有启用的剪贴板触发任务");
            clipboardHandler.removeCallbacks(clipboardPollRunnable);
        }
    }

    // 任务写剪贴板时记录，避免「写剪贴板 → 剪贴板触发器」自触发
    public void markClipboardWrite(String content) {
        lastClipboardContent = content;
    }

    // 窗口切换/轮询时检查剪贴板是否有新内容。事件驱动 + 每秒轮询兜底，
    // 带节流与内容去重；后台读取可靠性依赖 AppOps 放行 + Shizuku 直读双保险
    private void checkClipboard() {
        if (!hasEnabledActions(ClipboardStartAction.class)) return;
        long now = System.currentTimeMillis();
        if (now - lastClipboardCheckTime < CLIPBOARD_CHECK_INTERVAL) return;
        lastClipboardCheckTime = now;

        // 心跳诊断：每 10 次检查记录一次读取结果，用于区分「轮询没跑」「读取被系统拦截」「检测正常」
        clipboardPollCount++;
        boolean heartbeat = clipboardPollCount % 10 == 0;

        // AppOps 放行（内部节流）：MIUI/澎湃OS「智能允许」本质是把本应用的
        // READ_CLIPBOARD appops 拒掉/假值化，后台读取会拿到假旧值（实测读回
        // 上次会话内容导致去重误判）或空值；用 Shizuku shell 身份放行后恢复
        ensureClipboardAppOps();

        // Shizuku 优先直读：放行生效前普通通道不可信（会返回假旧值绕过去重），
        // 可用时先走 shell 直读；不可用/失败降级普通通道（前台场景本就可靠）
        if (now - lastShizukuClipFail >= SHIZUKU_CLIP_FAIL_COOLDOWN) {
            if (tryShizukuClipboard(heartbeat)) return;
        }

        try {
            ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null || !clipboard.hasPrimaryClip()) {
                if (heartbeat) top.bogey.touch_tool.utils.AppLog.add("Clip", "轮询心跳", "剪贴板无数据");
                return;
            }
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() <= 0) {
                if (heartbeat) top.bogey.touch_tool.utils.AppLog.add("Clip", "轮询心跳", "剪贴板无数据");
                return;
            }
            CharSequence text = clip.getItemAt(0).coerceToText(this);
            if (text == null || text.length() == 0) {
                if (heartbeat) top.bogey.touch_tool.utils.AppLog.add("Clip", "轮询心跳", "读到空内容（可能被系统拦截）");
                return;
            }
            String content = text.toString();
            if (content.equals(lastClipboardContent)) {
                if (heartbeat) top.bogey.touch_tool.utils.AppLog.add("Clip", "轮询心跳", "读到长度=" + content.length() + "（旧内容）");
                return;
            }
            lastClipboardContent = content;
            top.bogey.touch_tool.utils.AppLog.add("Clip", "检测到新剪贴板内容", "长度=" + content.length());
            taskInfoSummary.setClipboardInfo(content);
        } catch (Exception e) {
            Log.e("TAG", "checkClipboard: " + e.getMessage());
        }
    }

    private int clipboardPollCount = 0;

    /** Shizuku 读剪贴板失败冷却：失败后 5 秒内不再重试，避免每秒轰炸 binder */
    private long lastShizukuClipFail = 0;
    private static final long SHIZUKU_CLIP_FAIL_COOLDOWN = 5000;

    /**
     * Shizuku（shell uid）直读剪贴板：绕开 MIUI/澎湃OS「智能允许」对三方应用
     * 后台读取的拦截（shell 身份不在拦截范围）。读到内容（新/旧）返回 true；
     * 不可用或读取失败返回 false，调用方降级走普通通道。失败有 5 秒冷却。
     */
    private boolean tryShizukuClipboard(boolean heartbeat) {
        long now = System.currentTimeMillis();
        if (now - lastShizukuClipFail < SHIZUKU_CLIP_FAIL_COOLDOWN) return false;
        try {
            if (!rikka.shizuku.Shizuku.pingBinder()) {
                lastShizukuClipFail = now;
                if (heartbeat) top.bogey.touch_tool.utils.AppLog.add("Clip", "Shizuku 兜底", "Shizuku 未运行（副屏功能开启后可用）");
                return false;
            }
            if (clipShizukuService == null) {
                bindClipShizuku();
                return false;
            }
            String content = clipShizukuService.getClipboardText();
            if (content == null || content.isEmpty()) {
                lastShizukuClipFail = now;
                top.bogey.touch_tool.utils.AppLog.add("Clip", "Shizuku 兜底", "读取失败或无内容");
                return false;
            }
            if (content.equals(lastClipboardContent)) {
                if (heartbeat) top.bogey.touch_tool.utils.AppLog.add("Clip", "Shizuku 心跳", "读到长度=" + content.length() + "（旧内容）");
                return true;
            }
            lastClipboardContent = content;
            top.bogey.touch_tool.utils.AppLog.add("Clip", "Shizuku 检测到新剪贴板内容", "长度=" + content.length());
            taskInfoSummary.setClipboardInfo(content);
            return true;
        } catch (Throwable t) {
            lastShizukuClipFail = now;
            clipShizukuService = null;
            Log.e("TAG", "tryShizukuClipboard: " + t.getMessage());
            return false;
        }
    }

    // AppOps 放行 + 剪贴板专用 Shizuku 连接 --------------------------------------------------

    /** 剪贴板专用 Shizuku 服务：不依赖「超级权限」设置，独立于 SuperUser 单例 */
    private top.bogey.touch_tool.service.super_user.shizuku.IShizukuService clipShizukuService;
    private boolean clipShizukuBinding = false;
    private rikka.shizuku.Shizuku.UserServiceArgs clipShizukuArgs;

    /** AppOps 放行状态：0=未放行（待重试） 1=已放行 */
    private int clipAppOpsAllowed = 0;
    
    private long lastClipAppOpsTry = 0;
    private static final long CLIP_APPOPS_RETRY_INTERVAL = 30000;

    /** 剪贴板专用 Shizuku 连接：与 ShizukuSuperUser 同 suffix/version，复用同一用户服务进程 */
    private void bindClipShizuku() {
        if (clipShizukuService != null || clipShizukuBinding) return;
        if (!rikka.shizuku.Shizuku.pingBinder()) return;
        if (clipShizukuArgs == null) {
            clipShizukuArgs = new rikka.shizuku.Shizuku.UserServiceArgs(
                    new ComponentName(getPackageName(), top.bogey.touch_tool.service.super_user.shizuku.ShizukuService.class.getName()))
                    .processNameSuffix("UserService")
                    .debuggable(!AppUtil.isRelease(this))
                    .version(top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser.USER_SERVICE_VERSION);
        }
        clipShizukuBinding = true;
        try {
            rikka.shizuku.Shizuku.bindUserService(clipShizukuArgs, new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder service) {
                    clipShizukuBinding = false;
                    clipShizukuService = top.bogey.touch_tool.service.super_user.shizuku.IShizukuService.Stub.asInterface(service);
                    top.bogey.touch_tool.utils.AppLog.add("Clip", "Shizuku 绑定", "剪贴板专用服务已连接");
                    // 连上立刻强制诊断一轮：不依赖 30 秒轮询节流，升级后一分钟内必出结果
                    lastClipAppOpsTry = 0;
                    new Thread(() -> runClipboardDiagnostics(clipShizukuService), "clip-diag").start();
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    clipShizukuBinding = false;
                    clipShizukuService = null;
                }

                @Override
                public void onBindingDied(ComponentName name) {
                    clipShizukuBinding = false;
                    clipShizukuService = null;
                }

                @Override
                public void onNullBinding(ComponentName name) {
                    clipShizukuBinding = false;
                    top.bogey.touch_tool.utils.AppLog.add("Clip", "Shizuku 绑定", "剪贴板专用服务绑定失败（空绑定）");
                }
            });
        } catch (Throwable t) {
            clipShizukuBinding = false;
            Log.e("TAG", "bindClipShizuku: " + t.getMessage());
        }
    }

    /**
     * 用 Shizuku（shell uid）把本应用的 READ_CLIPBOARD appops 放行：
     * MIUI/澎湃OS「智能允许」就是把它设成拒绝/假值模式，导致后台读取拿到旧
     * 缓存内容或空值；shell 拥有 appops 写权限，放行后普通通道恢复后台读取。
     * 成功一次即不再执行，失败 30 秒重试（连续 3 次失败后不再刷日志）。
     */
    private void ensureClipboardAppOps() {
        if (clipAppOpsAllowed == 1) return;
        long now = System.currentTimeMillis();
        if (now - lastClipAppOpsTry < CLIP_APPOPS_RETRY_INTERVAL) return;
        lastClipAppOpsTry = now;
        if (clipShizukuService == null) {
            bindClipShizuku();
            return;
        }
        // runCommand 是同步阻塞读，logcat 抓取可能耗时数秒，必须放后台线程防卡主线程
        final top.bogey.touch_tool.service.super_user.shizuku.IShizukuService svc = clipShizukuService;
        new Thread(() -> runClipboardDiagnostics(svc), "clip-diag").start();
    }

    /**
     * 剪贴板权限完整诊断（结果全部落 Clip 日志，无论成败）：
     * 1) Shizuku shell 执行 appops set 放行本应用 READ_CLIPBOARD（包级+uid级）
     * 2) 查询包级/uid级 AppOps 真实状态——用户手动改「允许」后这里应显示 allow
     * 3) 抓取系统框架层剪贴板相关原生日志（logcat），直接看系统判定怎么说
     */
    private void runClipboardDiagnostics(top.bogey.touch_tool.service.super_user.shizuku.IShizukuService svc) {
        if (svc == null) return;
        try {
            String pkg = getPackageName();
            int uid = android.os.Process.myUid();
            top.bogey.touch_tool.service.super_user.CmdResult setPkg = svc.runCommand("appops set " + pkg + " READ_CLIPBOARD allow");
            top.bogey.touch_tool.service.super_user.CmdResult setUid = svc.runCommand("cmd appops set --uid " + uid + " READ_CLIPBOARD allow");
            top.bogey.touch_tool.service.super_user.CmdResult query = svc.runCommand("appops get " + pkg + " READ_CLIPBOARD");
            top.bogey.touch_tool.service.super_user.CmdResult queryUid = svc.runCommand("cmd appops get --uid " + uid + " READ_CLIPBOARD");
            String out = query == null ? null : query.getOutput();
            String outUid = queryUid == null ? null : queryUid.getOutput();
            boolean ok = out != null && out.toLowerCase().contains("allow");
            if (ok) {
                clipAppOpsAllowed = 1;
                top.bogey.touch_tool.utils.AppLog.add("Clip", "AppOps 放行", "READ_CLIPBOARD 已放行，普通通道恢复后台读取");
            } else {
                top.bogey.touch_tool.utils.AppLog.add("Clip", "AppOps 诊断",
                        "包级:" + (out == null || out.trim().isEmpty() ? "（无输出）" : out.trim())
                                + "｜uid级:" + (outUid == null || outUid.trim().isEmpty() ? "（无输出）" : outUid.trim())
                                + "｜set退出码:" + (setPkg == null ? "-" : setPkg.getExitCode()) + "/" + (setUid == null ? "-" : setUid.getExitCode()));
            }
            top.bogey.touch_tool.service.super_user.CmdResult sysLog = svc.runCommand(
                    "logcat -d -t 800 | grep -iE 'clipboard|clip' | tail -20");
            String logOut = sysLog == null ? null : sysLog.getOutput();
            if (logOut != null && !logOut.trim().isEmpty()) {
                top.bogey.touch_tool.utils.AppLog.add("Clip", "系统判定", logOut.trim().replace("\n", " ⏎ "));
            } else {
                top.bogey.touch_tool.utils.AppLog.add("Clip", "系统判定", "（系统日志中无剪贴板相关记录）");
            }
        } catch (Throwable t) {
            clipShizukuService = null;
            top.bogey.touch_tool.utils.AppLog.add("Clip", "AppOps 诊断", "执行异常: " + t);
            Log.e("TAG", "runClipboardDiagnostics: " + t.getMessage());
        }
    }

    // 焦点读取（Tasker 同款方案）--------------------------------------------------------------

    /**
     * Android 10+ 后台读剪贴板被系统「焦点检查」硬拦：只有前台焦点应用/默认输入法可读，
     * 权限层（appops=allow 已实测）与 shell uid（HyperOS 实测读取失败）都绕不开。
     * 解法：检测到复制动作瞬间弹一个 1px 透明、可获焦、不可触摸的悬浮窗（已有悬浮窗权限），
     * 系统焦点切到本应用后进程即被视为「焦点应用」，普通通道立即可读；读到内容立刻移除窗口，
     * 全程毫秒级且不可见。读取带 40ms 轮询（焦点切换有延迟）与 2 秒去抖。
     */
    private static final long FOCUS_CLIP_READ_DEBOUNCE = 2000;
    private long lastFocusClipRead = 0;
    private View focusClipView = null;
    // 自绘复制菜单窗口期：检测到 Menu/Popup 类窗口后 3 秒内，无文本点击也视为复制点击
    private volatile long menuCopyWindowUntil = 0;
    private long lastEmptyClickLog = 0;
    private long lastMenuScanLog = 0;

    /**
     * 节流扫描当前活动窗口节点树（限深限节点数）找「复制」/「copy」文本，
     * 用于识别 QQ 等类名不含 Menu/Popup 的自绘复制菜单。
     */
    private boolean scanWindowForCopyNode() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            java.util.ArrayDeque<AccessibilityNodeInfo> queue = new java.util.ArrayDeque<>();
            queue.add(root);
            int visited = 0;
            while (!queue.isEmpty() && visited < 120) {
                AccessibilityNodeInfo n = queue.poll();
                visited++;
                String t = nodeTextOf(n).trim();
                // 菜单项文本就是「复制」二字，要求短文本避免聊天内容里恰好含「复制」误判
                if ((t.length() <= 8 && t.contains("复制")) || (t.length() <= 8 && t.toLowerCase().contains("copy"))) return true;
                if (n.getChildCount() > 0 && visited < 100) {
                    for (int i = 0; i < n.getChildCount() && queue.size() < 100; i++) {
                        AccessibilityNodeInfo c = n.getChild(i);
                        if (c != null) queue.add(c);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static String nodeTextOf(AccessibilityNodeInfo node) {
        if (node == null) return "";
        StringBuilder sb = new StringBuilder();
        CharSequence t = node.getText();
        if (t != null) sb.append(t);
        CharSequence d = node.getContentDescription();
        if (d != null) sb.append(' ').append(d);
        return sb.toString();
    }

    private void tryFocusClipboardRead() {
        long now = System.currentTimeMillis();
        if (now - lastFocusClipRead < FOCUS_CLIP_READ_DEBOUNCE) return;
        lastFocusClipRead = now;
        if (!Settings.canDrawOverlays(this)) {
            top.bogey.touch_tool.utils.AppLog.add("Clip", "焦点读取", "缺少悬浮窗权限，无法抢焦点读取");
            return;
        }
        if (focusClipView != null) return;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            View view = new View(this);
            WindowManager.LayoutParams params = new WindowManager.LayoutParams();
            params.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            params.format = PixelFormat.TRANSLUCENT;
            params.width = 1;
            params.height = 1;
            params.gravity = Gravity.TOP | Gravity.START;
            // 可获焦（不设 FLAG_NOT_FOCUSABLE）+ 不可触摸不挡操作 + 1px 布局无边界
            params.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
            focusClipView = view;
            wm.addView(view, params);
            top.bogey.touch_tool.utils.AppLog.add("Clip", "焦点读取", "透明窗口已弹出，等待焦点切换");
            readClipboardWithFocus(wm, view, 0);
        } catch (Throwable t) {
            focusClipView = null;
            top.bogey.touch_tool.utils.AppLog.add("Clip", "焦点读取", "窗口弹出失败: " + t);
        }
    }

    private void readClipboardWithFocus(WindowManager wm, View view, int attempt) {
        clipboardHandler.post(() -> {
            if (focusClipView != view) return;
            // 参考透明 Activity 方案的时序经验：onResume 时窗口可能尚未获得焦点，
            // 必须确认 view.hasWindowFocus() 为 true 才读，否则 SecurityException/空值
            boolean focused = view.hasWindowFocus();
            String content = focused ? readClipboardDirect() : null;
            boolean got = content != null && !content.isEmpty() && !content.equals(lastClipboardContent);
            if (got) {
                removeFocusClipView(wm, view);
                lastClipboardContent = content;
                top.bogey.touch_tool.utils.AppLog.add("Clip", "焦点读取", "第" + (attempt + 1) + "次读到新内容 长度=" + content.length());
                taskInfoSummary.setClipboardInfo(content);
            } else if (attempt < 50) {
                // 总窗口 2 秒：MIUI 焦点切换可能偏慢，靠 hasWindowFocus 精确判定而非盲等
                clipboardHandler.postDelayed(() -> readClipboardWithFocus(wm, view, attempt + 1), 40);
            } else {
                removeFocusClipView(wm, view);
                top.bogey.touch_tool.utils.AppLog.add("Clip", "焦点读取", "未读到新内容（焦点" + (focused ? "已获得但内容未变化" : "未切换") + "）");
            }
        });
    }

    private void removeFocusClipView(WindowManager wm, View view) {
        try {
            wm.removeView(view);
        } catch (Throwable ignored) {
        }
        if (focusClipView == view) focusClipView = null;
    }

    /** 普通通道读剪贴板原文（不更新去重状态），焦点读取专用 */
    private String readClipboardDirect() {
        try {
            ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null || !clipboard.hasPrimaryClip()) return null;
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() <= 0) return null;
            CharSequence text = clip.getItemAt(0).coerceToText(this);
            return (text == null || text.length() == 0) ? null : text.toString();
        } catch (Exception e) {
            return null;
        }
    }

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
        // 回收两代前的位图，且在锁外执行
        if (recycle != null && !recycle.isRecycled()) recycle.recycle();
    }

    private Bitmap getCachedScreenShot() {
        synchronized (screenShotLock) {
            return screenShotBitmap;
        }
    }

    public synchronized Bitmap getScreenShotByCapture() {
        Bitmap cachedBitmap = getCachedScreenShot();
        // 录屏断连/停止投放会在其他线程把 captureBinder 置 null，判空与调用间有竞态窗口，整体兜住
        CaptureService.CaptureBinder binderSnapshot;
        synchronized (this) {
            binderSnapshot = captureBinder;
        }
        if (binderSnapshot == null) return cachedBitmap;

        // 100ms 帧缓存（性能优化 #3）：命中时直接复用上一帧，不再走 ImageReader 抓全屏。
        // 返回缓存位图的语义与原"抓取失败回退缓存"分支一致，调用方本就须容忍共享位图。
        if (cachedBitmap != null && !cachedBitmap.isRecycled()
                && SystemClock.elapsedRealtime() - screenShotAt < SCREEN_SHOT_CACHE_MS) {
            return cachedBitmap;
        }

        Bitmap bitmap;
        try {
            bitmap = binderSnapshot.getScreenShot();
        } catch (Throwable t) {
            top.bogey.touch_tool.utils.AppLog.e("录屏", "取帧失败（可能已断连）", t);
            return cachedBitmap;
        }
        if (bitmap == null) {
            return cachedBitmap;
        } else {
            replaceScreenShot(bitmap);
            return bitmap;
        }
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
        // 新鲜阈值跟随当前巡逻节奏（间隔 + 700ms 余量），自适应降速后不会误判过期
        long fresh = patrolInterval + 700L;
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

    /** 最近一次成功取图的实际来源（诊断用）：主屏镜像/无障碍截屏/shell 截屏/录屏。 */
    public static String lastShotSource = "";

    /** 帧流未命中时的原因快照（诊断用），成功命中则清空。 */
    public static volatile String lastShotFallback = "";

    /** 主屏截图：按 VD_MAIN_SHOT_MODE 取图（_50 起单选通道不含隐藏 API 直取，旧存量 5/6 归位智能）。 */
    public Bitmap tryGetMainScreenShot() {
        int mode = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_MAIN_SHOT_MODE.get();
        if (mode == 5 || mode == 6) mode = 0;
        // 模式 3~7 单选通道：只用指定来源，失败不回退（与模式 2 一致，便于对比测试各通道）
        if (mode >= 3) {
            switch (mode) {
                case 3: { // 仅主屏镜像
                    long t0 = SystemClock.elapsedRealtime();
                    String err = top.bogey.touch_tool.service.display.MainScreenMirror.start();
                    if (err == null) {
                        Bitmap mirrored = top.bogey.touch_tool.service.display.MainScreenMirror.getLatestMainFrame();
                        if (mirrored != null && !mirrored.isRecycled()) {
                            top.bogey.touch_tool.utils.ShotPerf.ok("主屏镜像", SystemClock.elapsedRealtime() - t0);
                            lastShotSource = "主屏镜像";
                            lastShotFallback = "";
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
                            top.bogey.touch_tool.utils.ShotPerf.ok("H.264帧流", SystemClock.elapsedRealtime() - t0);
                            lastShotSource = "H.264帧流";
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
                case 7: { // 仅无障碍1（预截巡逻版）：后台每秒预截，取图命中新鲜缓存 ~0ms
                    long t0 = SystemClock.elapsedRealtime();
                    Bitmap shot = getScreenShotByAccessibilityV1();
                    if (shot != null && !shot.isRecycled()) {
                        top.bogey.touch_tool.utils.ShotPerf.ok("无障碍1", SystemClock.elapsedRealtime() - t0);
                        lastShotSource = "无障碍1";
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
            String err = top.bogey.touch_tool.service.display.MainScreenMirror.start();
            if (err == null) {
                Bitmap mirrored = top.bogey.touch_tool.service.display.MainScreenMirror.getLatestMainFrame();
                if (mirrored != null && !mirrored.isRecycled()) {
                    top.bogey.touch_tool.utils.ShotPerf.ok("主屏镜像", SystemClock.elapsedRealtime() - t0);
                    lastShotSource = "主屏镜像";
                    return mirrored;
                }
            } else {
                // 建屏失败（ROM 拒绝 shell 虚拟屏）：本会话不再反复尝试
                top.bogey.touch_tool.service.display.MainScreenMirror.banForSession();
            }
            // H.264 帧流（screenrecord 通道，MIUI 未封）：常驻流硬件解码，取最新帧
            t0 = SystemClock.elapsedRealtime();
            String h264Err = top.bogey.touch_tool.service.display.ShellFrameStream.start();
            if (h264Err == null) {
                Bitmap streamed = top.bogey.touch_tool.service.display.ShellFrameStream.getLatestMainFrame();
                if (streamed != null && !streamed.isRecycled()) {
                    top.bogey.touch_tool.utils.ShotPerf.ok("H.264帧流", SystemClock.elapsedRealtime() - t0);
                    lastShotSource = "H.264帧流";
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
            long t1 = SystemClock.elapsedRealtime();
            Bitmap shot = getScreenShotByAccessibility();
            // screenShotAt >= t1-100ms 说明是本次新截（或 100ms 内缓存），可直接用；
            // 更旧的图说明无障碍被 1 秒频控挡了（返回旧缓存），换 screencap 兜底
            if (shot != null && !shot.isRecycled() && screenShotAt >= t1 - SCREEN_SHOT_CACHE_MS) {
                top.bogey.touch_tool.utils.ShotPerf.ok("无障碍截屏", SystemClock.elapsedRealtime() - t1);
                lastShotSource = "无障碍截屏";
                return shot;
            }
            top.bogey.touch_tool.utils.ShotPerf.fail("无障碍截屏");
            shot = getScreenShotByShellCap();
            if (shot != null) {
                top.bogey.touch_tool.utils.ShotPerf.ok("shell 截屏", SystemClock.elapsedRealtime() - t1);
                lastShotSource = "shell 截屏";
                return shot;
            }
            top.bogey.touch_tool.utils.ShotPerf.fail("shell 截屏");
        }
        // 模式 0/1 均可走录屏；模式 2 只用无障碍截屏
        if (mode != 2) {
            if (isCaptureEnabled()) {
                long t0 = SystemClock.elapsedRealtime();
                Bitmap cap = getScreenShotByCapture();
                top.bogey.touch_tool.utils.ShotPerf.ok("录屏", SystemClock.elapsedRealtime() - t0);
                lastShotSource = "录屏";
                return cap;
            }
            // 录屏模式未授权：补弹一次授权（下次取图生效），本次先回退无障碍截屏
            if (mode == 1) {
                startCapture(result -> {
                    if (!result) top.bogey.touch_tool.utils.AppLog.add("截图", "录屏授权", "用户拒绝，已回退无障碍截屏");
                });
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lastShotSource = "无障碍截屏";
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
        // 编辑器兜底：主屏截图按设置的单选模式可能失败不回退（模式 3~7），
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

        // 目标屏失效快速失败：虚拟屏每次重建 displayId 都会变，
        // 旧的目标屏注入手势会静默失败或落到主屏，明确报错让用户重指定
        int gestureDisplay = SettingSaver.TARGET_DISPLAY_ID.get();
        if (gestureDisplay > 0 && ShizukuVirtualDisplayManager.getSession(gestureDisplay) == null) {
            top.bogey.touch_tool.utils.AppLog.add("点击", "目标副屏已失效", "displayId=" + gestureDisplay
                    + " 的虚拟屏不存在（可能已关闭或重建），请在虚拟屏管理页重新指定目标屏");
            if (callback != null) callback.onResult(false);
            return;
        }

        GestureDescription.Builder builder = new GestureDescription.Builder();
        for (GestureDescription.StrokeDescription strokeDescription : strokeDescriptions) {
            builder.addStroke(strokeDescription);
        }
        // 手势跟随任务目标屏：副屏上的坐标与该屏窗口坐标一致（API 30+ 支持）
        int targetDisplay = SettingSaver.TARGET_DISPLAY_ID.get();
        if (targetDisplay > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setDisplayId(targetDisplay);
        }
        dispatchGesture(builder.build(), new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                super.onCompleted(gestureDescription);
                if (callback != null) callback.onResult(true);
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                super.onCancelled(gestureDescription);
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

        public GestureHandler(List<Set<GestureDescription.StrokeDescription>> strokeList, BooleanResultCallback callback) {
            this.strokeList = strokeList;
            this.callback = callback;
        }

        private void dispatchGesture() {
            if (strokeList.isEmpty()) {
                if (callback != null) callback.onResult(true);
                return;
            }
            runGesture(strokeList.remove(0), result -> {
                if (result) {
                    dispatchGesture();
                } else {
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
