# TouchTool HID 固件 v1.5.19（滚轮诊断修正版）

## 文件说明
| 文件 | 用途 |
|---|---|
| `touchtool_hid_v1.5.19.bin` | 应用固件（OTA 升级 / Web 升级用，约 1.34MB） |
| `touchtool_hid_v1.5.19_merged.bin` | 全镜像（含 bootloader+分区表+固件，4MB，USB 线刷用） |
| `main_v1.5.19.cpp` | 对应源码 |

## 本版改动（相对 v1.5.18）
- 修复 `relOk/relFail` 死计数器（原声明后从未递增，`/blelog` 恒 0/0 误导排查）——现取 0x0A 处理前后 `hidSendCount/hidSkipCount` 差值归算 rel 通道通知成败
- 激活抖动（v1.5.18 的 `j` 字段）保持默认开启

## 实滚验证结论（2026-11-19）
- 发送链路已端到端验证正常：`hidSent` 递增（通知全部发出）、`sub rel=1`（主机已订阅滚轮报告）、`hnd abs=43 rel=47`（双报告特征注册无冲突）
- 目标主机忽略 BLE 相对滚轮事件 → 已由 App v112 强制HID 模式**自动降级触摸滑动**兜底，无需再死磕固件

## 本版核心改动（滚轮死磕）
- 0x0A 协议新增 `j` 字段（激活抖动开关，默认开）。
- HID 原生滚轮前先发 `Mouse.move(0,+1)` → 停顿 → `Mouse.move(0,-1)` 激活主机滚轮事件通道。
- 逐格滚动时叠加 ±1px 抖动，防止主机把"静止鼠标"的滚轮通知忽略。
- App 端（v111+）配套：强制 HID 滚轮后截屏校验，未生效会记警告日志。

## 刷入方法

### 方式一：OTA（推荐，已刷过 v1.5.x 的设备）
1. 设备通电后连接它的 WiFi 热点（或同一局域网）。
2. 浏览器打开设备 Web 页 → 固件升级。
3. 选择 `touchtool_hid_v1.5.19.bin` 上传，等待自动重启。

### 方式二：USB 线刷（首次刷机 / OTA 失败）
用 [Flash Download Tool](https://www.espressif.com/en/support/download/other-tools)（ESP32-C3 兼容模式）或 esptool：
```bash
esptool.py --chip esp32c3 --port COMx --baud 921600 write_flash 0x0 touchtool_hid_v1.5.19_merged.bin
```
- 写入地址 0x0（merged 全镜像）。
- 若设备带 BOOT 按键：按住 BOOT 再上电进入下载模式。

## 验证
刷完后串口（115200）或 Web 页 `/blelog` 应显示 `fw=1.5.19`。
配 App v111 及以上，执行 HID 滚轮动作后观察日志是否出现"滚轮校验未生效"警告。
