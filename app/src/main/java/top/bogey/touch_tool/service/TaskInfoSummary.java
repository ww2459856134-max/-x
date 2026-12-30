package top.bogey.touch_tool.service;

import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.XmlResourceParser;
import android.net.Uri;
import android.util.Log;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.start.ApplicationQuitStartAction;
import top.bogey.touch_tool.bean.action.start.ApplicationStartAction;
import top.bogey.touch_tool.bean.action.start.BatteryStartAction;
import top.bogey.touch_tool.bean.action.start.FileStartAction;
import top.bogey.touch_tool.bean.action.start.GeofenceStartAction;
import top.bogey.touch_tool.bean.action.start.NodeAppearStartAction;
import top.bogey.touch_tool.bean.action.start.BluetoothStartAction;
import top.bogey.touch_tool.bean.action.start.BroadcastStartAction;
import top.bogey.touch_tool.bean.action.start.ManualStartAction;
import top.bogey.touch_tool.bean.action.start.NetworkStartAction;
import top.bogey.touch_tool.bean.action.start.NotificationStartAction;
import top.bogey.touch_tool.bean.action.start.ReceivedShareStartAction;
import top.bogey.touch_tool.bean.action.start.ScreenStartAction;
import top.bogey.touch_tool.bean.action.start.StartAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.ui.MainActivity;
import top.bogey.touch_tool.ui.custom.float_view.ChoiceExecuteFloatView;
import top.bogey.touch_tool.ui.play.PlayFloatView;
import top.bogey.touch_tool.ui.play.SinglePlayView;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.ThreadUtil;
import top.bogey.touch_tool.utils.callback.ResultCallback;

public class TaskInfoSummary {
    private static final String XMLNS_ANDROID = "http://schemas.android.com/apk/res/android";

    private static TaskInfoSummary instance;

    public static TaskInfoSummary getInstance() {
        synchronized (TaskInfoSummary.class) {
            if (instance == null) {
                instance = new TaskInfoSummary();
            }
        }
        return instance;
    }

    private final Map<String, PackageInfo> apps = new ConcurrentHashMap<>();
    private final List<String> launcherApps = new ArrayList<>();
    // 恢复原版（2294）：桌面主界面类名缓存
    private final Map<String, String> launcherActivities = new HashMap<>();
    // 应用数据自愈装载（2297）：apps 缓存为空且无装载进行中时自动后台补载。
    // 正常路径是无障碍服务连接时装载（2296）；但服务可能未正常重连（升级后未重开开关等），
    // 此时缓存恒为空，桌面判定/应用信息全部失效——任何一次判定调用都会触发补载自愈
    private volatile boolean appsLoading = false;

    private PackageActivity packageActivity = new PackageActivity("", "");
    private PackageActivity lastPackageActivity = new PackageActivity("", "");
    private final List<ResultCallback<PackageActivity>> packageActivityListeners = new ArrayList<>();

    private final Map<String, Notification> notifications = new ConcurrentHashMap<>();
    // 语音触发（_6l）：actionId → 最近命中的识别文本，供 VoiceStartAction 卡读取
    private final Map<String, String> voiceTexts = new ConcurrentHashMap<>();
    private BatteryInfo batteryInfo;
    private final List<BluetoothInfo> bluetoothInfoList = new ArrayList<>();
    private BluetoothInfo lastBluetoothInfo;
    private WifiInfo wifiInfo;
    private BroadcastInfo broadcastInfo;
    private FileEventInfo fileEventInfo;
    private LocationInfo locationInfo;
    private NodeAppearInfo nodeAppearInfo;
    private String lastClipboard;
    private List<NotworkState> networkState;

    public void resetApps() {
        apps.clear();
        PackageManager packageManager = MainApplication.getInstance().getPackageManager();
        List<ApplicationInfo> applications = packageManager.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES | PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.MATCH_ALL);
        for (ApplicationInfo application : applications) {
            try {
                PackageInfo packageInfo = packageManager.getPackageInfo(application.packageName, PackageManager.GET_ACTIVITIES);
                if (packageInfo != null) apps.put(packageInfo.packageName, packageInfo);
            } catch (Exception ignored) {
            }
        }

        launcherApps.clear();
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_HOME);
        List<ResolveInfo> resolveInfos = packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL);
        for (ResolveInfo resolveInfo : resolveInfos) {
            launcherApps.add(resolveInfo.activityInfo.packageName);
        }
        launcherApps.sort(String::compareTo);

        Log.d("TAG", "resetApps: " + apps.size());
        // 桌面清单落日志（2299）：isLauncherApp 依赖此清单，安卓 17 上若查询被系统过滤为空，
        // 桌面判定全部失效——日志直接可见清单内容与数量
        top.bogey.touch_tool.utils.AppLog.add(top.bogey.touch_tool.utils.AppLog.CATEGORY_ACTIVITY, "桌面清单",
                "数量=" + launcherApps.size() + " 应用=" + apps.size() + " 清单=" + launcherApps);
    }

    public PackageInfo getAppInfo(String packageName) {
        ensureAppsLoaded();
        return apps.get(packageName);
    }

    /**
     * 应用数据自愈装载：缓存为空时后台补载（单次进行中不重复触发）。
     * 本次调用仍返回空结果（与原行为一致），1~2 秒内补载完成后后续事件即恢复正常。
     */
    private void ensureAppsLoaded() {
        if (!apps.isEmpty() || appsLoading) return;
        appsLoading = true;
        top.bogey.touch_tool.utils.AppLog.add(top.bogey.touch_tool.utils.AppLog.CATEGORY_ACTIVITY, "自愈装载", "应用数据为空，后台补载");
        ThreadUtil.execute(() -> {
            try {
                resetApps();
            } finally {
                appsLoading = false;
            }
        });
    }

    public ActivityInfo getActivityInfo(String packageName, String activityName) {
        PackageInfo packageInfo = getAppInfo(packageName);
        if (packageInfo == null || packageInfo.activities == null) return null;
        for (ActivityInfo activityInfo : packageInfo.activities) {
            if (activityInfo.name.equals(activityName)) return activityInfo;
        }
        return null;
    }

    public String getAppName(String packageName) {
        PackageInfo packageInfo = getAppInfo(packageName);
        if (packageInfo == null || packageInfo.applicationInfo == null) return null;
        return packageInfo.applicationInfo.loadLabel(MainApplication.getInstance().getPackageManager()).toString();
    }

    public List<PackageInfo> findApps(String keyword, boolean system) {
        List<PackageInfo> packages = new ArrayList<>();

        for (PackageInfo info : apps.values()) {
            if (info.packageName.equals(MainApplication.getInstance().getPackageName())) continue;
            if (info.applicationInfo == null) continue;
            if (system || (info.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != ApplicationInfo.FLAG_SYSTEM) {
                if (keyword == null || keyword.isEmpty()) {
                    packages.add(info);
                } else {
                    if (AppUtil.isStringContains(info.packageName.toLowerCase(), keyword.toLowerCase())) packages.add(info);
                    else {
                        String appName = info.applicationInfo.loadLabel(MainApplication.getInstance().getPackageManager()).toString();
                        if (AppUtil.isStringContainsWithPinyin(appName.toLowerCase(), keyword.toLowerCase())) packages.add(info);
                    }
                }
            }
        }
        return packages;
    }

    public List<PackageInfo> findSendApps(String keyword, boolean system) {
        List<PackageInfo> packages = new ArrayList<>();

        PackageManager packageManager = MainApplication.getInstance().getPackageManager();
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("*/*");
        List<ResolveInfo> resolves = packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL);
        for (ResolveInfo resolveInfo : resolves) {
            if (resolveInfo.activityInfo.packageName.equals(MainApplication.getInstance().getPackageName())) continue;
            PackageInfo info = apps.get(resolveInfo.activityInfo.packageName);
            if (info == null || info.applicationInfo == null) continue;
            if (system || (info.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != ApplicationInfo.FLAG_SYSTEM) {
                if (keyword == null || keyword.isEmpty()) {
                    packages.add(info);
                } else {
                    if (AppUtil.isStringContains(info.packageName.toLowerCase(), keyword.toLowerCase())) packages.add(info);
                    else {
                        String appName = info.applicationInfo.loadLabel(MainApplication.getInstance().getPackageManager()).toString();
                        if (AppUtil.isStringContainsWithPinyin(appName.toLowerCase(), keyword.toLowerCase())) packages.add(info);
                    }
                }
            }
        }
        return packages;
    }

    private List<ShortcutInfo> findShortcutInfo() {
        List<ShortcutInfo> shortcuts = new ArrayList<>();

        PackageManager packageManager = MainApplication.getInstance().getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolveInfos = packageManager.queryIntentActivities(intent, PackageManager.MATCH_UNINSTALLED_PACKAGES | PackageManager.MATCH_ALL | PackageManager.GET_META_DATA);
        for (ResolveInfo resolveInfo : resolveInfos) {
            ActivityInfo activityInfo = resolveInfo.activityInfo;
            try (XmlResourceParser parser = activityInfo.loadXmlMetaData(packageManager, "android.app.shortcuts")) {
                if (parser == null) continue;
                int eventType = parser.getEventType();
                Intent shortcutIntent = null;
                ShortcutInfo shortcutInfo = new ShortcutInfo(activityInfo.packageName);

                while (eventType != XmlPullParser.END_DOCUMENT) {
                    if (eventType == XmlPullParser.END_TAG && "shortcut".equals(parser.getName())) {
                        if (shortcutInfo.isValid()) {
                            shortcuts.add(shortcutInfo);
                        }
                        shortcutInfo = new ShortcutInfo(activityInfo.packageName);
                    } else if (eventType == XmlPullParser.END_TAG && "intent".equals(parser.getName())) {
                        if (shortcutIntent != null) {
                            shortcutInfo.intent = shortcutIntent.toUri(Intent.URI_INTENT_SCHEME);
                            shortcutIntent = null;
                        }
                    } else if (eventType == XmlPullParser.START_TAG) {
                        if ("shortcut".equals(parser.getName()) && parser.getAttributeBooleanValue(XMLNS_ANDROID, "enabled", true)) {
                            shortcutInfo.id = parser.getAttributeValue(XMLNS_ANDROID, "shortcutId");
                            if (shortcutInfo.id == null) shortcutInfo.id = UUID.randomUUID().toString();

                            int titleId = parser.getAttributeResourceValue(XMLNS_ANDROID, "shortcutShortLabel", 0);
                            if (titleId == 0) titleId = parser.getAttributeResourceValue(XMLNS_ANDROID, "shortcutLongLabel", 0);
                            if (titleId != 0) {
                                try {
                                    shortcutInfo.title = packageManager.getResourcesForApplication(activityInfo.packageName).getString(titleId);
                                } catch (PackageManager.NameNotFoundException ignored) {
                                    shortcutInfo.title = shortcutInfo.id;
                                }
                            }
                            shortcutInfo.icon = parser.getAttributeResourceValue(XMLNS_ANDROID, "icon", 0);
                        } else if ("intent".equals(parser.getName()) && shortcutInfo.id != null) {
                            shortcutIntent = new Intent();
                            shortcutIntent.setAction(parser.getAttributeValue(XMLNS_ANDROID, "action"));

                            String pkg = parser.getAttributeValue(XMLNS_ANDROID, "targetPackage");
                            String cls = parser.getAttributeValue(XMLNS_ANDROID, "targetClass");
                            if (cls == null) {
                                cls = parser.getAttributeValue(XMLNS_ANDROID, "targetActivity");
                                if (cls != null) {
                                    cls = cls.replace("$", "_");
                                }
                            }
                            shortcutInfo.activityClass = cls;
                            if (pkg != null && cls != null) {
                                shortcutIntent.setClassName(pkg, cls);
                            }
                            if (shortcutInfo.title == null && cls != null) {
                                shortcutInfo.title = cls;
                            }
                            String data = parser.getAttributeValue(XMLNS_ANDROID, "data");
                            if (data != null) {
                                shortcutIntent.setData(Uri.parse(data));
                            }
                        } else if ("extra".equals(parser.getName()) && shortcutIntent != null) {
                            String name = parser.getAttributeValue(XMLNS_ANDROID, "name");
                            String value = parser.getAttributeValue(XMLNS_ANDROID, "value");
                            if (name != null && value != null) shortcutIntent.putExtra(name, value);
                        } else if ("categories".equals(parser.getName()) && shortcutIntent != null) {
                            String name = parser.getAttributeValue(XMLNS_ANDROID, "name");
                            if (name != null) shortcutIntent.addCategory(name);
                        }
                    }
                    eventType = parser.next();
                }
            } catch (XmlPullParserException | IOException e) {
                e.printStackTrace();
            }
        }
        return shortcuts;
    }

    public List<ShortcutInfo> findShortcutInfo(String packageName, String activityClass) {
        List<ShortcutInfo> shortcuts = new ArrayList<>();
        if (packageName == null) return shortcuts;
        for (ShortcutInfo shortcutApp : findShortcutInfo()) {
            if (shortcutApp.packageName.equals(packageName) && (activityClass == null || activityClass.equals(shortcutApp.activityClass))) {
                shortcuts.add(shortcutApp);
            }
        }
        return shortcuts;
    }

    public List<PackageInfo> findShortcutApps(String keyword, boolean system) {
        List<PackageInfo> shortcutApps = new ArrayList<>();
        for (ShortcutInfo shortcutApp : findShortcutInfo()) {
            PackageInfo info = getAppInfo(shortcutApp.packageName);
            if (info == null || info.applicationInfo == null) continue;
            if (shortcutApps.contains(info)) continue;
            if (system || (info.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != ApplicationInfo.FLAG_SYSTEM) {
                if (keyword == null || keyword.isEmpty()) {
                    shortcutApps.add(info);
                } else {
                    if (AppUtil.isStringContains(info.packageName.toLowerCase(), keyword.toLowerCase())) shortcutApps.add(info);
                    else {
                        String appName = info.applicationInfo.loadLabel(MainApplication.getInstance().getPackageManager()).toString();
                        if (AppUtil.isStringContainsWithPinyin(appName.toLowerCase(), keyword.toLowerCase())) shortcutApps.add(info);
                    }
                }
            }
        }
        return shortcutApps;
    }

    public boolean isLauncherApp(String packageName) {
        ensureAppsLoaded();
        return launcherApps.contains(packageName);
    }

    // 部分桌面切回桌面不发窗口状态变化事件，按激活窗口补一次桌面切换。
    // 2298：桌面只按包名判定——不再依赖事件类名与桌面声明界面匹配（安卓 17/HyperOS 桌面
    // 事件类名可能与 resolveActivity 解析结果不符，isActivityClass 校验会把桌面事件全部拒掉），
    // 类名解析失败时依次回退事件类名 / 占位名，包名始终是桌面判定的唯一硬条件
    public void enterLauncher(String packageName, String eventClassName) {
        if (packageName == null || packageName.isEmpty()) return;
        if (!isLauncherApp(packageName)) return;
        // 已在桌面（同包名）不重复处理，等价于原版 enterActivity 的桌面去重 guard
        if (packageName.equals(packageActivity.packageName)) return;
        String activityName = getLauncherActivity(packageName);
        if (activityName == null || activityName.isEmpty()) {
            activityName = eventClassName == null || eventClassName.isEmpty() ? "Launcher" : eventClassName;
        }
        top.bogey.touch_tool.utils.AppLog.add(top.bogey.touch_tool.utils.AppLog.CATEGORY_ACTIVITY, packageName, "Launcher");
        // 与 enterActivity 非本应用分支一致：进入新应用（桌面）触发应用启动/退出触发器 + 刷新手动悬浮窗
        if (setPackageActivity(packageName, activityName)) {
            if (lastPackageActivity != null && !packageActivity.packageName.equals(lastPackageActivity.packageName)) {
                tryStartActions(ApplicationQuitStartAction.class);
            }
            tryStartActions(ApplicationStartAction.class);
            tryShowManualPlayView(true);
        }
    }

    /** enterActivity 拒绝事件时落一条日志（仅窗口状态事件路径，量小），供安卓 17 设备排查 */
    public void enterActivityDiagnose(String packageName, String activityName) {
        boolean launcher = isLauncherApp(packageName);
        boolean declared = isActivityClass(packageName, activityName);
        top.bogey.touch_tool.utils.AppLog.add(top.bogey.touch_tool.utils.AppLog.CATEGORY_ACTIVITY, packageName,
                "事件被忽略: 在桌面清单=" + launcher + " 类名已声明=" + declared);
    }

    // 取桌面应用的主界面类名，取到后缓存
    private String getLauncherActivity(String packageName) {
        String activityName = launcherActivities.get(packageName);
        if (activityName != null) return activityName;
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_HOME);
        intent.setPackage(packageName);
        ResolveInfo resolveInfo = MainApplication.getInstance().getPackageManager().resolveActivity(intent, PackageManager.MATCH_ALL);
        if (resolveInfo == null || resolveInfo.activityInfo == null) return null;
        activityName = resolveInfo.activityInfo.name;
        launcherActivities.put(packageName, activityName);
        return activityName;
    }

    public void tryStartActions(Class<? extends StartAction> clazz) {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) return;

        for (Task task : TaskSaver.getInstance().getTasks(clazz)) {
            for (Action action : task.getActions(clazz)) {
                StartAction startAction = (StartAction) action;
                if (startAction.isEnable() && startAction.ready()) service.runTask(task, startAction);
            }
        }
    }

    public void tryStartNotificationActions(Notification notification) {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) return;

        for (Task task : TaskSaver.getInstance().getTasks(NotificationStartAction.class)) {
            for (Action action : task.getActions(NotificationStartAction.class)) {
                NotificationStartAction startAction = (NotificationStartAction) action;
                if (startAction.isEnable() && startAction.ready(notification)) {
                    notifications.put(startAction.getId(), notification);
                    service.runTask(task, startAction);
                }
            }
        }
    }

    public void tryStartShareTask(PinObject pinObject) {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) return;

        Map<Action, Task> tasks = new HashMap<>();
        for (Task task : TaskSaver.getInstance().getTasks(ReceivedShareStartAction.class)) {
            for (Action action : task.getActions(ReceivedShareStartAction.class)) {
                ReceivedShareStartAction startAction = (ReceivedShareStartAction) action;
                if (startAction.isEnable() && startAction.ready()) {
                    Pin connectToAblePin = action.getPins().stream().filter(p -> p.isSameClass(pinObject.getClass()) && p.isOut()).findFirst().orElse(null);
                    if (connectToAblePin != null) {
                        Task copy = task.copy();
                        Action actionCopy = copy.getAction(action.getId());
                        Pin pinById = actionCopy.getPinById(connectToAblePin.getId());
                        pinById.setValue(pinObject);
                        tasks.put(actionCopy, copy);
                    }
                }
            }
        }
        if (tasks.isEmpty()) return;
        if (tasks.size() == 1) {
            Action action = tasks.keySet().iterator().next();
            Task task = tasks.get(action);
            service.runTask(task, (StartAction) action);
            return;
        }
        List<ChoiceExecuteFloatView.Choice> choices = new ArrayList<>();
        tasks.forEach((action, task) -> choices.add(new ChoiceExecuteFloatView.Choice(action.getId(), task.getTitle(), null)));
        ChoiceExecuteFloatView.showChoice(service.getString(R.string.execute_task_action), choices, 0, result -> {
            Action action = tasks.keySet().stream().filter(a -> a.getId().equals(result)).findFirst().orElse(null);
            if (action == null) return;
            Task task = tasks.get(action);
            service.runTask(task, (StartAction) action);
        });
    }

    public void tryShowManualPlayView(boolean show) {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) return;

        List<ManualExecuteInfo> normalList = new ArrayList<>();
        List<ManualExecuteInfo> singleShowList = new ArrayList<>();

        if (show) {
            for (Task task : TaskSaver.getInstance().getOrderTasks(ManualStartAction.class)) {
                for (Action action : task.getActions(ManualStartAction.class)) {
                    ManualStartAction startAction = (ManualStartAction) action;
                    if (startAction.isEnable() && startAction.ready()) {
                        if (startAction.isSingleShow()) {
                            singleShowList.add(new ManualExecuteInfo(task, startAction));
                        } else {
                            normalList.add(new ManualExecuteInfo(task, startAction));
                        }
                    }
                }
            }
        }

        // 手动悬浮窗显示限制
        int playType = SettingSaver.MANUAL_PLAY_VIEW_SHOW_TYPE.get();
        if (playType == 0 || (playType == 1 && getPhoneState() != PhoneState.ON)) {
            normalList.clear();
            singleShowList.clear();
        }

        PlayFloatView.showActions(normalList);
        SinglePlayView.showActions(singleShowList);
    }

    public boolean isActivityClass(String packageName, String activityName) {
        if (packageName == null || activityName == null) return false;
        if (packageName.isEmpty() || activityName.isEmpty()) return false;
        PackageInfo packageInfo = getAppInfo(packageName);
        if (packageInfo == null || packageInfo.activities == null) return false;
        for (ActivityInfo activityInfo : packageInfo.activities) {
            if (activityInfo.name.equals(activityName)) return true;
        }
        return false;
    }

    public void enterActivity(String packageName, String activityName) {
        // 恢复原版（2296）：桌面只按包名判定，避免窗口状态与窗口变化两条事件对同一次桌面切换各处理一遍
        if (isLauncherApp(packageName) && packageName.equals(packageActivity.packageName)) return;
        // 本应用主界面确定性放行（2304）：MainActivity 是自己声明的界面，无需经过 isActivityClass
        // 的缓存校验——安卓 17/HyperOS 上回应用时若该校验失败，packageActivity 会停留在桌面，
        // 手动执行悬浮窗回到应用后不隐藏（桌面识别正常而应用识别失效的不对称现象即由此而来）
        if (packageName.equals(MainApplication.getInstance().getPackageName()) && activityName.equals(MainActivity.class.getName())) {
            if (lastPackageActivity != null && !packageActivity.packageName.equals(lastPackageActivity.packageName)) {
                tryStartActions(ApplicationQuitStartAction.class);
            }
            if (setPackageActivity(packageName, activityName)) {
                tryShowManualPlayView(false);
            }
            return;
        }
        if (isActivityClass(packageName, activityName)) {
            if (setPackageActivity(packageName, activityName)) {
                if (lastPackageActivity != null && !packageActivity.packageName.equals(lastPackageActivity.packageName)) {
                    tryStartActions(ApplicationQuitStartAction.class);
                }
                tryStartActions(ApplicationStartAction.class);
                tryShowManualPlayView(true);
            }
        } else {
            // 诊断（2299）：被类名校验拒绝的窗口状态事件（相邻去重防刷屏）
            String key = packageName + "|" + activityName;
            if (!key.equals(lastRejectedKey)) {
                lastRejectedKey = key;
                enterActivityDiagnose(packageName, activityName);
            }
        }
    }

    private String lastRejectedKey;

    /** 最近一次进入非桌面应用的时间（2306）：窗口变化兜底在此后 1.5s 内不做桌面判定（过渡去抖） */
    private volatile long lastEnterNonLauncherTime = 0;

    public long getLastEnterNonLauncherTime() {
        return lastEnterNonLauncherTime;
    }

    /**
     * 本应用主界面进入兜底（2304）：MainActivity.onStart 直接调用，不依赖无障碍事件链。
     * 安卓 17/HyperOS 上回到应用时 WINDOW_STATE_CHANGED 事件可能缺失或被校验拒绝，
     * 导致 packageActivity 停留桌面、手动执行悬浮窗在应用内不隐藏。
     */
    public void enterSelf() {
        String packageName = MainApplication.getInstance().getPackageName();
        String activityName = MainActivity.class.getName();
        if (lastPackageActivity != null && !packageActivity.packageName.equals(lastPackageActivity.packageName)) {
            tryStartActions(ApplicationQuitStartAction.class);
        }
        if (setPackageActivity(packageName, activityName)) {
            tryShowManualPlayView(false);
        }
    }

    public PackageActivity getPackageActivity() {
        return packageActivity;
    }

    public PackageActivity getLastPackageActivity() {
        return lastPackageActivity;
    }

    public boolean setPackageActivity(String packageName, String activityName) {
        if (packageName == null || activityName == null) return false;
        if (packageName.isEmpty() || activityName.isEmpty()) return false;
        if (packageName.equals(packageActivity.packageName) && activityName.equals(packageActivity.activityName)) return false;
        lastPackageActivity = packageActivity;
        packageActivity = new PackageActivity(packageName, activityName);
        // 2306：进入非桌面应用时记录时间戳，供窗口变化兜底做过渡去抖
        if (!isLauncherApp(packageName)) lastEnterNonLauncherTime = System.currentTimeMillis();
        packageActivityListeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onResult(packageActivity));
        return true;
    }

    public void addPackageActivityListener(ResultCallback<PackageActivity> listener) {
        packageActivityListeners.add(listener);
    }

    public void removePackageActivityListener(ResultCallback<PackageActivity> listener) {
        packageActivityListeners.remove(listener);
    }

    public Notification getNotification(String id) {
        return notifications.get(id);
    }

    public void putVoiceText(String actionId, String text) {
        if (actionId == null) return;
        voiceTexts.put(actionId, text);
    }

    public String getVoiceText(String actionId) {
        return voiceTexts.get(actionId);
    }

    public void setNotification(NotificationType type, String packageName, Map<String, String> content) {
        Notification notification = new Notification(type, packageName, content);
        tryStartNotificationActions(notification);
    }

    public BatteryInfo getBatteryInfo() {
        return batteryInfo;
    }

    public void setBatteryInfo(int percent, BatteryState status) {
        batteryInfo = new BatteryInfo(percent, status);
        tryStartActions(BatteryStartAction.class);
    }

    public List<BluetoothInfo> getBluetoothInfoList() {
        return bluetoothInfoList;
    }

    public BluetoothInfo getBluetoothInfo() {
        return lastBluetoothInfo;
    }

    public void addBluetoothInfo(String bluetoothAddress, String bluetoothName, boolean connected) {
        lastBluetoothInfo = new BluetoothInfo(bluetoothAddress, bluetoothName, connected);
        if (connected) {
            bluetoothInfoList.add(lastBluetoothInfo);
        } else {
            bluetoothInfoList.removeIf(info -> info.bluetoothAddress().equals(bluetoothAddress));
        }
        tryStartActions(BluetoothStartAction.class);
    }

    public WifiInfo getWifiInfo() {
        return wifiInfo;
    }

    public void setWifiInfo(WifiInfo wifiInfo) {
        this.wifiInfo = wifiInfo;
    }

    public BroadcastInfo getBroadcastInfo() {
        return broadcastInfo;
    }

    public void setBroadcastInfo(String action, String data, Map<String, String> extras) {
        broadcastInfo = new BroadcastInfo(action, data, extras);
        tryStartActions(BroadcastStartAction.class);
    }

    public FileEventInfo getFileEventInfo() {
        return fileEventInfo;
    }

    public void setFileEventInfo(String path, String event) {
        fileEventInfo = new FileEventInfo(path, event);
        tryStartActions(FileStartAction.class);
    }

    private volatile WebhookInfo webhookInfo;

    public WebhookInfo getWebhookInfo() {
        return webhookInfo;
    }

    public void setWebhookInfo(String path, Map<String, String> params, String body) {
        webhookInfo = new WebhookInfo(path, params, body);
        tryStartActions(top.bogey.touch_tool.bean.action.start.WebhookStartAction.class);
    }

    private volatile CloudInfo cloudInfo;

    public CloudInfo getCloudInfo() {
        return cloudInfo;
    }

    public void setCloudInfo(String uid, String topic, String msg) {
        cloudInfo = new CloudInfo(uid, topic, msg);
        tryStartActions(top.bogey.touch_tool.bean.action.start.CloudStartAction.class);
    }

    private volatile ClipboardInfo clipboardInfo;

    public ClipboardInfo getClipboardInfo() {
        return clipboardInfo;
    }

    public void setClipboardInfo(String content) {
        setClipboardInfo(content, null);
    }

    public void setClipboardInfo(String content, String sourcePkg) {
        clipboardInfo = new ClipboardInfo(content, sourcePkg);
        tryStartActions(top.bogey.touch_tool.bean.action.start.ClipboardStartAction.class);
    }

    private volatile SensorInfo sensorInfo;

    public SensorInfo getSensorInfo() {
        return sensorInfo;
    }

    public void setSensorInfo(int eventType, String detail) {
        sensorInfo = new SensorInfo(eventType, detail);
        tryStartActions(top.bogey.touch_tool.bean.action.start.SensorStartAction.class);
    }

    public LocationInfo getLocationInfo() {
        return locationInfo;
    }

    public void setLocationInfo(double lat, double lng) {
        locationInfo = new LocationInfo(lat, lng);
        tryStartActions(GeofenceStartAction.class);
    }

    public NodeAppearInfo getNodeAppearInfo() {
        return nodeAppearInfo;
    }

    public void setNodeAppearInfo(String packageName, String text) {
        nodeAppearInfo = new NodeAppearInfo(packageName, text);
        tryStartActions(NodeAppearStartAction.class);
    }

    public PhoneState getPhoneState() {
        return AppUtil.getPhoneState(MainApplication.getInstance());
    }

    public void onPhoneStateChanged() {
        tryStartActions(ScreenStartAction.class);
        tryShowManualPlayView(!MainActivity.class.getName().equals(packageActivity.activityName));
    }

    public List<NotworkState> getNetworkState() {
        return networkState;
    }

    public void setNetworkState(List<NotworkState> networkState) {
        this.networkState = networkState;
        tryStartActions(NetworkStartAction.class);
    }

    public String getLastClipboard() {
        return lastClipboard;
    }

    public void setLastClipboard(String lastClipboard) {
        this.lastClipboard = lastClipboard;
    }

    public static class ShortcutInfo {
        public final String packageName;
        public String activityClass;
        public String id;
        public String title;
        public int icon;
        public String intent;

        public ShortcutInfo(String packageName) {
            this.packageName = packageName;
        }

        public boolean isValid() {
            return activityClass != null && id != null && title != null && intent != null;
        }
    }

    public record PackageActivity(String packageName, String activityName) {
    }

    public record Notification(NotificationType type, String packageName, Map<String, String> content) {
    }

    public record BatteryInfo(int percent, BatteryState status) {
    }

    public record BluetoothInfo(String bluetoothAddress, String bluetoothName, boolean active) {
    }

    public record WifiInfo(String wifiName, String gateway, String ip) {
    }

    public record BroadcastInfo(String action, String data, Map<String, String> extras) {
    }

    public record FileEventInfo(String path, String event) {
    }

    public record WebhookInfo(String path, Map<String, String> params, String body) {
    }

    public record CloudInfo(String uid, String topic, String msg) {
    }

    /** content 剪贴板文本；sourcePkg 复制来源应用包名（未知为 null），供触发器做来源过滤 */
    public record ClipboardInfo(String content, String sourcePkg) {
    }

    /** eventType 事件类型（R.array.sensor_events 索引）；detail 事件数值（加速度偏移量/距离值） */
    public record SensorInfo(int eventType, String detail) {
    }

    public record LocationInfo(double lat, double lng) {
    }

    public record NodeAppearInfo(String packageName, String text) {
    }

    public record ManualExecuteInfo(Task task, ManualStartAction action) {
    }

    public enum PhoneState {OFF, LOCKED, ON}

    public enum NotworkState {NONE, WIFI, MOBILE, VPN}

    public enum BatteryState {UNKNOWN, CHARGING, DISCHARGING, NOT_CHARGING, FULL}

    public enum NotificationType {NOTIFICATION, TOAST}
}
