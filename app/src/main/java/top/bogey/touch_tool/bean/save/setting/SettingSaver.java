package top.bogey.touch_tool.bean.save.setting;

import android.app.Activity;
import android.app.Application;
import android.graphics.Color;
import android.graphics.Point;

import top.bogey.touch_tool.bean.save.setting.special.AppHideActivityBackground;
import top.bogey.touch_tool.bean.save.setting.special.AppKeepAliveService;
import top.bogey.touch_tool.bean.save.setting.special.AppRunTimes;
import top.bogey.touch_tool.bean.save.setting.special.DynamicColor;
import top.bogey.touch_tool.bean.save.setting.special.DynamicColorOption;
import top.bogey.touch_tool.bean.save.setting.special.NightMode;
import top.bogey.touch_tool.bean.save.setting.special.PermissionExactAlarm;

public class SettingSaver {
    private static SettingSaver instance;

    public static SettingSaver getInstance() {
        synchronized (SettingSaver.class) {
            if (instance == null) {
                instance = new SettingSaver();
            }
        }
        return instance;
    }

    /// 自动记录型

    /// 运行次数
    public final static AppRunTimes APP_RUN_TIMES = new AppRunTimes("APP_RUN_TIMES", 0);
    /// 运行错误
    public final static SettingSave<String> APP_RUNNING_ERROR = new SettingSave<>("APP_RUNNING_ERROR", "");

    /// 悬浮窗位置
    public final static SettingSave<Point> FLOAT_VIEW_POS = new SettingSave<>("FLOAT_VIEW_POS", new Point(0, 0));
    /// 控件选择器选择方式
    public final static SettingSave<Integer> NODE_PICKER_PICK_TYPE = new SettingSave<>("NODE_PICKER_PICK_TYPE", 0);


    /// 应用设置
    /// 服务是否已启用
    public final static SettingSave<Boolean> APP_SERVICE = new SettingSave<>("APP_SERVICE", false);
    /// 是否已显示服务开启提示
    public final static SettingSave<Boolean> SHOW_APP_SERVICE_ENABLE_TIPS = new SettingSave<>("SHOW_APP_SERVICE_ENABLE_TIPS", false);
    /// 隐藏应用后台
    public final static AppHideActivityBackground APP_HIDE_ACTIVITY_BACKGROUND = new AppHideActivityBackground("APP_HIDE_ACTIVITY_BACKGROUND", false);
    /// 前台保活服务
    public final static AppKeepAliveService APP_KEEP_ALIVE_SERVICE = new AppKeepAliveService("APP_KEEP_ALIVE_SERVICE", false);

    /// 权限
    /// 超级用户权限
    public final static SettingSave<Integer> PERMISSION_SUPER_USER = new SettingSave<>("PERMISSION_SUPER_USER", 0);
    /// 通知权限
    public final static SettingSave<Integer> PERMISSION_NOTIFICATION = new SettingSave<>("PERMISSION_NOTIFICATION", 0);
    /// 精确时间权限
    public final static PermissionExactAlarm PERMISSION_EXACT_ALARM = new PermissionExactAlarm("PERMISSION_EXACT_ALARM", false);
    /// 蓝牙权限
    public final static SettingSave<Boolean> PERMISSION_BLUETOOTH = new SettingSave<>("PERMISSION_BLUETOOTH", false);
    public final static SettingSave<Boolean> PERMISSION_STORAGE = new SettingSave<>("PERMISSION_STORAGE", false);
    public final static SettingSave<String> BAIDU_OCR_API_KEY = new SettingSave<>("BAIDU_OCR_API_KEY", "");
    /// 巴法云私钥（云端触发器全局配置，支持逗号/空格分隔多个）
    public final static SettingSave<String> CLOUD_BEMFA_UID = new SettingSave<>("CLOUD_BEMFA_UID", "");

    /** 解析云端触发私钥：单个 uid 兼容旧数据；多个用逗号/顿号/空白分隔 */
    public static java.util.List<String> getBemfaUids() {
        java.util.List<String> list = new java.util.ArrayList<>();
        String raw = CLOUD_BEMFA_UID.get();
        if (raw == null || raw.isEmpty()) return list;
        for (String part : raw.split("[,，、\\s]+")) {
            String uid = part.trim();
            if (!uid.isEmpty()) list.add(uid);
        }
        return list;
    }

    public final static SettingSave<String> BAIDU_OCR_SECRET_KEY = new SettingSave<>("BAIDU_OCR_SECRET_KEY", "");
    /// HID 中继设备地址（ESP32 蓝牙 HID，全局配置）
    public final static SettingSave<String> HID_DEVICE_IP = new SettingSave<>("HID_DEVICE_IP", "");
    public final static SettingSave<Integer> HID_DEVICE_PORT = new SettingSave<>("HID_DEVICE_PORT", 21115);
    /// v1.2.3: 指令走 BLE GATT 直连（不依赖 WiFi）；false = 走 UDP/WiFi
    public final static SettingSave<Boolean> HID_USE_BLE = new SettingSave<>("HID_USE_BLE", false);
    public final static SettingSave<String> HID_BLE_MAC = new SettingSave<>("HID_BLE_MAC", "");
    /// UDP 通道口令（P0-1）：非空时注入到指令 JSON 的 "u" 字段，
    /// 固件（v1.5.17+）校验不匹配即丢弃，防同 WiFi 他人伪造点击；旧固件忽略该字段
    public final static SettingSave<String> HID_UDP_TOKEN = new SettingSave<>("HID_UDP_TOKEN", "");
    /// 定位权限
    public final static SettingSave<Boolean> PERMISSION_LOCATION = new SettingSave<>("PERMISSION_LOCATION", false);

    /// 蓝图编辑器：画布引擎开关与显示/性能选项
    public final static SettingSave<Boolean> BLUEPRINT_CANVAS_ENGINE = new SettingSave<>("BLUEPRINT_CANVAS_ENGINE", true);
    public final static SettingSave<Boolean> BLUEPRINT_SHOW_MINIMAP = new SettingSave<>("BLUEPRINT_SHOW_MINIMAP", true);
    public final static SettingSave<Boolean> BLUEPRINT_TILE_CACHE = new SettingSave<>("BLUEPRINT_TILE_CACHE", true);
    public final static SettingSave<Integer> BLUEPRINT_FLING_GAIN = new SettingSave<>("BLUEPRINT_FLING_GAIN", 1);
    public final static SettingSave<Boolean> BLUEPRINT_RUN_BADGE = new SettingSave<>("BLUEPRINT_RUN_BADGE", true);
    public final static SettingSave<Float> BLUEPRINT_LAST_SCALE = new SettingSave<>("BLUEPRINT_LAST_SCALE", 1.0f);

    /// 任务设置
    /// 自动备份
    public final static SettingSave<Integer> TASK_AUTO_BACKUP = new SettingSave<>("AUTO_BACKUP", 0);
    public final static SettingSave<Integer> TASK_AUTO_BACKUP_TIMES = new SettingSave<>("AUTO_BACKUP_TIMES", 0);
    /// 是否手势轨迹
    public final static SettingSave<Boolean> TASK_GESTURE_TRACE = new SettingSave<>("TASK_GESTURE_TRACE", false);
    /// 是否显示目标标记
    public final static SettingSave<Boolean> TASK_TARGET_MARK = new SettingSave<>("TASK_TARGET_MARK", false);
    /// 是否显示任务运行提示
    public final static SettingSave<Boolean> TASK_RUNNING_TIPS = new SettingSave<>("TASK_RUNNING_TIPS", true);
    /// 是否记录任务详细日志
    public final static SettingSave<Boolean> TASK_DETAIL_LOG = new SettingSave<>("TASK_DETAIL_LOG", true);
    /// 剪贴板监听调试日志（信号捕获/首读补读等明细；关键节点始终记录）
    public final static SettingSave<Boolean> CLIP_DEBUG_LOG = new SettingSave<>("CLIP_DEBUG_LOG", true);
    /// 剪贴板监听模式：0=标准公开监听（不提权），1=Shizuku 反射监听（shell uid 注册系统监听器）
    public final static SettingSave<Integer> CLIP_LISTEN_MODE = new SettingSave<>("CLIP_LISTEN_MODE", 0);
    /// 剪贴板重复内容也触发：同一内容距上次交付超过 3 秒再次复制即重新触发（默认同一内容只触发一次）
    public final static SettingSave<Boolean> CLIP_REPEAT_TRIGGER = new SettingSave<>("CLIP_REPEAT_TRIGGER", false);
    /** 剪贴板历史记录开关：开启后监听交付的内容才写入历史 */
    public final static SettingSave<Boolean> TASK_LOG_FAIL_SCREENSHOT = new SettingSave<>("TASK_LOG_FAIL_SCREENSHOT", false);

    /// 图像识别多尺度档扫描（1.0/0.9/1.1/0.8/1.25 缩放模板梯子）：
    /// 261221 用户实测所有命中都在档1(1.0x)，梯子只拖慢未命中路径 → 默认关闭只扫原尺寸；
    /// DPI/分辨率差异明显的模板识别失败时可手动改 prefs 开回（IMAGE_MULTI_SCALE=true）
    public final static SettingSave<Boolean> IMAGE_MULTI_SCALE = new SettingSave<>("IMAGE_MULTI_SCALE", false);
    /// 识别学习器总开关（默认开）：关闭后热度 ROI / 负样本抑制 / 失败学习 / 阈值建议全部旁路，
    /// 识图退回「不学习」的裸路径（动态 ROI 仅存于内存）。用于 A/B 对比验证学习器贡献：
    /// 改 prefs IMAGE_LEARNER_ENABLE=false 跑同任务对比耗时与命中率
    public final static SettingSave<Boolean> IMAGE_LEARNER_ENABLE = new SettingSave<>("IMAGE_LEARNER_ENABLE", true);
    /// 重试轮匹配缓存（默认开）：画面双指纹（全帧+热点ROI灰度网格）与上轮一致时直接复用上轮识别结论，
    /// 等待重试场景识别段 ~0ms。只有完整执行完的轮次才写缓存（限流/中断/0分异常命中不写），
    /// learnKey/相似度/策略/帧尺寸变化即失效，连续复用≤100次且≤10s。关掉用于 A/B 对比缓存贡献
    public final static SettingSave<Boolean> IMAGE_RETRY_CACHE = new SettingSave<>("IMAGE_RETRY_CACHE", true);
    /// 跟踪代替识别（默认开）：识图卡记住上次命中位置，本轮先只在「上次命中区 2 倍扩展」的
    /// 小 ROI 里匹配（毫秒级），未命中再升级全图扫。UI 元素位置相对固定的任务单卡可从
    /// 10~70ms 降到 <5ms；元素会大幅移动的场景首轮全图、次轮即跟踪上。
    /// 关闭用于 A/B 对比跟踪贡献（改 prefs IMAGE_TRACK_LAST_HIT=false）
    public final static SettingSave<Boolean> IMAGE_TRACK_LAST_HIT = new SettingSave<>("IMAGE_TRACK_LAST_HIT", true);
    /// 热度快扫子开关（默认开）：只关「命中位置热度 ROI 先扫」这一段，负样本学习保留——
    /// A/B 分清学习器贡献结构：热度快扫省的时间 vs 负样本防误点（学习器主开关全关）
    public final static SettingSave<Boolean> IMAGE_LEARNER_HOTROI = new SettingSave<>("IMAGE_LEARNER_HOTROI", true);
    /// ORB 特征点兜底（默认开）：智能链最后一级，对旋转/缩放/形变鲁棒但最贵且是并发踩踏元凶；
    /// 关闭用于统计其真实救回率，救回率低可常关省心
    public final static SettingSave<Boolean> IMAGE_ORB_FALLBACK = new SettingSave<>("IMAGE_ORB_FALLBACK", true);
    /// 并发保险丝档位（存设置 index）：0=限2路(默认,261221 实测标定)/1=关闭(不限流,A/B 复现踩踏)/2=限3路/3=限4路。
    /// 只限「全图模板扫描/特征点匹配」重活，热度 ROI 快扫与帧缓存不占票
    public final static SettingSave<Integer> IMAGE_FUSE_GATE = new SettingSave<>("IMAGE_FUSE_GATE", 0);
    /// GPU (OpenCL) 加速模式（存设置 index）：0=自动(默认,运行时基准探测快才用)/1=强制开(有就跳过基准)/2=强制关(CPU 纯跑,A/B 对比)
    public final static SettingSave<Integer> IMAGE_GPU_MODE = new SettingSave<>("IMAGE_GPU_MODE", 0);
    /// 模板预生成缓存（默认开）：模板的灰度/自动蒙版/ORB 描述子等派生物在 prepareTemplate
    /// 时生成一次（入口异步预热藏进等待窗口），匹配时直接复用；关闭后每次匹配现场重建
    /// （native cache 传 0），用于 A/B 对比预生成缓存的实际贡献，识别段会明显变慢
    public final static SettingSave<Boolean> IMAGE_TPL_CACHE = new SettingSave<>("IMAGE_TPL_CACHE", true);
    /// 分享码图片有损压缩（默认开）：生成分享码时把内嵌 WebP 模板图重编码为 q90，
    /// 实测 32K 字符的码降到 ~12K（-62%）；q90 重编码与 q100 原图的像素平均差 1/255，
    /// NCC 匹配相似度影响 <0.01（阈值 0.8，余量巨大）。关闭则原图直出不再压缩
    public final static SettingSave<Boolean> SHARE_IMAGE_LOSSY = new SettingSave<>("SHARE_IMAGE_LOSSY", true);
    /// 已导入过的分享码指纹列表（逗号分隔 CRC32，最多 50 条，用于重复导入提醒，_46）
    public final static SettingSave<String> SHARE_IMPORT_HISTORY = new SettingSave<>("SHARE_IMPORT_HISTORY", "");
    /// 分享码云端服务地址（部署 relay-worker.js 后的地址，如 https://xxx.workers.dev，留空=长码走分段分享，_46）
    public final static SettingSave<String> SHARE_CLOUD_URL = new SettingSave<>("SHARE_CLOUD_URL", "");

    /// 诊断采集总开关（_61）：关闭后停止取图/识图耗时采样（ShotPerf）与主线程卡顿看门狗（DevDiag），
    /// 诊断卡仍可手动打开查看静态信息，但不产生任何后台开销。默认开。
    public final static SettingSave<Boolean> DIAG_ENABLED = new SettingSave<>("DIAG_ENABLED", true);
    /// 金字塔粗筛档位（存设置 index）：0=自动（默认，K8 优先/小模板退 K4/再退全图直扫），
    /// 1=禁用（全图直扫，最准但最慢），2=强制 K4，3=强制 K8。实测 145px 模板 K8 比直扫快 10 倍、
    /// 结果与直扫完全一致；K4 比 K8 慢 ~40% 但粗筛信号更保真（小模板兜底档）。
    /// 强制档仍保留「模板缩后不足 12px 自动回落直扫」的护栏
    public final static SettingSave<Integer> IMAGE_PYRAMID_K = new SettingSave<>("IMAGE_PYRAMID_K", 0);

    /// 虚拟屏设置
    public final static SettingSave<Integer> TARGET_DISPLAY_ID = new SettingSave<>("TARGET_DISPLAY_ID", 0);
    public final static SettingSave<Boolean> VD_PUBLIC = new SettingSave<>("VD_PUBLIC", false);
    public final static SettingSave<Boolean> VD_AUTO_LAUNCH = new SettingSave<>("VD_AUTO_LAUNCH", false);
    public final static SettingSave<String> VD_AUTO_LAUNCH_PKG = new SettingSave<>("VD_AUTO_LAUNCH_PKG", "");
    public final static SettingSave<Boolean> VD_KEEP_AWAKE = new SettingSave<>("VD_KEEP_AWAKE", true);
    public final static SettingSave<Boolean> VD_PREVIEW_HQ = new SettingSave<>("VD_PREVIEW_HQ", true);
    /// 副屏刷新率实验：0=跟随主屏最高（默认），>0=按指定值建屏（144/165，虚拟屏无物理
    /// 面板，DMS 可能接受超主屏上限的请求；回读校验看注入自检，ROM 不采纳则回落）
    public final static SettingSave<Integer> VD_REFRESH_HZ = new SettingSave<>("VD_REFRESH_HZ", 0);
    /// 关闭副屏时是否同时关闭（force-stop）该屏上的应用：关屏销毁 display 时任务
    /// 默认会被系统迁回主屏（表现为"一关屏应用跑到主屏上了"），开启后改为直接结束应用
    public final static SettingSave<Boolean> VD_CLOSE_STOP_APPS = new SettingSave<>("VD_CLOSE_STOP_APPS", false);
    /// 主屏截图模式：0=智能（优先级：Shizuku 主屏镜像 → 隐藏 captureDisplay 直采 → H.264 帧流 →
    /// 无障碍截屏（1 秒频控）→ shell screencap → 录屏；前级不可用自动落到下一级，默认）；
    /// 1=录屏（MediaProjection，需授权，回退无障碍）；2=无障碍截屏（仅此来源，原始实现）；
    /// 3/4/7=单选通道（仅主屏镜像/仅H.264帧流/仅无障碍1，失败不回退）；
    /// 8=仅隐藏 captureDisplay 直采（失败回退现有 shell raw 截屏）；
    /// 旧存量 5/6（已取消的 shell 截屏/旧隐藏API直取）归位智能档。
    public final static SettingSave<Integer> VD_MAIN_SHOT_MODE = new SettingSave<>("VD_MAIN_SHOT_MODE", 0);
    /// 悬浮预览小窗记住的宽度比例（占主屏宽）与位置；Point(0,0) 表示未保存过
    public final static SettingSave<Float> VD_FLOAT_RATIO = new SettingSave<>("VD_FLOAT_RATIO", 0.52f);
    public final static SettingSave<android.graphics.Point> VD_FLOAT_POS = new SettingSave<>("VD_FLOAT_POS", new android.graphics.Point(0, 0));

    // ===== 运行屏幕全局设置（运行屏幕弹窗里的"设置"入口，覆盖所有任务）=====
    /// 任务运行屏幕为虚拟屏时，建屏后自动显示可拖动的悬浮预览小窗
    public final static SettingSave<Boolean> VD_RUN_FLOAT_WINDOW = new SettingSave<>("VD_RUN_FLOAT_WINDOW", false);
    /// 全局强制注销：开启后所有任务运行结束都销毁本次创建的虚拟屏（覆盖任务的"结束销毁"配置）
    public final static SettingSave<Boolean> VD_RUN_DESTROY_ON_END = new SettingSave<>("VD_RUN_DESTROY_ON_END", false);
    /// 虚拟屏结束（销毁/保留）后，把运行前主屏前台的应用拉回主屏前台
    public final static SettingSave<Boolean> VD_RUN_BACK_TO_MAIN_APP = new SettingSave<>("VD_RUN_BACK_TO_MAIN_APP", true);
    /// 微信读屏兼容：开启前备份的 enabled_accessibility_services 原始值，关闭时据此恢复
    public final static SettingSave<String> VD_TALKBACK_BACKUP = new SettingSave<>("VD_TALKBACK_BACKUP", "");
    /// 副屏守护模式快照：JSON 数组 [{"id":427,"w":900,"h":2160,"dpi":480,"pkg":"..."}]，
    /// 进程被系统杀掉重启后据此自动重建副屏并拉回应用；用户手动关闭副屏时会同步删除条目
    public final static SettingSave<String> VD_SNAPSHOT = new SettingSave<>("VD_SNAPSHOT", "");
    /// 虚拟手柄记住的宿主设备 MAC
    public final static SettingSave<String> CONTROLLER_TARGET_MAC = new SettingSave<>("CONTROLLER_TARGET_MAC", "");
    /// 是否每次重置任务运行日志
    public final static SettingSave<Boolean> TASK_RESET_DETAIL_LOG = new SettingSave<>("TASK_RESET_DETAIL_LOG", false);
    /// 是否启用音量键关闭任务
    public final static SettingSave<Boolean> TASK_VOLUME_KEY_STOP = new SettingSave<>("TASK_VOLUME_KEY_STOP", false);
    /// 定时执行是否被通知栏一键全局暂停（不清配置，恢复后重排全部闹钟）
    public final static SettingSave<Boolean> TIMERS_PAUSED = new SettingSave<>("TIMERS_PAUSED", false);

    /// 蓝图设置
    /// 蓝图是否可编辑
    public final static SettingSave<Boolean> BLUEPRINT_EDITABLE = new SettingSave<>("BLUEPRINT_EDITABLE", true);
    /// 蓝图最后打开的分组
    public final static SettingSave<String> BLUEPRINT_LAST_GROUP = new SettingSave<>("BLUEPRINT_LAST_GROUP", "");
    /// 蓝图连环添加：在动作选择器中连续添加动作并自动连线
    public final static SettingSave<Boolean> BLUEPRINT_CHAIN_ADD = new SettingSave<>("BLUEPRINT_CHAIN_ADD", false);
    /// 常用动作收藏：ActionType.name() 用逗号拼接
    public final static SettingSave<String> ACTION_FAVORITES = new SettingSave<>("ACTION_FAVORITES", "");
    /// 蓝图最后打开的子分组
    public final static SettingSave<String> BLUEPRINT_LAST_SUB_GROUP = new SettingSave<>("BLUEPRINT_LAST_SUB_GROUP", "");
    /// 蓝图卡片搜索展开状态
    public final static SettingSave<Boolean> BLUEPRINT_CARD_SEARCH_EXPAND = new SettingSave<>("BLUEPRINT_CARD_SEARCH_EXPAND", false);
    /// 蓝图卡片默认展开状态
    public final static SettingSave<Integer> BLUEPRINT_CARD_EXPAND_STATE = new SettingSave<>("BLUEPRINT_CARD_EXPAND_STATE", 2);
    /// 蓝图卡片整理时默认间距
    public final static SettingSave<Integer> BLUEPRINT_CARD_ARRANGE_PADDING = new SettingSave<>("BLUEPRINT_CARD_ARRANGE_PADDING", 2);
    /// 蓝图搜索带拼音
    public final static SettingSave<Boolean> BLUEPRINT_SEARCH_WITH_PINYIN = new SettingSave<>("BLUEPRINT_SEARCH_WITH_PINYIN", false);
    /// 蓝图搜索带位置
    public final static SettingSave<Boolean> BLUEPRINT_SEARCH_WITH_POSITION = new SettingSave<>("BLUEPRINT_SEARCH_WITH_POSITION", false);
    /// 蓝图搜索带大小写
    public final static SettingSave<Boolean> BLUEPRINT_SEARCH_WITH_CASE = new SettingSave<>("BLUEPRINT_SEARCH_WITH_CASE", false);
    /// 蓝图搜索带正则
    public final static SettingSave<Boolean> BLUEPRINT_SEARCH_WITH_REGEX = new SettingSave<>("BLUEPRINT_SEARCH_WITH_REGEX", false);

    /// 偏好设置
    /// 小窗优化
    public final static SettingSave<Boolean> FREE_FORM_OPTIMIZE = new SettingSave<>("FREE_FORM_OPTIMIZE", false);
    /// 夜间模式
    public final static NightMode NIGHT_MODE = new NightMode("NIGHT_MODE", 0);
    /// 动态颜色
    public final static DynamicColor DYNAMIC_COLOR = new DynamicColor("DYNAMIC_COLOR", true);
    public final static DynamicColorOption DYNAMIC_COLOR_OPTIONS = new DynamicColorOption("DYNAMIC_COLOR_OPTIONS", Color.BLACK);

    /// 手动执行悬浮窗
    /// 手动执行悬浮窗展开状态
    public final static SettingSave<Boolean> MANUAL_PLAY_VIEW_EXPAND_STATE = new SettingSave<>("MANUAL_PLAY_VIEW_EXPAND_STATE", false);
    /// 手动执行悬浮窗位置
    public final static SettingSave<Point> MANUAL_PLAY_VIEW_POS = new SettingSave<>("MANUAL_PLAY_VIEW_POS", new Point(0, 0));
    /// 手动执行悬浮窗显示时机
    public final static SettingSave<Integer> MANUAL_PLAY_VIEW_SHOW_TYPE = new SettingSave<>("MANUAL_PLAY_VIEW_SHOW_TYPE", 2);
    /// 手动执行悬浮窗按钮暂停/停止
    public final static SettingSave<Integer> MANUAL_PLAY_VIEW_BUTTON_PAUSE_TYPE = new SettingSave<>("MANUAL_PLAY_VIEW_BUTTON_PAUSE_TYPE", 0);
    /// 手动执行悬浮窗按钮长按跳转
    public final static SettingSave<Boolean> MANUAL_PLAY_VIEW_BUTTON_LONG_PRESS_JUMP = new SettingSave<>("MANUAL_PLAY_VIEW_BUTTON_LONG_PRESS_JUMP", false);
    /// 手动执行悬浮窗隐藏策略
    public final static SettingSave<Integer> MANUAL_PLAY_VIEW_HIDE_TYPE = new SettingSave<>("MANUAL_PLAY_VIEW_HIDE_TYPE", 0);
    /// 手动执行悬浮窗是否截屏时隐藏
    public final static SettingSave<Boolean> MANUAL_PLAY_VIEW_HIDE_WHEN_SCREENSHOT = new SettingSave<>("MANUAL_PLAY_VIEW_HIDE_WHEN_SCREENSHOT", false);
    /// 手动执行悬浮窗按钮是否执行时隐藏
    public final static SettingSave<Boolean> MANUAL_PLAY_VIEW_BUTTON_HIDE_WHEN_EXECUTE = new SettingSave<>("MANUAL_PLAY_VIEW_HIDE_WHEN_EXECUTE", false);
    /// 手动执行悬浮窗是否未使用时淡化
    public final static SettingSave<Boolean> MANUAL_PLAY_VIEW_NOT_USED_FADE = new SettingSave<>("MANUAL_PLAY_VIEW_NOT_USED_FADE", true);
    /// 手动执行悬浮窗淡化程度
    public final static SettingSave<Integer> MANUAL_PLAY_VIEW_NOT_USED_FADE_LEVEL = new SettingSave<>("MANUAL_PLAY_VIEW_NOT_USED_FADE_LEVEL", 50);
    /// 手动执行悬浮窗贴边距离
    public final static SettingSave<Integer> MANUAL_PLAY_VIEW_PADDING = new SettingSave<>("MANUAL_PLAY_VIEW_PADDING", 0);
    /// 手动执行悬浮窗按钮宽度
    public final static SettingSave<Integer> MANUAL_PLAY_VIEW_BUTTON_WIDTH = new SettingSave<>("MANUAL_PLAY_VIEW_BUTTON_WIDTH", 1);
    /// 手动执行悬浮窗按钮高度
    public final static SettingSave<Integer> MANUAL_PLAY_VIEW_BUTTON_HEIGHT = new SettingSave<>("MANUAL_PLAY_VIEW_BUTTON_HEIGHT", 1);
    /// 手动执行悬浮窗独立按钮大小
    public final static SettingSave<Integer> MANUAL_PLAY_VIEW_SINGLE_BUTTON_SIZE = new SettingSave<>("MANUAL_PLAY_VIEW_SINGLE_BUTTON_SIZE", 1);
    /// 手动执行悬浮窗收起时宽度
    public final static SettingSave<Integer> MANUAL_PLAY_VIEW_ZOOM_SIZE = new SettingSave<>("MANUAL_PLAY_VIEW_ZOOM_SIZE", 1);
    /// 悬浮窗外观样式：0=经典卡片（默认） 1=半透明 2=幽灵描边
    public final static SettingSave<Integer> MANUAL_PLAY_VIEW_STYLE = new SettingSave<>("MANUAL_PLAY_VIEW_STYLE", 0);

    public void init(Activity activity) {
        APP_HIDE_ACTIVITY_BACKGROUND.handle(activity);
        NIGHT_MODE.handle();
        APP_KEEP_ALIVE_SERVICE.handle(activity);
    }

    public void init(Application application) {
        DYNAMIC_COLOR.handle(application);
    }
}
