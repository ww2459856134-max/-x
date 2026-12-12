package top.bogey.touch_tool.service.controller;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Build;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import java.util.Set;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.utils.AppLog;
import top.bogey.touch_tool.utils.AppUtil;

/**
 * 虚拟手柄管理器：悬浮面板 + 蓝牙 HID 控制器的生命周期。
 * 手机注册为标准蓝牙手柄，宿主（电脑等）配对后直接当真手柄用。
 */
public class GamepadManager {
    private static HidGamepadController controller;
    private static WindowManager manager;
    private static GamepadFloatView panel;
    private static View ball;

    public static synchronized HidGamepadController controller() {
        if (controller == null) controller = new HidGamepadController(MainApplication.getInstance());
        return controller;
    }

    /** 蓝牙权限（Android 12+ 动态 BLUETOOTH_CONNECT）是否已授予 */
    public static boolean hasBluetoothPermission(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        return context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /** 启动手柄面板。mac 为 null/空时只注册不连接（可稍后在面板或工具里选设备）。返回 null 成功，否则错误描述。 */
    public static String start(Context context, String mac) {
        if (panel != null) {
            if (mac != null && !mac.isEmpty()) controller().connect(mac);
            return null;
        }
        MainAccessibilityService service = MainApplication.getInstance().getService();
        Context ctx = service != null ? service : MainApplication.getInstance();
        if (service == null && !Settings.canDrawOverlays(ctx)) {
            return "无障碍服务未开启且无悬浮窗权限";
        }
        if (!hasBluetoothPermission(ctx)) {
            return "缺少蓝牙连接权限，请先在工具页打开虚拟手柄授权";
        }

        controller().register();
        try {
            manager = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            int panelHeight = (int) (240 * ctx.getResources().getDisplayMetrics().density);

            WindowManager.LayoutParams panelParams = new WindowManager.LayoutParams();
            if (service != null) panelParams.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
            else panelParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            panelParams.format = PixelFormat.RGBA_8888;
            panelParams.gravity = Gravity.BOTTOM | Gravity.START;
            panelParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
            panelParams.width = WindowManager.LayoutParams.MATCH_PARENT;
            panelParams.height = panelHeight;

            panel = new GamepadFloatView(ctx, controller());
            panel.setCollapseListener(() -> showBall(ctx));
            manager.addView(panel, panelParams);

            if (mac != null && !mac.isEmpty()) controller().connect(mac);
            return null;
        } catch (Exception e) {
            panel = null;
            AppLog.e(e);
            return "悬浮窗创建失败：" + e.getMessage();
        }
    }

    public static void connectTarget(String mac) {
        if (mac != null && !mac.isEmpty()) controller().connect(mac);
    }

    public static void stop() {
        try {
            if (panel != null) manager.removeView(panel);
            if (ball != null) manager.removeView(ball);
        } catch (Exception ignored) {
        }
        panel = null;
        ball = null;
        controller().release();
    }

    public static boolean isRunning() {
        return panel != null;
    }

    private static void showBall(Context ctx) {
        if (ball != null || panel == null) return;
        try {
            manager.removeView(panel);
        } catch (Exception ignored) {
        }
        try {
            int size = (int) (52 * ctx.getResources().getDisplayMetrics().density);
            WindowManager.LayoutParams ballParams = new WindowManager.LayoutParams();
            if (MainApplication.getInstance().getService() != null) {
                ballParams.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
            } else {
                ballParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            }
            ballParams.format = PixelFormat.RGBA_8888;
            ballParams.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            ballParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            ballParams.width = size;
            ballParams.height = size;

            android.widget.TextView ballView = new android.widget.TextView(ctx);
            ballView.setText("🎮");
            ballView.setTextSize(26);
            ballView.setGravity(android.view.Gravity.CENTER);
            ballView.setBackgroundColor(0xAA1C1C22);
            ballView.setOnClickListener(v -> {
                try {
                    manager.removeView(ball);
                } catch (Exception ignored) {
                }
                ball = null;
                if (panel != null) {
                    try {
                        manager.addView(panel, panel.getLayoutParams());
                    } catch (Exception ignored) {
                    }
                }
            });
            ball = ballView;
            manager.addView(ball, ballParams);
        } catch (Exception e) {
            AppLog.e(e);
            ball = null;
        }
    }

    /**
     * 在 Activity 中弹出已配对设备选择框，选中后记住目标并连接。
     * 调用前先用 BaseActivity.launcherBluetooth 确保权限。
     */
    public static void showDevicePicker(androidx.fragment.app.FragmentActivity activity) {
        Context ctx = MainApplication.getInstance();
        try {
            Set<BluetoothDevice> devices = controller().bondedDevices();
            if (devices == null || devices.isEmpty()) {
                AppUtil.showDialog(activity, R.string.gamepad_no_bonded, null);
                return;
            }
            String[] names = new String[devices.size()];
            String[] macs = new String[devices.size()];
            int i = 0;
            for (BluetoothDevice device : devices) {
                String name = device.getName();
                names[i] = (name == null ? device.getAddress() : name);
                macs[i] = device.getAddress();
                i++;
            }
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.gamepad_pick_host)
                    .setItems(names, (dialog, which) -> {
                        SettingSaver.CONTROLLER_TARGET_MAC.set(macs[which]);
                        if (!isRunning()) {
                            String err = start(activity, macs[which]);
                            if (err != null) AppUtil.showDialog(activity, err, null);
                        } else {
                            controller().connect(macs[which]);
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        } catch (SecurityException e) {
            AppUtil.showDialog(activity, R.string.permission_setting_bluetooth_desc, null);
        }
    }
}
