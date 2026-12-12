package top.bogey.touch_tool.service.controller;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 蓝牙 HID 手柄控制器：用 BluetoothHidDevice 把本机注册为标准游戏手柄设备。
 * 宿主（电脑/平板/电视）蓝牙配对后，本机发出的报告就是标准手柄输入。
 * 报告格式（Report ID 1，共 8 字节）：
 *   [0]=ReportID, [1..4]=X/Y/Z/Rz 轴(int8), [5]=十字帽(低4位)+按键1~4(高4位),
 *   [6]=按键5~12, [7]=按键13~16(低4位，高4位填充)
 */
public class HidGamepadController {
    public interface StateListener {
        void onState(String state);
    }

    private static final byte REPORT_ID = 1;

    /** 标准游戏手柄描述符：4 个 8bit 有符号轴 + 4bit 十字帽 + 16 个独立按键 */
    private static final byte[] DESCRIPTOR = {
            (byte) 0x05, (byte) 0x01, // Usage Page (Generic Desktop)
            (byte) 0x09, (byte) 0x05, // Usage (Game Pad)
            (byte) 0xA1, (byte) 0x01, // Collection (Application)
            (byte) 0x85, (byte) 0x01, //   Report ID (1)
            (byte) 0x09, (byte) 0x01, //   Usage (Pointer)
            (byte) 0xA1, (byte) 0x00, //   Collection (Physical)
            (byte) 0x95, (byte) 0x04, //     Report Count (4)
            (byte) 0x75, (byte) 0x08, //     Report Size (8)
            (byte) 0x15, (byte) 0x81, //     Logical Minimum (-127)
            (byte) 0x25, (byte) 0x7F, //     Logical Maximum (127)
            (byte) 0x09, (byte) 0x30, //     Usage (X)
            (byte) 0x09, (byte) 0x31, //     Usage (Y)
            (byte) 0x09, (byte) 0x32, //     Usage (Z)
            (byte) 0x09, (byte) 0x35, //     Usage (Rz)
            (byte) 0x81, (byte) 0x02, //     Input (Data, Var, Abs)
            (byte) 0xC0,              //   End Collection
            (byte) 0x95, (byte) 0x01, //   Report Count (1)
            (byte) 0x75, (byte) 0x04, //   Report Size (4)
            (byte) 0x15, (byte) 0x00, //   Logical Minimum (0)
            (byte) 0x25, (byte) 0x07, //   Logical Maximum (7)
            (byte) 0x35, (byte) 0x00, //   Physical Minimum (0)
            (byte) 0x46, (byte) 0x3B, (byte) 0x01, // Physical Maximum (315)
            (byte) 0x65, (byte) 0x14, //   Unit (Degrees)
            (byte) 0x09, (byte) 0x39, //   Usage (Hat switch)
            (byte) 0x81, (byte) 0x42, //   Input (Data, Var, Abs, Null State)
            (byte) 0x65, (byte) 0x00, //   Unit (None)
            (byte) 0x05, (byte) 0x09, //   Usage Page (Button)
            (byte) 0x19, (byte) 0x01, //   Usage Minimum (1)
            (byte) 0x29, (byte) 0x10, //   Usage Maximum (16)
            (byte) 0x95, (byte) 0x10, //   Report Count (16)
            (byte) 0x75, (byte) 0x01, //   Report Size (1)
            (byte) 0x15, (byte) 0x00, //   Logical Minimum (0)
            (byte) 0x25, (byte) 0x01, //   Logical Maximum (1)
            (byte) 0x81, (byte) 0x02, //   Input (Data, Var, Abs)
            (byte) 0xC0               // End Collection
    };

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private StateListener listener;

    private volatile BluetoothAdapter adapter;
    private volatile BluetoothHidDevice hidDevice;
    private volatile BluetoothDevice target;
    private volatile boolean registered;
    private volatile String pendingMac;
    private volatile String state = "未启动";

    public HidGamepadController(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setListener(StateListener listener) {
        this.listener = listener;
        listener.onState(state);
    }

    public String getState() {
        return state;
    }

    /** 已与宿主建立 HID 连接 */
    public boolean isConnected() {
        BluetoothDevice device = target;
        return registered && device != null;
    }

    /** 已配对的宿主设备列表。无蓝牙/无权限返回 null。 */
    public java.util.Set<BluetoothDevice> bondedDevices() {
        BluetoothAdapter btAdapter = adapter;
        if (btAdapter == null) {
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            if (manager != null) btAdapter = manager.getAdapter();
        }
        if (btAdapter == null || !btAdapter.isEnabled()) return null;
        try {
            return btAdapter.getBondedDevices();
        } catch (SecurityException e) {
            return null;
        }
    }

    /** 注册为 HID 设备。蓝牙未开启或无适配器时直接置错误状态。 */
    public void register() {
        if (hidDevice != null) return;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        if (manager == null || manager.getAdapter() == null) {
            setState("本机没有蓝牙");
            return;
        }
        adapter = manager.getAdapter();
        if (!adapter.isEnabled()) {
            setState("蓝牙未开启");
            return;
        }
        setState("注册中…");
        adapter.getProfileProxy(context, new BluetoothProfile.ServiceListener() {
            @Override
            public void onServiceConnected(int profile, BluetoothProfile proxy) {
                hidDevice = (BluetoothHidDevice) proxy;
                BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings(
                        "TouchTool Pad", "TouchTool Virtual Gamepad", "TouchTool",
                        BluetoothHidDevice.SUBCLASS2_GAMEPAD, DESCRIPTOR);
                try {
                    hidDevice.registerApp(sdp, null, null, executor, new BluetoothHidDevice.Callback() {
                        @Override
                        public void onAppStatusChanged(BluetoothDevice pluggingDevice, boolean registered) {
                            if (!registered) return;
                            HidGamepadController.this.registered = true;
                            setState("已注册，等待连接宿主");
                            {
                                String mac = pendingMac;
                                if (mac != null && !mac.isEmpty()) {
                                    pendingMac = null;
                                    String err = connect(mac);
                                    if (err != null) setState(err);
                                }
                            }
                        }

                        @Override
                        public void onConnectionStateChanged(BluetoothDevice device, int connectionState) {
                            if (connectionState == BluetoothProfile.STATE_CONNECTED) {
                                target = device;
                                String name = device.getName();
                                setState("已连接 " + (name == null ? device.getAddress() : name));
                            } else if (connectionState == BluetoothProfile.STATE_DISCONNECTED) {
                                if (device != null && device.equals(target)) {
                                    target = null;
                                    setState("已断开，等待重连");
                                }
                            }
                        }

                        @Override
                        public void onVirtualCableUnplug(BluetoothDevice device) {
                            if (device != null && device.equals(target)) {
                                target = null;
                                setState("被宿主中断");
                            }
                        }
                    });
                } catch (Exception e) {
                    hidDevice = null;
                    setState("注册失败：" + e.getMessage());
                }
            }

            @Override
            public void onServiceDisconnected(int profile) {
                hidDevice = null;
                registered = false;
                setState("蓝牙服务断开");
            }
        }, BluetoothProfile.HID_DEVICE);
    }

    /** 连接已配对的宿主设备。返回 null 表示请求已发出。 */
    public String connect(String mac) {
        BluetoothHidDevice hid = hidDevice;
        BluetoothAdapter btAdapter = adapter;
        if (hid == null || !registered || btAdapter == null) {
            pendingMac = mac;
            return null;
        }
        try {
            BluetoothDevice device = btAdapter.getRemoteDevice(mac);
            target = device;
            setState("连接中…");
            return hid.connect(device) ? null : "连接请求被系统拒绝";
        } catch (IllegalArgumentException e) {
            return "无效的设备地址";
        }
    }

    /** 发送一份完整手柄报告。x/y/z/rz 取值 -127~127，hat 0~7(8=居中)，pressed 为按下的按键编号(1~16)。 */
    public void sendReport(int x, int y, int z, int rz, int hat, int[] pressed) {
        BluetoothHidDevice hid = hidDevice;
        BluetoothDevice device = target;
        if (hid == null || device == null || !registered) return;
        byte[] report = new byte[8];
        report[0] = REPORT_ID;
        report[1] = (byte) x;
        report[2] = (byte) y;
        report[3] = (byte) z;
        report[4] = (byte) rz;
        int buttons = 0;
        for (int btn : pressed) {
            if (btn >= 1 && btn <= 16) buttons |= 1 << (btn - 1);
        }
        report[5] = (byte) ((hat & 0x0F) | ((buttons & 0x0F) << 4));
        report[6] = (byte) ((buttons >> 4) & 0xFF);
        report[7] = (byte) ((buttons >> 12) & 0x0F);
        try {
            hid.sendReport(device, REPORT_ID, report);
        } catch (Exception ignored) {
        }
    }

    public void release() {
        BluetoothHidDevice hid = hidDevice;
        BluetoothAdapter btAdapter = adapter;
        try {
            if (hid != null) {
                hid.unregisterApp();
                if (btAdapter != null) btAdapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid);
            }
        } catch (Exception ignored) {
        }
        hidDevice = null;
        registered = false;
        target = null;
        pendingMac = null;
        setState("已停止");
    }

    private void setState(String newState) {
        state = newState;
        StateListener l = listener;
        if (l != null) mainHandler.post(() -> l.onState(newState));
    }
}
