package top.bogey.touch_tool;

import android.app.Application;
import android.content.pm.PackageManager;

import androidx.annotation.NonNull;

import com.tencent.mmkv.MMKV;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.ref.WeakReference;

import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.ui.MainActivity;
import top.bogey.touch_tool.utils.AppUtil;

public class MainApplication extends Application implements Thread.UncaughtExceptionHandler {
    private static MainApplication instance;

    private WeakReference<MainActivity> activity = new WeakReference<>(null);
    private WeakReference<MainAccessibilityService> service = new WeakReference<>(null);
    public static String appName;

    public static MainApplication getInstance() {
        return instance;
    }

    private Thread.UncaughtExceptionHandler handler;

    private String version;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        appName = getString(R.string.app_name);

        MMKV.initialize(this);
        // 在任何设置读取前，把旧明文实例的设置项迁移进加密存储（P0-3）
        top.bogey.touch_tool.bean.save.setting.SettingSecureStore.migrateFromLegacy();
        SettingSaver.APP_RUN_TIMES.add();
        SettingSaver.getInstance().init(this);

        // 创建外部存储的应用专属目录，方便用户自行往里放文件
        AppUtil.initExternalDir(this);

        handler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(this);
        // 进程启动标记：运行日志里两条「进程启动」之间发生了什么，一目了然
        try {
            top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.logImportant(
                    "—— 进程启动 ——");
        } catch (Throwable ignored) {
        }

        PackageManager packageManager = getPackageManager();
        try {
            version = packageManager.getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }

        // 提前建 TaskSaver，让后台预热在列表页取数据之前就开始跑（v127）
        // 构造本身只读 mmkv keys，不解析任务；解析由后台线程完成
        top.bogey.touch_tool.bean.save.task.TaskSaver.getInstance();
    }

    public void setActivity(MainActivity activity) {
        this.activity = new WeakReference<>(activity);
    }

    public MainActivity getActivity() {
        return activity.get();
    }

    public void setService(MainAccessibilityService service) {
        this.service = new WeakReference<>(service);
    }

    public MainAccessibilityService getService() {
        return service.get();
    }

     @Override
     public void uncaughtException(@NonNull Thread t, @NonNull Throwable e) {
         String errorInfo = e.toString();
         try {
             StringWriter stringWriter = new StringWriter();
             PrintWriter printWriter = new PrintWriter(stringWriter);
             e.printStackTrace(printWriter);
             errorInfo = stringWriter.toString();
         } catch (Exception ignored) {
         }

         String fullError = version + "\n" + errorInfo;
         // 崩溃堆栈同步进运行日志：进程死了文件日志还在，掉线排查时能直接看到崩溃原因
         try {
             top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.logImportant(
                     "进程崩溃[" + version + "]：" + fullError.replace("\n", " | ").substring(0, Math.min(500, fullError.length())));
         } catch (Throwable ignored) {
         }
         String[] lines = fullError.split("\n");
         if (lines.length > 100) {
             StringBuilder limitedError = new StringBuilder();
             for (int i = 0; i < 50; i++) {
                 limitedError.append(lines[i]).append("\n");
             }
             limitedError.append("... 省略中间 ").append(lines.length - 100).append(" 行 ...\n");
             for (int i = lines.length - 50; i < lines.length; i++) {
                 limitedError.append(lines[i]).append("\n");
             }
             fullError = limitedError.toString();
         }

         SettingSaver.APP_RUNNING_ERROR.set(fullError);
         handler.uncaughtException(t, e);
     }
}
