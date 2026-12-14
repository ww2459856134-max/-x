package top.bogey.touch_tool.ui.display;

import android.graphics.Bitmap;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.ImageView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.textview.MaterialTextView;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.display.MirrorDisplaySession;
import top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager;

/**
 * 虚拟屏预览页（v1）：ImageReader 抓帧 → ImageView 显示，点击反算坐标后 input -d 注入。
 * 帧率受 Bitmap 拷贝限制，先保证链路通，后续再换 SurfaceTexture + GL。
 */
public class VirtualMirrorActivity extends AppCompatActivity {
    public static final String EXTRA_DISPLAY_ID = "extra_display_id";
    // 创建新会话时用的默认尺寸；附着已有会话时会改成该会话的真实尺寸
    private int displayWidth = 720;
    private int displayHeight = 1280;
    private static final int DPI = 320;

    private MirrorDisplaySession session;
    private int attachedDisplayId = -1;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextureView imageView;
    /** 帧路径回退显示：直渲不可用的 ROM 上仍用 ImageReader + Bitmap 绘制 */
    private FrameView frameView;
    /** 直渲模式：虚拟屏输出直接切到预览 SurfaceTexture，零拷贝 120fps */
    private volatile boolean directRender = false;
    /** 直渲使用的 SurfaceTexture Surface：切回 ImageReader 时要重新切回来 */
    private Surface previewSurface;
    /** 父容器未 layout 时挂起的 fitCenter 布局回调标志，防重复 post */
    private boolean fitLayoutPending = false;
    /** 直渲的 SurfaceTexture：建屏完成后要按真实分辨率重设 buffer（available 可能早于建屏） */
    private SurfaceTexture previewTexture;
    private MaterialTextView statusView;
    private MaterialTextView placeholder;
    private int frames = 0;
    private long fpsWindowStart = 0L;
    private int fps = 0;
    private Bitmap lastBitmap;
    // 最后一次点按的副屏坐标（"弹键盘"重放用）与输入法可见性（主屏侧 insets 监听）
    private int lastTapX = -1;
    private int lastTapY = -1;
    private volatile boolean imeVisible = false;
    private long lastAutoRescueMs = 0L;
    private long lastA11yHintMs = 0L;
    // 最近一次副屏触摸时间：输入框兜底检测的触发门槛（主动收键盘不算副屏触摸）
    private volatile long lastTouchMs = 0L;
    private int rescueFails = 0;
    private volatile boolean imeWatchRunning = false;
    private volatile boolean watchStopped = false;
    // 监视循环的实时诊断状态，拼在预览页状态栏末尾，方便定位"该修没修"卡在哪一环
    private volatile String imeDiag = "";
    /** 上次状态栏刷新时间：即时刷新节流用。 */
    private long lastStatusRefresh = 0L;
    private boolean statusTickRunning = false;

    /**
     * 状态栏秒级心跳：与帧回调解耦。副屏静止时系统不出新帧（showFrame 不被调用），
     * 状态栏若靠帧回调驱动就会永远停在"等待画面…"——v40 优化 #5 引入的回归，v41 修复。
     */
    private final Runnable statusTick = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || watchStopped) return;
            updateStatusText();
            checkDirectRenderHealth();
            mainHandler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_virtual_mirror);

        // 底部按键避让系统导航条：内容列垫上导航条高度的 padding，
        // 否则最下面一排按钮（返回/主页/多任务）被裁掉半截
        android.view.ViewGroup contentRoot = findViewById(R.id.contentRoot);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(contentRoot, (v, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars()
                            | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            v.setPadding(0, 0, 0, bars.bottom);
            return insets;
        });

        com.google.android.material.appbar.MaterialToolbar toolBar = findViewById(R.id.toolBar);
        toolBar.setNavigationOnClickListener(v -> finish());
        // 低频/破坏性操作收进右上角 ⋮ 菜单：画质、悬浮窗、关闭副屏
        toolBar.inflateMenu(R.menu.menu_virtual_mirror);
        toolBar.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_resize) {
                showResizeDialog();
            } else if (id == R.id.action_fps) {
                showFpsDialog();
            } else if (id == R.id.action_refresh_hz) {
                showRefreshHzDialog();
            } else if (id == R.id.action_lifetime) {
                showLifetimeDialog();
            } else if (id == R.id.action_guard) {
                showGuardDialog();
            } else if (id == R.id.action_quality) {
                // AQ3：预览画质档位切换（高清=120fps 帧率上限 / 流畅=30fps 省电更稳）
                boolean toHq = !top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_PREVIEW_HQ.get();
                top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_PREVIEW_HQ.set(toHq);
                setupPreviewBuffer();
                Toast.makeText(this, toHq ? "预览画质：高清（120fps）" : "预览画质：流畅（30fps 更省电）", Toast.LENGTH_SHORT).show();
            } else if (id == R.id.action_fps_diag) {
                showFpsDiag();
            } else if (id == R.id.action_jank_diag) {
                showJankDiag();
            } else if (id == R.id.action_float) {
                // 悬浮窗模式：把画面缩成可拖动小窗（Service 会等本页退场后接管直渲 Surface）
                int fid = attachedDisplayId;
                if (fid > 0 && top.bogey.touch_tool.service.display.VirtualFloatController.show(fid)) finish();
            } else if (id == R.id.action_close) {
                if (attachedDisplayId > 0) {
                    new Thread(() -> ShizukuVirtualDisplayManager.closeDisplayManual(attachedDisplayId), "vd-stop").start();
                }
                mainHandler.postDelayed(this::finish, 300L);
            }
            return true;
        });

        imageView = findViewById(R.id.imgScreen);
        frameView = findViewById(R.id.imgFrame);
        statusView = findViewById(R.id.txtStatus);
        placeholder = findViewById(R.id.txtPlaceholder);
        // 状态栏秒级心跳与帧回调解耦：副屏静止无新帧时状态栏也要照常显示/更新
        startStatusTick();
        // 直渲监听：SurfaceTexture 可用后把虚拟屏输出切到预览 Surface（120fps 零拷贝）
        imageView.setSurfaceTextureListener(directRenderListener);
        // 触摸挂到两个显示通道上，统一反算副屏坐标
        android.view.View.OnTouchListener touchHandler = (v, event) -> handleTouch(v, event);
        imageView.setOnTouchListener(touchHandler);
        frameView.setOnTouchListener(touchHandler);

        findViewById(R.id.btnInput).setOnClickListener(v -> showTextInputDialog());
        // 导航三键：注入 keyevent，应用内返回失效/退出应用的兜底操作
        findViewById(R.id.btnBack).setOnClickListener(v -> pressKey(4)); // KEYCODE_BACK
        // 副屏没有系统桌面（MIUI 桌面单实例钉死主屏），系统 HOME 在副屏上无效——
        // 「主页」改为打开自家副屏桌面（应用图标网格，点图标在本屏打开应用）
        findViewById(R.id.btnHome).setOnClickListener(v -> openVdHome());
        // 监听输入法可见性：弹键盘修复后用它在主屏侧判断是否弹出来了
        getWindow().getDecorView().setOnApplyWindowInsetsListener((v, insets) -> {
            imeVisible = insets.isVisible(android.view.WindowInsets.Type.ime());
            return v.onApplyWindowInsets(insets);
        });

        startSession();
    }

    /** AQ1：热调分辨率——虚拟屏尺寸跟随 Surface 热替换，不重建屏；DPI 保持原值。 */
    private void showResizeDialog() {
        ShizukuVirtualDisplayManager.Session session = attachedDisplayId > 0
                ? ShizukuVirtualDisplayManager.getSession(attachedDisplayId) : null;
        if (session == null) {
            Toast.makeText(this, "副屏不存在或已关闭", Toast.LENGTH_SHORT).show();
            return;
        }
        android.widget.EditText et = new android.widget.EditText(this);
        et.setSingleLine(true);
        et.setText(session.width + "x" + session.height);
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("调清晰度：副屏 #" + session.displayId)
                .setMessage("输入新分辨率（宽x高），热切换不闪退。DPI 保持原值；预览会短暂断流，稍候自动恢复。")
                .setView(et)
                .setNegativeButton("取消", null)
                .setPositiveButton("应用", (d, w) -> {
                    String s = et.getText().toString().trim().toLowerCase();
                    if (!s.matches("\\d+x\\d+")) {
                        Toast.makeText(this, "格式不对：填 宽x高", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    int nw = Integer.parseInt(s.split("x")[0]);
                    int nh = Integer.parseInt(s.split("x")[1]);
                    if (nw < 120 || nh < 120 || nw > 4096 || nh > 4096) {
                        Toast.makeText(this, "数值超出范围（120~4096）", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    ShizukuVirtualDisplayManager.async(this, (ok, error) -> {
                        if (error != null || Boolean.FALSE.equals(ok)) {
                            Toast.makeText(this, "热调失败：" + (error == null ? "未知错误" : error), Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(this, "已切换为 " + nw + "×" + nh + "（DPI " + session.dpi + " 不变）", Toast.LENGTH_SHORT).show();
                        }
                    }, () -> {
                        String err = session.mirror.resizeTo(nw, nh);
                        if (err == null || err.isEmpty()) {
                            // M1：热调成功后同步 Session 元数据，否则触摸映射仍用旧尺寸
                            session.updateSize(nw, nh);
                            mainHandler.post(() -> {
                                displayWidth = nw;
                                displayHeight = nh;
                                if (previewTexture != null) previewTexture.setDefaultBufferSize(nw, nh);
                                applyFitTransform(imageView.getWidth(), imageView.getHeight());
                                setupPreviewBuffer();
                                updateStatusText();
                            });
                            return true;
                        }
                        throw new IllegalStateException(err);
                    });
                })
                .show();
    }

    /** 副屏停留时长可选值（分钟，0 = 不关闭）。 */
    private static final int[] LIFETIME_OPTIONS = {0, 5, 15, 30, 60, 120, 240};

    private String lifetimeLabel(int minutes) {
        if (minutes <= 0) return "不关闭";
        if (minutes < 60) return minutes + " 分钟";
        int h = minutes / 60, m = minutes % 60;
        return m == 0 ? h + " 小时" : h + " 小时 " + m + " 分钟";
    }

    /** 每块副屏单独设置停留时长：到期自动关闭注销本屏，改完立即重新倒计时。 */
    private void showLifetimeDialog() {
        ShizukuVirtualDisplayManager.Session session = attachedDisplayId > 0
                ? ShizukuVirtualDisplayManager.getSession(attachedDisplayId) : null;
        if (session == null) {
            Toast.makeText(this, "副屏不存在或已关闭", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = new String[LIFETIME_OPTIONS.length];
        for (int i = 0; i < LIFETIME_OPTIONS.length; i++) items[i] = lifetimeLabel(LIFETIME_OPTIONS[i]);
        int checked = 0;
        for (int i = 0; i < LIFETIME_OPTIONS.length; i++) if (LIFETIME_OPTIONS[i] == session.autoCloseMin) checked = i;
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("副屏 #" + attachedDisplayId + " 停留时长（到期自动关闭）")
                .setSingleChoiceItems(items, checked, (dialog, which) -> {
                    dialog.dismiss();
                    session.autoCloseMin = LIFETIME_OPTIONS[which];
                    ShizukuVirtualDisplayManager.scheduleAutoClose(attachedDisplayId);
                    Toast.makeText(this, session.autoCloseMin > 0
                            ? "副屏 #" + attachedDisplayId + " " + lifetimeLabel(session.autoCloseMin) + "后自动关闭"
                            : "副屏 #" + attachedDisplayId + " 已设为不自动关闭", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 回驻守护开关：副屏应用被主屏抢占后，检测到它不在任何前台时自动 move-task 原样搬回（状态不丢）。 */
    private void showGuardDialog() {
        ShizukuVirtualDisplayManager.Session session = attachedDisplayId > 0
                ? ShizukuVirtualDisplayManager.getSession(attachedDisplayId) : null;
        if (session == null) {
            Toast.makeText(this, "副屏不存在或已关闭", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = {"关闭（默认）", "开启：被主屏抢占后自动搬回副屏"};
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("副屏 #" + attachedDisplayId + " 回驻守护\n当前：" + (session.residentGuard ? "已开启" : "关闭"))
                .setSingleChoiceItems(items, session.residentGuard ? 1 : 0, (dialog, which) -> {
                    dialog.dismiss();
                    session.residentGuard = which == 1;
                    // 开关状态写进快照：副屏守护重建新会话后自动带上，不再丢失
                    ShizukuVirtualDisplayManager.snapshotSetGuard(session.width, session.height, session.dpi, session.residentGuard);
                    ShizukuVirtualDisplayManager.ensureResidentGuard();
                    Toast.makeText(this, session.residentGuard
                            ? "已开启：应用被主屏抢占且不在前台时，自动搬回副屏（应用状态不丢）"
                            : "已关闭回驻守护", Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** AQ4：副屏独立帧率——挂机屏 30 省电，操作屏 120 流畅。 */
    private void showRefreshHzDialog() {
        int current = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_REFRESH_HZ.get();
        String[] options = {"跟随主屏最高（120）", "144 Hz（实验）", "165 Hz（实验）"};
        int[] values = {0, 144, 165};
        int checked = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == current) checked = i;

        // Material 对话框 setMessage + setSingleChoiceItems 同用时选项列表会被吞掉，改用自定义视图承载说明+选项
        float density = getResources().getDisplayMetrics().density;
        int padH = (int) (24 * density);
        int padV = (int) (12 * density);

        android.widget.LinearLayout container = new android.widget.LinearLayout(this);
        container.setOrientation(android.widget.LinearLayout.VERTICAL);

        android.widget.TextView msg = new android.widget.TextView(this);
        msg.setText("虚拟屏没有物理面板，DMS 生成显示模式时可能接受超过主屏上限的刷新率。选择后需关闭并重建副屏生效，管理页「注入自检」可看建屏回读校验（显示实际模式）。ROM 不采纳时回落默认。");
        msg.setTextSize(14);
        msg.setPadding(padH, padV, padH, padV / 2);
        container.addView(msg);

        android.widget.ListView list = new android.widget.ListView(this);
        list.setChoiceMode(android.widget.ListView.CHOICE_MODE_SINGLE);
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(this,
                android.R.layout.simple_list_item_single_choice, options);
        list.setAdapter(adapter);
        list.setItemChecked(checked, true);
        list.setOnItemClickListener((parent, view, position, id) -> {
            top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_REFRESH_HZ.set(values[position]);
            Toast.makeText(this, "已选 " + options[position] + "——关闭副屏后重建生效", Toast.LENGTH_LONG).show();
            if (refreshHzDialogRef != null && refreshHzDialogRef.get() != null) refreshHzDialogRef.get().dismiss();
        });
        android.widget.LinearLayout.LayoutParams listParams = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        listParams.setMargins(padH, 0, padH, padV);
        list.setLayoutParams(listParams);
        container.addView(list);

        androidx.appcompat.app.AlertDialog dialog = new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("副屏刷新率（实验）")
                .setView(container)
                .setNegativeButton("取消", null)
                .show();
        refreshHzDialogRef = new java.lang.ref.WeakReference<>(dialog);
    }

    private java.lang.ref.WeakReference<androidx.appcompat.app.AlertDialog> refreshHzDialogRef;

    private void showFpsDialog() {
        ShizukuVirtualDisplayManager.Session session = attachedDisplayId > 0
                ? ShizukuVirtualDisplayManager.getSession(attachedDisplayId) : null;
        if (session == null) {
            Toast.makeText(this, "副屏不存在或已关闭", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] options = {"不限（120）", "90 fps", "60 fps", "30 fps", "15 fps（最省电）"};
        int[] values = {0, 90, 60, 30, 15};
        int checked = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == session.mirror.getFpsCap()) checked = i;
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("副屏 #" + session.displayId + " 帧率")
                .setSingleChoiceItems(options, checked, (d, which) -> {
                    session.mirror.setFpsCap(values[which]);
                    Toast.makeText(this, "副屏 #" + session.displayId + " 帧率已设为 " + (values[which] == 0 ? "不限" : values[which] + " fps"), Toast.LENGTH_SHORT).show();
                    d.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 触摸反算：把预览视图坐标换算成副屏坐标。
     * 直渲模式下 TextureView 布局与副屏同比例（布局级 fitCenter），直接线性映射；
     * 帧回退模式用 FrameView 的图像显示矩形；两者都不可用时按线性拉伸兜底。
     */
    private boolean handleTouch(View source, MotionEvent event) {
        float fx, fy;
        if (directRender && source == imageView) {
            fx = event.getX() / Math.max(1, imageView.getWidth());
            fy = event.getY() / Math.max(1, imageView.getHeight());
        } else if (source == frameView) {
            RectF rect = frameView.imageRect();
            fx = (event.getX() - rect.left) / rect.width();
            fy = (event.getY() - rect.top) / rect.height();
        } else {
            fx = event.getX() / Math.max(1, source.getWidth());
            fy = event.getY() / Math.max(1, source.getHeight());
        }
        fx = Math.max(0f, Math.min(1f, fx));
        fy = Math.max(0f, Math.min(1f, fy));
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                touchDown(fx, fy);
                lastMoveTs = 0L;
            }
            case MotionEvent.ACTION_MOVE -> {
                long now = System.currentTimeMillis();
                // #2：节流 24ms→8ms。24ms 只覆盖 41 次/秒，超过一半 vsync 没有移动事件，
                // 滚动跟手慢半拍；注入走反射 injectInputEvent 单次 <2ms，8ms 扛得住
                if (now - lastMoveTs >= 8L) {
                    lastMoveTs = now;
                    touchMove(fx, fy);
                }
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touchUp(fx, fy);
            default -> {
            }
        }
        return true;
    }

    private final Object pendingLock = new Object();
    private Bitmap pendingFrame;
    private boolean drawScheduled = false;

    /** 每帧只画最新一张，避免 UI 线程排队积压。 */
    private void drainFrame() {
        Bitmap bitmap;
        synchronized (pendingLock) {
            bitmap = pendingFrame;
            pendingFrame = null;
            drawScheduled = false;
        }
        if (bitmap != null) showFrame(bitmap);
    }

    private final MirrorDisplaySession.FrameListener frameListener = new MirrorDisplaySession.FrameListener() {
        @Override
        public void onFrame(Bitmap bitmap, long timestampMs) {
            // 页面已销毁：立即停手——Surface 销毁后仍发起绘制/重建会在 RenderThread
            // 上触发 'drawRenderNode called on a context with no surface' SIGABRT
            if (isFinishing() || isDestroyed()) return;
            // P2：帧线程硬件 Canvas 直绘（悬浮窗 v97 同款）——预览不再占用主线程，
            // 主屏繁忙时预览滑动也不掉帧。老系统（API<23 / Surface 失效）兜底走
            // FrameView 主线程路径（safeCopy 每帧 ~10ms，帧率上限约 55fps）
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                Surface s = previewSurface;
                if (s == null || !s.isValid()) s = rebuildPreviewSurface();
                if (s != null && s.isValid()) {
                    drawFrameHardware(bitmap);
                    return;
                }
            }
            Bitmap toRecycle = null;
            boolean schedule;
            // F1：帧位图所有权已收口到 MirrorDisplaySession（分发完统一回收），
            // 本路径异步上屏，必须拷贝一份软件位图持有，原件交给池回收
            Bitmap kept;
            try {
                // 硬件位图禁止 Bitmap.copy（RenderThread 异步回读 vs 源回收竞态，实测 SIGABRT）
                kept = MirrorDisplaySession.safeCopy(bitmap);
            } catch (Throwable t) {
                kept = null;
            }
            if (kept == null) return;
            synchronized (pendingLock) {
                if (pendingFrame != null && pendingFrame != kept) toRecycle = pendingFrame;
                pendingFrame = kept;
                schedule = !drawScheduled;
                drawScheduled = true;
            }
            if (toRecycle != null) toRecycle.recycle();
            if (schedule) mainHandler.post(VirtualMirrorActivity.this::drainFrame);
        }

        @Override
        public void onError(String message) {
            mainHandler.post(() -> statusView.setText("失败：" + message));
        }
    };

    private final android.graphics.Rect hwDst = new android.graphics.Rect();

    /** 每帧预览绘制耗时统计（帧线程，仅取时间戳，开销可忽略）：诊断瓶颈用。 */
    private long drawCostSum = 0L;
    private long drawCostMax = 0L;
    private int drawCostCount = 0;

    private long drawCostAvgMs() {
        return drawCostCount > 0 ? drawCostSum / drawCostCount : 0;
    }

    private void resetDrawCost() {
        drawCostSum = 0;
        drawCostMax = 0;
        drawCostCount = 0;
    }

    // ===== 卡顿诊断：松手惯性滑动段的三层节拍采样 =====
    // 层1 会话出帧（帧线程）层2 TextureView 上屏（UI 线程消费）层3 主屏 vsync（Choreographer）
    /** 卡顿诊断采样开关：开着时 onDirectFrame 记录上屏间隔。 */
    private volatile boolean jankSampling = false;
    private long jankTexLastTs = 0L;
    private final java.util.ArrayList<Integer> jankTexGaps = new java.util.ArrayList<>();
    private final java.util.ArrayList<Integer> jankVsyncGaps = new java.util.ArrayList<>();
    private final java.util.ArrayList<Long> jankTexTs = new java.util.ArrayList<>();
    private final java.util.ArrayList<Long> jankVsyncTs = new java.util.ArrayList<>();
    /** 松手（注入 UP）时刻，elapsedRealtime 时钟——分段对比松手前后节拍用。 */
    private volatile long jankTouchUpRealtime = 0L;
    /** 缓存拷贝交互暂停的节流时间戳：滑动中每 300ms 推一次 pauseCacheFor(1500)。 */
    private long lastCachePausePushTs = 0L;
    private volatile boolean jankVsyncActive = false;

    /** P2：帧线程硬件 Canvas 直绘预览——帧位图直接 GPU blit 到 TextureView，零拷贝、
     *  不进主线程；directRender 标志在首帧绘制成功后置位（复用触摸映射的 imageView 分支）。 */
    private void drawFrameHardware(Bitmap bitmap) {
        android.view.Surface s = previewSurface;
        if (s == null || !s.isValid() || bitmap == null || bitmap.isRecycled()) return;
        long costStart = android.os.SystemClock.elapsedRealtime();
        try {
            android.graphics.Canvas canvas = s.lockHardwareCanvas();
            if (canvas == null) canvas = s.lockCanvas(new android.graphics.Rect());
            if (canvas == null) return;
            try {
                int cw = canvas.getWidth(), ch = canvas.getHeight();
                int bw = bitmap.getWidth(), bh = bitmap.getHeight();
                // 等比缩放居中：避免全幅拉伸的隐式重采样；完全等比时跳过黑底填充
                float scale = Math.min(cw / (float) bw, ch / (float) bh);
                int dw = (int) (bw * scale), dh = (int) (bh * scale);
                int ox = (cw - dw) / 2, oy = (ch - dh) / 2;
                hwDst.set(ox, oy, ox + dw, oy + dh);
                if (dw != cw || dh != ch) canvas.drawColor(android.graphics.Color.BLACK);
                canvas.drawBitmap(bitmap, null, hwDst, null);
            } finally {
                s.unlockCanvasAndPost(canvas);
            }
            long cost = android.os.SystemClock.elapsedRealtime() - costStart;
            if (drawCostCount < 60) { // 采样最近约 60 帧，满了停表等诊断读取后重置
                drawCostSum += cost;
                if (cost > drawCostMax) drawCostMax = cost;
                drawCostCount++;
            }
            frames++;
            long now = System.currentTimeMillis();
            if (fpsWindowStart == 0L) fpsWindowStart = now;
            if (now - fpsWindowStart >= 1000L) {
                fps = (int) (frames * 1000L / (now - fpsWindowStart));
                frames = 0;
            }
            if (!directRender) {
                directRender = true;
                mainHandler.post(() -> {
                    frameView.setVisibility(View.INVISIBLE);
                    imageView.setVisibility(View.VISIBLE);
                    placeholder.setVisibility(View.GONE);
                    placeholder.setText("等待画面…");
                    refreshStatusNow();
                });
            }
        } catch (Throwable ignored) {
        }
    }

    private void startSession() {
        int displayId = getIntent().getIntExtra(EXTRA_DISPLAY_ID, -1);
        if (displayId > 0) {
            // 附着到管理页里已经建好的会话
            ShizukuVirtualDisplayManager.Session existing = ShizukuVirtualDisplayManager.getSession(displayId);
            // 守护模式：进程被杀重启后 displayId 会变，按尺寸兜底找守护恢复出来的新屏，
            // 避免预览页自己再建一块重复屏
            if (existing == null) {
                java.util.List<ShizukuVirtualDisplayManager.Session> alive = ShizukuVirtualDisplayManager.listSessions();
                if (alive.size() == 1) {
                    existing = alive.get(0);
                } else {
                    for (ShizukuVirtualDisplayManager.Session s : alive) {
                        if (s.width == displayWidth && s.height == displayHeight) {
                            existing = s;
                            break;
                        }
                    }
                }
                if (existing != null) {
                    attachedDisplayId = existing.displayId;
                    Toast.makeText(this, "副屏已由守护模式重建，预览已切换到 #" + existing.displayId, Toast.LENGTH_LONG).show();
                }
            }
            if (existing != null) {
                session = existing.mirror;
                attachedDisplayId = existing.displayId;
                displayWidth = existing.width;
                displayHeight = existing.height;
                // 管理页为了缩略图把帧率压到 1fps，进预览要调回来（高清档=120fps）
                session.setFrameListener(frameListener);
                setupPreviewBuffer();
                statusView.setText("已附着副屏 #" + existing.displayId + "，等待画面…");
                startImeWatch();
                updateStatusText();
                // 会话已附着、displayWidth 已是真实分辨率：同步直渲 buffer 并切直渲
                // （TextureView 的 available 可能早于本调用，buffer 当时按默认值设置）
                mainHandler.post(() -> {
                    setupPreviewBuffer();
                    if (previewSurface != null && imageView.isAvailable()) switchToPreview();
                });
                // 副屏静止时系统不出新帧，先立即显示缓存的最近一帧，避免一直"等待画面"
                android.graphics.Bitmap cached = session.getLastFrame();
                if (cached != null && !directRender) {
                    if (android.os.Build.VERSION.SDK_INT >= 23
                            && previewSurface != null && previewSurface.isValid()) {
                        drawFrameHardware(cached);
                    } else {
                        showFrame(cached);
                    }
                }
                return;
            }
        }
        statusView.setText("正在建屏（" + displayWidth + "×" + displayHeight + "）…");
        new Thread(() -> {
            try {
                int id = ShizukuVirtualDisplayManager.createDisplay(displayWidth + "x" + displayHeight + "/" + DPI);
                ShizukuVirtualDisplayManager.Session created = ShizukuVirtualDisplayManager.getSession(id);
                if (created == null) {
                    mainHandler.post(() -> statusView.setText("建屏失败"));
                    return;
                }
                session = created.mirror;
                attachedDisplayId = id;
                session.setFrameListener(frameListener);
                setupPreviewBuffer();
                // 不再自动拉起应用：ActivityOptions 被 ROM 忽略时会把应用开到主屏，
                // 表现为“一打开就跳到设置页”。改为提示用户从管理页启动应用。
                startImeWatch();
                // 建屏完成：把直渲 buffer 按真实分辨率重设并切直渲
                // （TextureView available 早于建屏，此前 buffer 尺寸是错的）
                mainHandler.post(() -> {
                    setupPreviewBuffer();
                    if (previewSurface != null && imageView.isAvailable()) switchToPreview();
                });
            } catch (Throwable throwable) {
                mainHandler.post(() -> statusView.setText("失败：" + throwable.getMessage()));
            }
        }, "vd-start").start();
    }

    private void showFrame(Bitmap bitmap) {
        if (isFinishing() || isDestroyed()) {
            bitmap.recycle();
            return;
        }
        lastBitmap = bitmap;
        frameView.setFrame(bitmap);
        placeholder.setVisibility(android.view.View.GONE);
        placeholder.setText("等待画面…");

        frames++;
        long now = System.currentTimeMillis();
        if (fpsWindowStart == 0L) fpsWindowStart = now;
        // 只做 fps 统计；状态栏文本由秒级心跳（statusTick）刷新，与帧回调解耦
        if (now - fpsWindowStart >= 1000L) {
            fps = (int) (frames * 1000L / (now - fpsWindowStart));
            frames = 0;
            fpsWindowStart = now;
        }
    }

    /** 状态栏文本统一在这里拼装（UI 线程）。 */
    private void updateStatusText() {
        lastStatusRefresh = System.currentTimeMillis();
        int rot = 0;
        try {
            android.view.Display d = ((android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE))
                    .getDisplay(attachedDisplayId);
            if (d != null) rot = d.getRotation() * 90;
        } catch (Throwable ignored) {
        }
        // 常规状态行不再显示（display #/分辨率/rot/fps 全部隐藏）；
        // 只保留建屏中/等待画面/失败三类关键提示，出画面后自动清掉
        String cur = String.valueOf(statusView.getText());
        boolean transientMsg = cur.startsWith("正在") || cur.startsWith("已附着");
        boolean errorMsg = cur.startsWith("失败");
        if (errorMsg) {
            statusView.setVisibility(View.VISIBLE);
            return;
        }
        if (transientMsg && fps <= 0) {
            statusView.setVisibility(View.VISIBLE);
            return;
        }
        statusView.setText("");
        statusView.setVisibility(View.GONE);
    }

    /** IME 诊断变化时立即刷新状态栏（300ms 节流，秒级心跳兜底）。 */
    private void refreshStatusNow() {
        if (System.currentTimeMillis() - lastStatusRefresh < 300L) return;
        updateStatusText();
    }

    private void startStatusTick() {
        if (statusTickRunning) return;
        statusTickRunning = true;
        mainHandler.post(statusTick);
    }

    /**
     * 直渲监听：虚拟屏输出切到预览 SurfaceTexture，系统直接把副屏内容渲染进预览，
     * 绕过 ImageReader/Bitmap/主线程重绘三步，帧率与延迟达到链路上限。
     * 失败（ROM 不支持热替换）自动回退 ImageReader + Bitmap 帧路径。
     */
    private final TextureView.SurfaceTextureListener directRenderListener = new TextureView.SurfaceTextureListener() {
        @Override
        public void onSurfaceTextureAvailable(@androidx.annotation.NonNull SurfaceTexture st, int width, int height) {
            previewTexture = st;
            // 此时 attachedDisplayId 可能还没就绪（新建屏在后台线程），buffer 尺寸先按当前
            // displayWidth 设置，附着/建屏完成后 setupPreviewBuffer 会按真实分辨率再同步一次
            previewTexture.setDefaultBufferSize(displayWidth, displayHeight);
            applyFitTransform(width, height);
            previewSurface = new Surface(st);
            switchToPreview();
        }

        @Override
        public void onSurfaceTextureSizeChanged(@androidx.annotation.NonNull SurfaceTexture st, int width, int height) {
            previewTexture.setDefaultBufferSize(displayWidth, displayHeight);
            applyFitTransform(width, height);
        }

        @Override
        public boolean onSurfaceTextureDestroyed(@androidx.annotation.NonNull SurfaceTexture st) {
            // P2：预览恒走帧路径（不再切虚拟屏输出），这里只需释放绘制目标并复位状态。
            // TextureView 保持 VISIBLE：销毁后要靠重新渲染建出新 Surface，
            // 设 INVISIBLE 会永远建不出来（预览跌回 40fps 软件路径的根因）
            previewSurface = null;
            previewTexture = null;
            directRender = false;
            mainHandler.post(() -> frameView.setVisibility(View.VISIBLE));
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(@androidx.annotation.NonNull SurfaceTexture st) {
            onDirectFrame();
        }
    };

    /**
     * 画质档位：帧路径下调整帧率上限。
     *  预览画在主屏上，产能超过主屏刷新率只会造成 165→120 的落差式丢帧
     *  （SurfaceTexture 按 120Hz 消费取帧，多余的帧被不均匀丢弃 → 松手惯性滑动明显卡顿），
     *  所以上限取「副屏刷新率与主屏刷新率中的较小者」，产能与消费同拍。
     *  流畅档固定 30fps 省电。
     */
    private void setupPreviewBuffer() {
        if (session == null) return;
        int hz = 120;
        try {
            android.view.Display d = ((android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE))
                    .getDisplay(attachedDisplayId);
            if (d != null) hz = Math.round(d.getRefreshRate());
        } catch (Throwable ignored) {
        }
        int mainHz = hz;
        try {
            android.view.Display d0 = ((android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE))
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (d0 != null) mainHz = Math.round(d0.getRefreshRate());
        } catch (Throwable ignored) {
        }
        int cap = Math.min(hz, mainHz);
        session.setMaxFps(top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_PREVIEW_HQ.get() ? Math.max(60, cap) : 30);
        // 重发合成帧率提示：防 MIUI 省电策略把副屏 Surface 划回低帧率合成组
        session.refreshFrameRateHint();
    }

    /**
     * TextureView 布局级 fitCenter：视图宽高按「完整显示」缩放（取较小的缩放比），
     * 副屏画面全部可见（状态栏/底部栏一个不少），比例不一致时在卡片内居中留边。
     * 视图与副屏同比例，TextureView 默认拉伸填充无失真；触摸线性映射精确。
     */
    private void applyFitTransform(int viewWidth, int viewHeight) {
        android.view.ViewParent p = imageView.getParent();
        if (!(p instanceof android.view.ViewGroup parent)) return;
        int pw = parent.getWidth();
        int ph = parent.getHeight();
        if (pw <= 0 || ph <= 0 || displayWidth <= 0) {
            // 父容器还没 layout：等布局完成后再算
            if (!fitLayoutPending) {
                fitLayoutPending = true;
                imageView.post(() -> {
                    fitLayoutPending = false;
                    applyFitTransform(0, 0);
                });
            }
            return;
        }
        // 完整显示：取 min（center-crop 会裁掉画面的上下/左右，用户要求整幅可见）
        float scale = Math.min(pw / (float) displayWidth, ph / (float) displayHeight);
        int w = Math.round(displayWidth * scale);
        int h = Math.round(displayHeight * scale);
        android.view.ViewGroup.LayoutParams lp = imageView.getLayoutParams();
        if (lp.width != w || lp.height != h) {
            // 尺寸变化会重新触发 onSurfaceTextureSizeChanged，循环在这里自然收敛
            android.widget.FrameLayout.LayoutParams flp =
                    new android.widget.FrameLayout.LayoutParams(w, h, android.view.Gravity.CENTER);
            imageView.setLayoutParams(flp);
        }
        imageView.setTransform(null);
    }

    /** 帧率诊断：实测预览 fps + 每帧绘制耗时 + 会话配置 + ROM 合成层刷新率，给出瓶颈判定。 */
    private void showFpsDiag() {
        MirrorDisplaySession s = session;
        if (s == null) {
            Toast.makeText(this, "会话未就绪", Toast.LENGTH_SHORT).show();
            return;
        }
        final MirrorDisplaySession sess = s;
        int displayId = attachedDisplayId;
        Toast.makeText(this, "正在采样 2 秒…请在副屏上滑动画面", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            try {
                // 1. 会话配置快照（采样前取，静止降帧状态要结合滑动场景解读）
                sb.append(sess.frameDiagSnapshot()).append('\n');
                // 2. 实测采样：重置统计，采 2 秒内帧线程出帧数、绘制耗时与源端投帧数
                int count0 = sess.getFrameCount();
                sess.resetAcquireStats();
                resetDrawCost();
                long sampleStart = android.os.SystemClock.elapsedRealtime();
                Thread.sleep(2000L);
                long sampleMs = android.os.SystemClock.elapsedRealtime() - sampleStart;
                int actualFps = Math.round((sess.getFrameCount() - count0) * 1000f / sampleMs);
                int srcFps = Math.round(sess.getAcquireHitCount() * 1000f / sampleMs);
                int acquireNull = sess.getAcquireNullCount();
                long drawAvg = drawCostAvgMs();
                long drawMax = drawCostMax;
                int drawSamples = drawCostCount;
                sb.append(String.format(java.util.Locale.US,
                        "\n—— 实测（采样 %.1f 秒）——\n"
                                + "合成器投帧 %d fps（acquire 空手 %d 次）\n"
                                + "帧线程出帧 %d fps（帧间隔 min %dms / max %dms）\n"
                                + "预览直绘目标=%s（断链=走软件拷贝路径，帧率上限约 55）\n"
                                + "预览绘制耗时 平均 %dms / 最大 %dms（%d 帧样本，>12ms 即绘制瓶颈）\n",
                        sampleMs / 1000f, srcFps, acquireNull, actualFps,
                        sess.getDiagIntervalMin(), sess.getDiagIntervalMax(),
                        (previewSurface != null && previewSurface.isValid()) ? "有效（硬件直绘）" : "断链",
                        drawAvg, drawMax, drawSamples));
                // 3. ROM 合成层：当前屏实际刷新率 + 副屏应用图层帧率投票
                int curId = sess.getDisplayId();
                String dump = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                        .run("dumpsys display | grep \"TouchToolVD\" | grep \"displayId " + curId + "\" | head -1");
                if (dump == null || dump.isEmpty()) {
                    dump = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                            .run("dumpsys display | grep -A3 \"TouchToolVD\" | grep refreshRate | head -2");
                }
                sb.append("\n—— ROM 合成层 ——\n");
                if (dump != null && !dump.isEmpty()) {
                    // 只截取关键信息，避免整段 DisplayInfo 刷屏
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("displayId (\\d+).*renderFrameRate ([\\d.]+).*refreshRateOverride ([\\d.]+)")
                            .matcher(dump);
                    if (m.find()) {
                        sb.append(String.format("当前屏 #%d renderFrameRate=%s override=%s\n", curId, m.group(2), m.group(3)));
                    } else {
                        sb.append(dump.trim()).append('\n');
                    }
                } else {
                    sb.append("（读不到副屏刷新率）\n");
                }
                String votes = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                        .run("dumpsys SurfaceFlinger | grep -iE \"requestedFrameRate|composeFrameRate\" | head -20");
                if (votes != null && !votes.isEmpty()) {
                    sb.append("\n应用图层帧率投票（看副屏应用按多少渲染）：\n").append(votes.trim()).append('\n');
                }
                // 主屏刷新率：MIUI 合成节拍跟随主屏 vsync，主屏 LTPO 降 60 时副屏合成被分频到 60
                String primary = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                        .run("dumpsys display | grep \"DisplayDeviceInfo{\" | head -1");
                if (primary != null && !primary.isEmpty()) {
                    java.util.regex.Matcher pm = java.util.regex.Pattern
                            .compile("mode \\d+, [\\dx]+, ([\\d.]+)")
                            .matcher(primary);
                    sb.append("\n主屏：").append(pm.find() ? "当前 " + pm.group(1) + " Hz（合成节拍跟随此值）" : primary.trim());
                }
                // 4. 瓶颈判定
                sb.append("\n—— 判定 ——\n");
                int effective = sess.getEffectiveFps();
                if (previewSurface == null || !previewSurface.isValid()) {
                    sb.append("⚠ 直绘目标断链：预览在走每帧 ~10ms 软件拷贝的兜底路径（本轮已修复重建逻辑，覆盖安装后应消失）\n");
                }
                if (sess.isAdaptiveLowFps()) {
                    sb.append("⚠ 静止降帧已触发：画面停变 2 秒后档位压到 10fps，滑动时异常请反馈\n");
                }
                if (drawAvg > 12 && drawSamples > 10) {
                    sb.append("⚠ 绘制瓶颈：每帧 GPU blit + 提交耗时过高，帧线程被拖慢\n");
                }
                if (actualFps >= effective - 2) {
                    sb.append(String.format("实测 %d fps ≈ 生效档位 %d fps：帧线程满负荷运行，上限来自档位/降帧，非卡顿\n", actualFps, effective));
                } else if (drawAvg > 12 && drawSamples > 10) {
                    sb.append(String.format("实测 %d fps 低于生效档位 %d fps：瓶颈在预览绘制（见上方耗时）\n", actualFps, effective));
                } else if (srcFps <= actualFps + 3) {
                    int imin = sess.getDiagIntervalMin();
                    if (imin > 0 && imin <= 10) {
                        sb.append(String.format(
                                "合成器投帧 %d fps，但滑动中帧间隔最短 %dms（≈%d fps 满速）——链路已跑满 120，\n"
                                        + "平均 fps 低是因为采样窗口里有停顿（松手后内容静止，合成器不出帧属正常行为）\n",
                                srcFps, imin, Math.round(1000f / imin)));
                    } else {
                        sb.append(String.format("合成器只投了 %d fps（帧间隔最短 %dms）：源端渲染节拍不足 120，不是预览链路问题\n", srcFps, imin));
                    }
                } else {
                    sb.append(String.format("源端投了 %d fps 但只出帧 %d：被档位/节流限制（生效档位 %d）\n", srcFps, actualFps, effective));
                }
                if (sess.getMaxFps() < 120) {
                    sb.append("提示：预览画质当前为流畅档（30fps），可切「预览画质」到高清\n");
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                sb.append("诊断异常：").append(t);
            }
            String text = sb.toString();
            runOnUiThread(() -> new com.google.android.material.dialog.MaterialAlertDialogBuilder(VirtualMirrorActivity.this)
                    .setTitle("帧率诊断")
                    .setMessage(text)
                    .setPositiveButton("复制", (d, w) -> {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("fpsDiag", text));
                        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("关闭", null)
                    .show());
        }, "vd-fps-diag").start();
    }

    /** 松手卡顿诊断：滑动/松手惯性段三层节拍采样——
     *  层1 会话出帧（帧线程）层2 TextureView 上屏（UI 线程消费）层3 主屏 vsync。
     *  三层直方图对比可定位卡顿发生在哪一层：出帧抖动 / 上屏丢帧 / 主线程卡 / 主屏降档。 */
    private void showJankDiag() {
        final MirrorDisplaySession sess = session;
        if (sess == null) {
            Toast.makeText(this, "会话未就绪", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, "采样 3 秒：请立即快速滑动并松手，让惯性段落在采样窗口内", Toast.LENGTH_LONG).show();
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            try {
                android.hardware.display.DisplayManager dm =
                        (android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE);
                java.util.function.IntSupplier mainHz = () -> {
                    try {
                        android.view.Display d0 = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
                        return d0 != null ? Math.round(d0.getRefreshRate()) : 0;
                    } catch (Throwable t) { return 0; }
                };
                int vdHz = 0;
                try {
                    android.view.Display d = dm.getDisplay(sess.getDisplayId());
                    if (d != null) vdHz = Math.round(d.getRefreshRate());
                } catch (Throwable ignored) {
                }
                int mainHz0 = mainHz.getAsInt();
                int cap = sess.getMaxFps();

                // 启动三层采样
                sess.clearGapSamples();
                synchronized (jankTexGaps) { jankTexGaps.clear(); jankTexTs.clear(); }
                synchronized (jankVsyncGaps) { jankVsyncGaps.clear(); jankVsyncTs.clear(); }
                jankTexLastTs = 0;
                jankVsyncActive = true;
                jankSampling = true;
                sess.diagCollectGaps = true;
                resetDrawCost();
                runOnUiThread(() -> {
                    long[] last = {0};
                    android.view.Choreographer ch = android.view.Choreographer.getInstance();
                    android.view.Choreographer.FrameCallback loop = new android.view.Choreographer.FrameCallback() {
                        @Override
                        public void doFrame(long frameTimeNanos) {
                            long n = android.os.SystemClock.elapsedRealtime();
                            if (jankSampling) {
                                synchronized (jankVsyncGaps) {
                                    if (last[0] > 0 && jankVsyncGaps.size() < 2000) {
                                        jankVsyncGaps.add((int) (n - last[0]));
                                        jankVsyncTs.add(n);
                                    }
                                }
                                last[0] = n;
                                ch.postFrameCallback(this);
                            }
                        }
                    };
                    ch.postFrameCallback(loop);
                });

                Thread.sleep(3000L);

                jankSampling = false;
                jankVsyncActive = false;
                sess.diagCollectGaps = false;
                int mainHz1 = mainHz.getAsInt();

                int[] sessGaps = sess.snapshotGapSamples();
                long[] sessTs = sess.snapshotGapTs();
                int[] texGaps, vsyncGaps;
                long[] texTs, vsyncTs;
                synchronized (jankTexGaps) {
                    texGaps = new int[jankTexGaps.size()];
                    texTs = new long[jankTexTs.size()];
                    for (int i = 0; i < texGaps.length; i++) { texGaps[i] = jankTexGaps.get(i); texTs[i] = jankTexTs.get(i); }
                }
                synchronized (jankVsyncGaps) {
                    vsyncGaps = new int[jankVsyncGaps.size()];
                    vsyncTs = new long[jankVsyncTs.size()];
                    for (int i = 0; i < vsyncGaps.length; i++) { vsyncGaps[i] = jankVsyncGaps.get(i); vsyncTs[i] = jankVsyncTs.get(i); }
                }
                long upTs = jankTouchUpRealtime;

                int expect = cap > 0 ? 1000 / cap : 8;
                int vsExpect = mainHz0 > 0 ? 1000 / mainHz0 : 8;

                sb.append(String.format(java.util.Locale.US,
                        "预览档位 maxFps=%d  副屏=%dHz  主屏采样前=%dHz 采样后=%dHz  松手时刻%s\n\n",
                        cap, vdHz, mainHz0, mainHz1,
                        upTs > 0 ? "已记录（下方分段对比松手前后）" : "未落在采样窗口内"));

                // 分段直方图：松手前（按下+滑动）vs 松手后（惯性+静止）
                sb.append("—— 层1 会话出帧（帧线程，有画面变化才有样本）——\n");
                sb.append(segHist("层1", sessGaps, sessTs, upTs, expect)).append('\n');
                sb.append("—— 层2 TextureView 上屏（UI 线程实际消费）——\n");
                sb.append(segHist("层2", texGaps, texTs, upTs, expect)).append('\n');
                sb.append("—— 层3 主屏 vsync（Choreographer，全程都有）——\n");
                sb.append(segHist("层3", vsyncGaps, vsyncTs, upTs, vsExpect)).append('\n');
                long drawAvg = drawCostAvgMs();
                sb.append(String.format("预览绘制耗时 平均 %dms / 最大 %dms（%d 帧）\n", drawAvg, drawCostMax, drawCostCount));

                sb.append("\n—— 判定 ——\n");
                try {
                    if (sessGaps.length == 0 && texGaps.length == 0) {
                        sb.append("采样窗口内没有画面变化：请重启诊断后立刻滑动\n");
                    } else {
                        int[][] sessSeg = splitGaps(sessGaps, sessTs, upTs);
                        int[][] texSeg = splitGaps(texGaps, texTs, upTs);
                        int[][] vsSeg = splitGaps(vsyncGaps, vsyncTs, upTs);
                        int sessBeforeJank = overRatio(sessSeg[0], expect * 3 / 2);
                        int sessAfterJank = overRatio(sessSeg[1], expect * 3 / 2);
                        int texAfterJank = overRatio(texSeg[1], expect * 3 / 2);
                        int vsAfterJank = overRatio(vsSeg[1], vsExpect * 3 / 2);
                        boolean beforeEnough = sessSeg[0].length >= 8;
                        sb.append(String.format("松手后超 1.5 倍期望间隔占比：层1 出帧 %d%% / 层2 上屏 %d%% / 层3 vsync %d%%\n",
                                sessAfterJank, texAfterJank, vsAfterJank));
                        // 最大间隔出现在松手后多久：松手瞬间集中=真卡顿；散在窗口尾段=惯性减速占空比
                        sb.append("层1 松手后最大间隔 Top5：").append(topGapsAfter(sessGaps, sessTs, upTs, 5)).append('\n');
                        sb.append("层2 松手后最大间隔 Top5：").append(topGapsAfter(texGaps, texTs, upTs, 5)).append('\n');
                        boolean dropped = mainHz1 < mainHz0;
                        if (dropped) {
                            sb.append("⚠ 采样期间主屏刷新率降档（").append(mainHz0).append("→").append(mainHz1)
                                    .append("）：MIUI 合成节拍跟随主屏，松手段合成被分频——这是松手卡的主因\n");
                        }
                        if (sessAfterJank < 10) {
                            sb.append("层1：源端（副屏应用+合成器）节拍均匀，出帧侧无卡顿\n");
                        } else {
                            sb.append("⚠ 层1 松手后存在成片稀疏间隔：对照上方 Top5 的时刻——\n")
                                    .append("  集中在松手后 0~400ms = 松手瞬间真卡顿（应用/合成器抖动）；\n")
                                    .append("  散在窗口尾段 = 惯性减速爬行段的正常稀疏出帧（内容变化慢，不是卡顿）\n");
                        }
                        if (texAfterJank >= 10 && texAfterJank > sessAfterJank + 5) {
                            sb.append("⚠ 层2 上屏消费跳帧多于层1：UI 线程偶发阻塞导致 TextureView 消费不齐（对观感影响小，直绘不经主线程）\n");
                        }
                        if (vsAfterJank >= 15 && texAfterJank < 10 && sessAfterJank < 10) {
                            sb.append("⚠ 层3 vsync 松手后尖峰但 1/2 层均匀：主线程短暂阻塞，未影响预览链路\n");
                        }
                        if (!dropped && sessAfterJank < 10 && texAfterJank < 10) {
                            sb.append("三层松手后节拍均均匀：预览链路与源端都没有卡顿，卡感来自应用惯性减速曲线本身\n");
                        }
                        if (beforeEnough && sessAfterJank >= 15 && sessAfterJank > sessBeforeJank + 8) {
                            sb.append("（松手前段对照：").append(sessBeforeJank).append("%）\n");
                        }
                    }
                } catch (Throwable t) {
                    sb.append("（判定段异常：").append(t).append("，下方投票段仍有效）\n");
                }
                // 副屏图层投票
                String votes = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                        .run("dumpsys SurfaceFlinger | grep -iE \"requestedFrameRate\" | head -20");
                if (votes != null && !votes.isEmpty()) {
                    sb.append("\n应用图层帧率投票：\n").append(votes.trim()).append('\n');
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                sb.append("诊断异常：").append(t);
            }
            String text = sb.toString();
            runOnUiThread(() -> new com.google.android.material.dialog.MaterialAlertDialogBuilder(VirtualMirrorActivity.this)
                    .setTitle("松手卡顿诊断")
                    .setMessage(text)
                    .setPositiveButton("复制", (d, w) -> {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("jankDiag", text));
                        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("关闭", null)
                    .show());
        }, "vd-jank-diag").start();
    }

    /** 松手后段最大间隔 TopN：输出 "间隔@松手+偏移ms"，偏移=间隔结束时刻相对松手时刻。
     *  偏移小=松手瞬间真卡顿；偏移大且连续=惯性尾段正常稀疏出帧。 */
    private static String topGapsAfter(int[] gaps, long[] ts, long upTs, int topN) {
        if (gaps == null || gaps.length == 0) return "（无样本）";
        if (upTs <= 0 || ts == null || ts.length < gaps.length) {
            // 无松手时刻：给最大几个间隔不带偏移
            int[] copy = gaps.clone();
            java.util.Arrays.sort(copy);
            StringBuilder b = new StringBuilder();
            for (int i = copy.length - 1; i >= 0 && i > copy.length - 1 - topN; i--) b.append(copy[i]).append("ms ");
            return "（无松手时刻）" + b;
        }
        // 选择排序取前 N 大（样本量 ≤2000，开销可忽略）；>500ms 视为窗口尾部静止段
        // （fling 停止后合成器不出帧的占空比），剔除避免污染 Top5 误导定位
        int n = Math.min(topN, gaps.length);
        int skippedStatic = 0;
        StringBuilder b = new StringBuilder();
        boolean[] used = new boolean[gaps.length];
        for (int k = 0; k < n; k++) {
            int best = -1;
            for (int i = 0; i < gaps.length; i++) {
                if (used[i] || ts[i] <= upTs || gaps[i] > 500) continue;
                if (best < 0 || gaps[i] > gaps[best]) best = i;
            }
            if (best < 0) break;
            used[best] = true;
            b.append(gaps[best]).append("ms@UP+").append(ts[best] - upTs).append("ms  ");
        }
        for (int i = 0; i < gaps.length; i++) if (ts[i] > upTs && gaps[i] > 500) skippedStatic++;
        if (b.length() == 0) return "（松手后无样本）";
        if (skippedStatic > 0) b.append("（已剔除 ").append(skippedStatic).append(" 个 >500ms 静止段）");
        return b.toString();
    }

    /** 按松手时刻把间隔样本切成 松手前/松手后 两段（gap 归属由其结束时刻决定）。
     *  返回 [0]=松手前段，[1]=松手后段；upTs<=0 或无时间戳时全部归前段。 */
    private static int[][] splitGaps(int[] gaps, long[] ts, long upTs) {
        java.util.List<Integer> before = new java.util.ArrayList<>(), after = new java.util.ArrayList<>();
        if (gaps == null) return new int[][]{new int[0], new int[0]};
        for (int i = 0; i < gaps.length; i++) {
            long t = (ts != null && i < ts.length) ? ts[i] : 0;
            if (upTs > 0 && t > upTs) after.add(gaps[i]);
            else before.add(gaps[i]);
        }
        int[][] seg = new int[2][];
        seg[0] = new int[before.size()];
        for (int i = 0; i < seg[0].length; i++) seg[0][i] = before.get(i);
        seg[1] = new int[after.size()];
        for (int i = 0; i < seg[1].length; i++) seg[1][i] = after.get(i);
        return seg;
    }

    /** 分段直方图输出：有松手时刻时输出「松手前段 / 松手后段」两行。 */
    private static String segHist(String label, int[] gaps, long[] ts, long upTs, int expect) {
        if (upTs <= 0 || ts == null || ts.length == 0) {
            return "全程: " + histLine(gaps, expect);
        }
        int[][] seg = splitGaps(gaps, ts, upTs);
        StringBuilder b = new StringBuilder();
        b.append("松手前段: ").append(histLine(seg[0], expect)).append('\n');
        b.append("松手后段: ").append(histLine(seg[1], expect));
        return b.toString();
    }

    /** 间隔样本直方图行：按期望间隔的倍数分桶 + min/avg/max。 */
    private static String histLine(int[] gaps, int expect) {
        if (expect <= 0) expect = 8;
        if (gaps == null || gaps.length == 0) return "（无样本）";
        int min = Integer.MAX_VALUE, max = 0;
        long sum = 0;
        int b0 = 0, b1 = 0, b2 = 0, b3 = 0, b4 = 0;
        for (int g : gaps) {
            if (g < min) min = g;
            if (g > max) max = g;
            sum += g;
            int lim1 = expect + Math.max(2, expect / 4);
            int lim2 = expect * 3 / 2;
            int lim3 = expect * 2;
            int lim4 = expect * 4;
            if (g <= lim1) b0++;
            else if (g <= lim2) b1++;
            else if (g <= lim3) b2++;
            else if (g <= lim4) b3++;
            else b4++;
        }
        int n = gaps.length;
        return String.format(java.util.Locale.US,
                "%d 帧  min %dms / 均值 %dms / max %dms\n正常 %d%%  轻抖 %d%%  小卡 %d%%  卡 %d%%  大卡/静止段 %d%%",
                n, min, sum / n, max,
                b0 * 100 / n, b1 * 100 / n, b2 * 100 / n, b3 * 100 / n, b4 * 100 / n);
    }

    private static int avgGap(int[] gaps) {
        if (gaps == null || gaps.length == 0) return 0;
        long sum = 0;
        for (int g : gaps) sum += g;
        return (int) (sum / gaps.length);
    }

    /** 间隔超过阈值阈值的样本占比（百分比）。 */
    private static int overRatio(int[] gaps, int threshold) {
        if (gaps == null || gaps.length == 0) return 0;
        int over = 0;
        for (int g : gaps) if (g > threshold) over++;
        return over * 100 / gaps.length;
    }

    /** 硬件直绘目标断链兜底：直接从 TextureView 取 SurfaceTexture 重建 Surface（不依赖
     *  available 回调）。TextureView 不可见时不渲染就建不出 texture——此前预览因此
     *  永远落在软件路径（每帧 safeCopy ~10ms，实测仅 40fps）。返回 null 表示尚无
     *  texture（临时让 TextureView 可见以触发创建，FrameView 盖在上面不影响观感）。 */
    private Surface rebuildPreviewSurface() {
        if (android.os.Build.VERSION.SDK_INT < 23) return null;
        try {
            android.graphics.SurfaceTexture st = imageView.getSurfaceTexture();
            if (st == null) {
                if (imageView.getVisibility() != View.VISIBLE) imageView.setVisibility(View.VISIBLE);
                return null;
            }
            st.setDefaultBufferSize(displayWidth, displayHeight);
            Surface s = new Surface(st);
            previewSurface = s;
            return s;
        } catch (Throwable t) {
            return null;
        }
    }

    private void switchToPreview() {
        // MIUI 直渲合成实测会把副屏画面放大裁边：内容按约 0.61 缩放显示（应为 0.453），
        // 右侧约 14% 的画面被裁掉（桌面网格/应用右侧内容被切）。
        // ImageReader 帧通道画面完整（截图路由/悬浮窗均为证），因此预览恒走帧路径，
        // 不再把虚拟屏输出切到预览 Surface。帧路径优先硬件 Canvas 直绘到 TextureView
        // （预览 TextureView 必须保持 VISIBLE——不可见时它不渲染、建不出 Surface，
        // 直绘链路就断，预览跌回每帧 10ms 拷贝的软件路径，120 档只能跑 40fps）；
        // 直绘不可用（老系统/Surface 断链）时由 FrameView 主线程路径兜底。
        directRender = false;
        frameView.setVisibility(View.VISIBLE);
        placeholder.setVisibility(View.GONE);
        refreshStatusNow();
    }

    private void switchBackToReader() {
        // P2：预览不再切换虚拟屏输出（MIUI 热替换因合成裁边已废弃），
        // 这里只复位界面状态——帧输出本来就没离开过 ImageReader。
        // TextureView 保持 VISIBLE（预览直绘目标，不可见会断 Surface）
        directRender = false;
        frameView.setVisibility(View.VISIBLE);
    }

    /** 直渲帧到达：只做 fps 统计与占位隐藏，绘制由 TextureView 自主完成。 */
    private void onDirectFrame() {
        placeholder.setVisibility(android.view.View.GONE);
        // 部分 ROM 帧回调后 TextureView 不自动重绘（白屏）——仅直渲模式需要主动触发；
        // 帧路径下 TextureView 收到新帧由框架自动 invalidate，手动补一刀只会让主线程
        // 每帧多跑一次重绘遍历，加重上屏消费相位噪声（慢速惯性尾段的"跳动"感）
        if (directRender) imageView.invalidate();
        // 卡顿诊断：记录 TextureView 实际上屏间隔（UI 线程消费节拍）
        if (jankSampling) {
            long n = android.os.SystemClock.elapsedRealtime();
            synchronized (jankTexGaps) {
                if (jankTexLastTs > 0 && jankTexGaps.size() < 2000) {
                    jankTexGaps.add((int) (n - jankTexLastTs));
                    jankTexTs.add(n);
                }
            }
            jankTexLastTs = n;
        }
        frames++;
        long now = System.currentTimeMillis();
        if (fpsWindowStart == 0L) fpsWindowStart = now;
        if (now - fpsWindowStart >= 1000L) {
            fps = (int) (frames * 1000L / (now - fpsWindowStart));
            frames = 0;
            fpsWindowStart = now;
        }
    }

    // ===== 直渲显示自检：部分 ROM 切换 Surface 后画面渲染不出来（持续纯白/纯黑），自动回退 =====
    private int blankStreak = 0;
    private int directCheckCount = 0;

    /** 抽样 TextureView 实际渲染内容：持续单色白/黑超过 12 秒判定直渲渲染失败，回退帧模式。 */
    private void checkDirectRenderHealth() {
        if (!directRender || imageView == null || !imageView.isAvailable() || isFinishing()) return;
        directCheckCount++;
        if (directCheckCount % 2 != 0) return; // statusTick 每秒跑，这里每 2 秒抽一次
        Bitmap sample = null;
        try {
            sample = imageView.getBitmap(32, 56);
        } catch (Throwable ignored) {
        }
        if (sample == null) return;
        try {
            // 统计亮暗极值：全图接近纯白或纯黑即视为"无有效画面"
            int min = 255, max = 0;
            long sum = 0;
            int n = sample.getWidth() * sample.getHeight();
            for (int y = 0; y < sample.getHeight(); y++) {
                for (int x = 0; x < sample.getWidth(); x++) {
                    int c = sample.getPixel(x, y);
                    int lum = (android.graphics.Color.red(c) * 299
                            + android.graphics.Color.green(c) * 587
                            + android.graphics.Color.blue(c) * 114) / 1000;
                    if (lum < min) min = lum;
                    if (lum > max) max = lum;
                    sum += lum;
                }
            }
            int avg = (int) (sum / Math.max(1, n));
            boolean blank = (min > 240 && max > 240) || (max < 12 && min < 12) || (max - min < 6 && (avg > 245 || avg < 10));
            if (blank) blankStreak++;
            else blankStreak = 0;
            if (blankStreak >= 6) {
                blankStreak = 0;
                switchBackToReader();
                mainHandler.post(() -> Toast.makeText(this,
                        "直渲画面异常（渲染不出内容），已自动回退帧模式", Toast.LENGTH_LONG).show());
            }
        } finally {
            sample.recycle();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 页面不可见时切回 ImageReader（帧缓存供任务截图持续更新），
        // 并摘掉帧监听、把帧率压回省电档：M1 修复——此前帧路径恒挂监听，
        // 预览退后台/熄屏后仍按 60fps 收帧并在主线程重绘，白白耗电
        switchBackToReader();
        if (session != null) {
            session.setFrameListener(null);
            session.setMaxFps(10);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 回到前台：恢复帧率并重新挂帧监听（onPause 摘掉过）
        if (session != null && attachedDisplayId > 0) {
            session.setFrameListener(frameListener);
            setupPreviewBuffer();
            switchToPreview();
        }
        // 主屏投 120：MIUI 的 SurfaceFlinger 合成节拍跟随主屏 vsync，主屏 LTPO
        // 静止降到 60 时副屏合成被整数分频到 60fps（应用投 120 Exact 也没用）。
        // 预览页活着就给主屏投 120 帧率，保住副屏合成的 120 节拍
        try {
            android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredRefreshRate = 120f;
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }

    /** ImageView 里图片实际占据的矩形（fitCenter）——已由 FrameView.imageRect() 取代。 */

    private final java.util.concurrent.ExecutorService touchExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "vd-touch-img"));
    private long lastMoveTs = 0L;

    private int[] toDisplay(float fx, float fy) {
        int lx = Math.round(Math.max(0f, Math.min(1f, fx)) * displayWidth);
        int ly = Math.round(Math.max(0f, Math.min(1f, fy)) * displayHeight);
        // 横屏副屏 MIUI 会旋转显示，注入需按副屏实际 rotation 换算成物理坐标
        return ShizukuVirtualDisplayManager.mapRotation(attachedDisplayId, lx, ly, displayWidth, displayHeight);
    }

    /** 副屏桌面：经 shell am start --display 开到副屏，失败原因直接 Toast 回显。 */
    private void openVdHome() {
        int id = attachedDisplayId;
        if (id <= 0) return;
        new Thread(() -> {
            // -f 0x18000000 = NEW_TASK|MULTIPLE_TASK：本应用在主屏已有任务栈，
            // 不加会被 MIUI 并进主屏任务，Activity 落错屏后被 displayId 保护秒退，表现为“没反应”；
            // 类名必须用真实全限定名——debug 包 applicationId 带 .coop 后缀，
            // 相对写法「包名/.ui.display.X」会被展开成不存在的 coop.ui.display.X（Error type 3）
            String output = ShizukuVirtualDisplayManager.run(
                    "am start --display " + id + " -f 0x18000000 -n " + getPackageName()
                            + "/" + VirtualHomeActivity.class.getName() + " --ei displayId " + id);
            String trimmed = output == null ? "无输出（命令未执行）" : output.replace("\n", " ").trim();
            // 错误信息（SecurityException/Warning 等）在输出后半段，截尾部显示
            String finalOutput = trimmed.length() > 160
                    ? "…" + trimmed.substring(trimmed.length() - 160) : trimmed;
            mainHandler.post(() -> Toast.makeText(this, finalOutput, Toast.LENGTH_LONG).show());
        }, "vd-home").start();
    }

    /** 向副屏注入按键（返回/主页/多任务等），复用触摸注入线程。 */
    private void pressKey(int keyCode) {
        int id = attachedDisplayId;
        if (id <= 0) return;
        touchExecutor.execute(() -> ShizukuVirtualDisplayManager.pressKey(id, keyCode));
    }

    private void touchDown(float fx, float fy) {        int id = attachedDisplayId;
        if (id <= 0) return;
        // 按下即开始暂停缓存拷贝：拷贝只在无交互时才有意义（缩略图/静止检测），
        // 滑动中每 ~500ms 一次的 ~50ms 回读是帧线程 hitch 的实锤来源
        if (session != null) session.pauseCacheFor(1500L);
        int[] p = toDisplay(fx, fy);
        touchExecutor.execute(() -> ShizukuVirtualDisplayManager.touchDown(id, p[0], p[1]));
    }

    private void touchMove(float fx, float fy) {
        int id = attachedDisplayId;
        if (id <= 0) return;
        // 滑动全程持续推迟缓存拷贝（节流 ~300ms 一次，避免每帧跨线程调用）
        long now = android.os.SystemClock.elapsedRealtime();
        if (session != null && now >= lastCachePausePushTs) {
            lastCachePausePushTs = now + 300;
            session.pauseCacheFor(1500L);
        }
        int[] p = toDisplay(fx, fy);
        touchExecutor.execute(() -> ShizukuVirtualDisplayManager.touchMove(id, p[0], p[1]));
    }

    private void touchUp(float fx, float fy) {
        int id = attachedDisplayId;
        if (id <= 0) return;
        int[] p = toDisplay(fx, fy);
        // 记录最后一次点按位置："弹键盘"兜底重放用
        lastTapX = p[0];
        lastTapY = p[1];
        lastTouchMs = System.currentTimeMillis();
        jankTouchUpRealtime = android.os.SystemClock.elapsedRealtime();
        // 松手后 2500ms 暂停缓存拷贝：fling 惯性全程（实测 1~2.5s）内拷贝都不跑，
        // 600ms 版本在 +672ms 就恢复拷贝，500ms 节奏的 ~50ms 回读 hitch 仍在
        if (session != null) session.pauseCacheFor(2500L);
        touchExecutor.execute(() -> ShizukuVirtualDisplayManager.touchUp(id, p[0], p[1]));
    }

    /**
     * 输入法监视循环：预览页存活期间每 2 秒检查一次，只更新状态栏诊断显示。
     * 自动修复已移除（会在用户不需要键盘时把键盘拉起），键盘修复只走手动「弹键盘」。
     * 窗口列表是 1 次 IPC；节点树遍历（每节点 1 次 IPC）只在 12 秒内点过副屏时执行。
     */
    private void startImeWatch() {
        if (imeWatchRunning) return;
        imeWatchRunning = true;
        new Thread(() -> {
            while (!watchStopped && !isFinishing()) {
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException e) {
                    break;
                }
                int displayId = attachedDisplayId;
                if (displayId <= 0) continue;
                StringBuilder diag = new StringBuilder();
                if (isImeVisible()) {
                    mainHandler.post(this::refreshStatusNow);
                    imeDiag = "IME弹";
                    continue;
                }
                MainAccessibilityService service = MainApplication.getInstance().getService();
                if (service == null || !service.isEnabled()) {
                    // 无障碍是"文字直通输入"的必要设施；服务掉了（重启写坏/系统关闭）Shizuku 自动救回
                    if (System.currentTimeMillis() - lastA11yHintMs > 12000L) {
                        lastA11yHintMs = System.currentTimeMillis();
                        String err = ShizukuVirtualDisplayManager.ensureAccessibilityService();
                        mainHandler.post(() -> Toast.makeText(this,
                                err != null ? "无障碍未连上且自动恢复失败：" + err + "；请到系统设置手动开启"
                                        : "无障碍服务已自动恢复",
                                Toast.LENGTH_LONG).show());
                    }
                    mainHandler.post(this::refreshStatusNow);
                    imeDiag = "IME收·无障碍未连";
                    continue;
                }
                // 惰性遍历：窗口列表是 1 次 IPC，节点树遍历是每节点 1 次 IPC（微信几百节点）。
                // 没有近期触摸时全树遍历的结果一定不会被使用（兜底修复要求 12 秒内点过副屏），
                // 跳过遍历只做窗口诊断，把每秒几百次 IPC 省下来
                boolean recentTouch = System.currentTimeMillis() - lastTouchMs <= 12000L;
                findFocusedEditableNode(displayId, diag, recentTouch);
                // 「窗0」（副屏窗口进不了 ROM 窗口缓存）只做诊断显示，不再主动重启无障碍服务——
                // 重启服务（settings 置空再写回）在 MIUI 上会连带杀掉宿主进程，导致无障碍掉线+副屏全灭；
                // 预览页存活期间反复检测到窗0时会形成自杀循环，每半分钟全灭一次。守护模式负责掉线后恢复。
                // 只显示状态，不再自动修复——自动重启输入法+重放点击会在用户不需要键盘时
                // 把键盘拉起来（点副屏任意位置 12 秒内都可能误触发）。键盘修复只走手动「弹键盘」按钮
                mainHandler.post(this::refreshStatusNow);
                imeDiag = "IME收·" + diag;
            }
        }, "vd-ime-watch").start();
    }

    /**
     * 副屏上聚焦且可编辑的输入框节点。三级匹配，diag 输出每级看到的数据便于定位：
     * 1) 树里 isFocused && isEditable 的节点（精确）；
     * 2) 副屏有持焦窗口（window.isFocused）时，取该窗口里第一个 isEditable 节点；
     * 3) 全都不行时，取副屏任意窗口里**屏幕位置最低的可见可编辑节点**——
     *    聊天输入框都在底部，完全不依赖焦点标志（微信等自绘输入框的 focus 标志不刷新）。
     * diag 形如 "窗2焦1编3"，窗数/持焦窗数/可编辑节点数。
     * deepSearch=false 时跳过节点树遍历（每节点 1 次 binder IPC，微信几百节点开销大），
     * 只做窗口诊断——没有近期触摸时遍历结果不会被用到（兜底修复要求 12 秒内点过副屏）。
     */
    private android.view.accessibility.AccessibilityNodeInfo findFocusedEditableNode(
            int displayId, StringBuilder diag, boolean deepSearch) {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) {
            diag.append("无障碍未开");
            return null;
        }
        try {
            android.util.SparseArray<java.util.List<android.view.accessibility.AccessibilityWindowInfo>> all =
                    service.getWindowsOnAllDisplays();
            if (all == null || all.size() == 0) {
                diag.append("无窗口数据");
                return null;
            }
            java.util.List<android.view.accessibility.AccessibilityWindowInfo> windows = all.get(displayId);
            if (windows == null || windows.isEmpty()) {
                diag.append("屏").append(displayId).append("窗0·共").append(all.size()).append("屏");
                return null;
            }
            if (!deepSearch) {
                int focusedWindows = 0;
                for (android.view.accessibility.AccessibilityWindowInfo window : windows) {
                    if (window.isFocused()) focusedWindows++;
                }
                diag.append("窗").append(windows.size()).append("焦").append(focusedWindows);
                return null;
            }
            int focusedWindows = 0;
            int editableCount = 0;
            android.view.accessibility.AccessibilityNodeInfo lowestEditable = null;
            int lowestBottom = -1;
            android.graphics.Rect tmp = new android.graphics.Rect();
            for (android.view.accessibility.AccessibilityWindowInfo window : windows) {
                if (window.isFocused()) focusedWindows++;
                android.view.accessibility.AccessibilityNodeInfo root = window.getRoot();
                if (root == null) continue;
                android.view.accessibility.AccessibilityNodeInfo found = findFocusedEditable(root, 0);
                if (found != null) {
                    // 提前返回也要带上诊断，否则状态栏只剩"IME收·"后面一片空白
                    diag.append("窗").append(windows.size()).append("焦").append(focusedWindows)
                            .append("·有聚焦输入框");
                    return found;
                }
                if (window.isFocused()) {
                    android.view.accessibility.AccessibilityNodeInfo editable = findFirstEditable(root, 0);
                    if (editable != null) {
                        diag.append("窗").append(windows.size()).append("焦").append(focusedWindows)
                                .append("·持焦窗有输入框");
                        return editable;
                    }
                }
                // 第三级候选：记录所有可见可编辑节点，最后取最靠下的
                java.util.List<android.view.accessibility.AccessibilityNodeInfo> editables = new java.util.ArrayList<>();
                collectEditables(root, 0, editables);
                for (android.view.accessibility.AccessibilityNodeInfo node : editables) {
                    editableCount++;
                    node.getBoundsInScreen(tmp);
                    if (tmp.isEmpty() || tmp.bottom <= 0) continue;
                    if (tmp.bottom > lowestBottom) {
                        lowestBottom = tmp.bottom;
                        lowestEditable = node;
                    }
                }
            }
            diag.append("窗").append(windows.size()).append("焦").append(focusedWindows)
                    .append("编").append(editableCount);
            if (lowestEditable != null) diag.append("·兜底");
            return lowestEditable;
        } catch (Throwable t) {
            diag.append("err:").append(t.getClass().getSimpleName());
            return null;
        }
    }

    /** 深度优先收集所有可编辑节点（用于第三级兜底与诊断计数）。 */
    private static void collectEditables(android.view.accessibility.AccessibilityNodeInfo node, int depth,
                                         java.util.List<android.view.accessibility.AccessibilityNodeInfo> out) {
        if (node == null || depth > 40) return;
        try {
            if (node.isEditable()) out.add(node);
        } catch (Throwable ignored) {
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            android.view.accessibility.AccessibilityNodeInfo child = node.getChild(i);
            collectEditables(child, depth + 1, out);
        }
    }

    /** 深度优先找第一个可编辑节点（不要求聚焦标志）。 */
    private static android.view.accessibility.AccessibilityNodeInfo findFirstEditable(
            android.view.accessibility.AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 40) return null;
        if (node.isEditable()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            android.view.accessibility.AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            android.view.accessibility.AccessibilityNodeInfo found = findFirstEditable(child, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    /** 深度优先找"聚焦且可编辑"的节点。 */
    private static android.view.accessibility.AccessibilityNodeInfo findFocusedEditable(
            android.view.accessibility.AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 40) return null;
        if (node.isEditable() && node.isFocused()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            android.view.accessibility.AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            android.view.accessibility.AccessibilityNodeInfo found = findFocusedEditable(child, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    /** 手动兜底：优先重放最后一次点击位置，位置无效时用聚焦输入框的坐标。 */
    private void rescueIme() {
        int displayId = attachedDisplayId;
        if (displayId <= 0) {
            Toast.makeText(this, "副屏还没就绪", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, "正在重置输入法…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            int x = lastTapX;
            int y = lastTapY;
            if (x < 0 || y < 0) {
                android.view.accessibility.AccessibilityNodeInfo focused = findFocusedEditableNode(displayId, new StringBuilder(), true);
                if (focused != null) {
                    android.graphics.Rect bounds = new android.graphics.Rect();
                    focused.getBoundsInScreen(bounds);
                    focused.recycle();
                    if (!bounds.isEmpty()) {
                        x = bounds.centerX();
                        y = bounds.centerY();
                    }
                }
            }
            boolean ok = runImeRescue(displayId, x, y);
            mainHandler.post(() -> Toast.makeText(this,
                    ok ? "键盘已弹出" : "仍未弹出：再点一下输入框重试；反复失败可重启副屏",
                    Toast.LENGTH_LONG).show());
        }, "vd-ime").start();
    }

    /** 修复核心。三招递进：
     * 1) 无障碍 ACTION_CLICK 点输入框节点——TextView.performClick 对已聚焦的输入框会直接
     *    请求显示输入法，绕过"焦点没变化就不弹"的状态卡死（滑动回点正是焦点不变的场景），
     *    且无需重启输入法，最轻量；
     * 2) 重启输入法进程清掉卡死状态 → 等进程就绪 → 重放点击触发完整弹出流程；
     * 3) 每轮之间再补一次 ACTION_CLICK，然后轮询确认（dumpsys 权威信号）。 */
    private boolean runImeRescue(int displayId, int tapX, int tapY) {
        // 第一招：轻量点击，不重启输入法
        if (clickFocusedEditable(displayId)) {
            for (int i = 0; i < 4; i++) {
                try {
                    Thread.sleep(400L);
                } catch (InterruptedException ignored) {
                }
                if (isImeVisible()) return true;
            }
        }
        // 第二招：重启输入法
        String imePackage = ShizukuVirtualDisplayManager.restartImeService();
        if (imePackage == null) {
            mainHandler.post(() -> Toast.makeText(this, "重置失败：拿不到当前输入法", Toast.LENGTH_SHORT).show());
            return false;
        }
        // force-stop 后 IME 是惰性启动：重放点击才会拉起进程、绑定并显示，直接轮询确认
        try {
            Thread.sleep(300L);
        } catch (InterruptedException ignored) {
        }
        boolean shown = false;
        for (int round = 0; round < 2 && !shown; round++) {
            // 点击之外补一次无障碍 ACTION_CLICK（焦点不变时注入点击不触发 show，ACTION_CLICK 会）
            if (round == 0) clickFocusedEditable(displayId);
            if (tapX >= 0 && tapY >= 0) ShizukuVirtualDisplayManager.tap(displayId, tapX, tapY);
            // 轮询确认弹出，最多等 3 秒（IME 冷启动 1~2 秒）；没有就再重放一轮
            for (int i = 0; i < 6; i++) {
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException ignored) {
                }
                if (isImeVisible()) {
                    shown = true;
                    break;
                }
            }
            try {
                Thread.sleep(400L);
            } catch (InterruptedException ignored) {
            }
        }
        return shown;
    }

    /** 无障碍 ACTION_CLICK 点副屏输入框节点：已聚焦的输入框收到 click 会主动 showSoftInput。 */
    private boolean clickFocusedEditable(int displayId) {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) return false;
        try {
            android.view.accessibility.AccessibilityNodeInfo node =
                    findFocusedEditableNode(displayId, new StringBuilder(), true);
            if (node == null) return false;
            boolean ok;
            try {
                ok = node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK);
            } finally {
                node.recycle();
            }
            return ok;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 输入法是否可见：三信号取或，任一为真都算弹出。
     * dumpsys（IMMS 状态）最权威；a11y IME 窗口次之；insets 回调最不可靠仅作补充。
     * 之前只有 insets 一个信号，收不到回调就误判"没弹"，把已弹出的键盘杀掉。
     */
    private boolean isImeVisible() {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service != null && service.isEnabled()) {
            // a11y 连着时以窗口列表为准：IME 窗口（TYPE_INPUT_METHOD）存在才算弹出。
            // 不能再看 dumpsys——ROM 上 mInputShown 在键盘实际隐藏后仍保持 true，
            // 会让监视循环一直以为键盘在弹着、永远不触发修复（录屏实证）
            try {
                android.util.SparseArray<java.util.List<android.view.accessibility.AccessibilityWindowInfo>> all =
                        service.getWindowsOnAllDisplays();
                if (all != null) {
                    for (int i = 0; i < all.size(); i++) {
                        java.util.List<android.view.accessibility.AccessibilityWindowInfo> windows = all.valueAt(i);
                        if (windows == null) continue;
                        for (android.view.accessibility.AccessibilityWindowInfo window : windows) {
                            if (window.getType() == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            return false;
        }
        // a11y 不可用时才退回 dumpsys / insets
        if (ShizukuVirtualDisplayManager.isImeShown()) return true;
        return imeVisible;
    }

    private void tap(float fx, float fy) {
        int displayId = attachedDisplayId;
        if (displayId <= 0) {
            Toast.makeText(this, "副屏还没就绪", Toast.LENGTH_SHORT).show();
            return;
        }
        int x = Math.round(Math.max(0f, Math.min(1f, fx)) * displayWidth);
        int y = Math.round(Math.max(0f, Math.min(1f, fy)) * displayHeight);
        ShizukuVirtualDisplayManager.async(this, (value, error) -> {
            if (error != null) Toast.makeText(this, "点击失败：" + error, Toast.LENGTH_SHORT).show();
        }, () -> {
            ShizukuVirtualDisplayManager.tap(displayId, x, y);
            return null;
        });
    }

    /**
     * 输入文字对话框（直通模式）：主屏打字，文字经无障碍 ACTION_SET_TEXT 直接写进
     * 副屏焦点输入框——全程不经输入法，副屏键盘弹不弹都无所谓。
     * 写入失败时回退剪贴板+粘贴键注入。
     */
    private void showTextInputDialog() {
        int displayId = attachedDisplayId;
        if (displayId <= 0) {
            Toast.makeText(this, "副屏还没就绪", Toast.LENGTH_SHORT).show();
            return;
        }
        android.widget.EditText editText = new android.widget.EditText(this);
        editText.setMinLines(2);
        editText.setMaxLines(6);
        editText.setHint("输入要送到副屏的文字（中文可用）");
        editText.setTextSize(16f);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins((int) top.bogey.touch_tool.utils.DisplayUtil.dp2px(this, 20), (int) top.bogey.touch_tool.utils.DisplayUtil.dp2px(this, 4),
                (int) top.bogey.touch_tool.utils.DisplayUtil.dp2px(this, 20), 0);
        box.addView(editText, lp);

        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("输入文字到副屏 #" + displayId)
                .setMessage("先点一下副屏的输入框，再在这里输入。文字直接写进输入框，全程不需要副屏键盘。")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("输入", (dialog, which) ->
                        sendDirectText(displayId, editText.getText().toString(), false))
                .setNeutralButton("输入并发送", (dialog, which) ->
                        sendDirectText(displayId, editText.getText().toString(), true))
                .show();
    }

    /** 文字直通：无障碍 SET_TEXT 写入 → 失败回退剪贴板粘贴 → 发送时找"发送"按钮点击，找不到注入回车。 */
    private void sendDirectText(int displayId, String text, boolean sendAfter) {
        if (text == null || text.isEmpty()) {
            Toast.makeText(this, "没有输入文字", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, "正在输入…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String err = writeTextToFocusedEditable(displayId, text);
            if (err != null) {
                // 回退：剪贴板 + 粘贴键注入
                String pasteErr = ShizukuVirtualDisplayManager.pasteText(displayId, text, false);
                if (pasteErr == null) err = null;
            }
            if (err != null) {
                final String msg = err;
                mainHandler.post(() -> Toast.makeText(this, "输入失败：" + msg + "；先点一下副屏输入框再试", Toast.LENGTH_LONG).show());
                return;
            }
            String sendErr = null;
            if (sendAfter) {
                // 优先点副屏上的"发送"按钮；找不到再注入回车
                if (!clickSendButton(displayId)) {
                    sendErr = ShizukuVirtualDisplayManager.pressEnter(displayId);
                }
            }
            final String finalSendErr = sendErr;
            mainHandler.post(() -> {
                if (finalSendErr != null) {
                    Toast.makeText(this, "文字已输入，但发送失败：" + finalSendErr, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, sendAfter ? "已输入并发送" : "已输入", Toast.LENGTH_SHORT).show();
                }
            });
        }, "vd-input").start();
    }

    /** 无障碍直接写文本：追加进副屏焦点输入框，完全不经输入法。返回 null 成功。 */
    private String writeTextToFocusedEditable(int displayId, String text) {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) return "无障碍服务未连上";
        StringBuilder diag = new StringBuilder();
        android.view.accessibility.AccessibilityNodeInfo node = findFocusedEditableNode(displayId, diag, true);
        if (node == null) return "没找到副屏输入框（" + diag + "）";
        try {
            CharSequence existing = node.getText();
            String merged = (existing == null ? "" : existing.toString()) + text;
            android.os.Bundle args = new android.os.Bundle();
            args.putCharSequence(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged);
            if (node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return null;
            return "输入框拒绝写入";
        } catch (Throwable t) {
            return t.getMessage();
        } finally {
            node.recycle();
        }
    }

    /** 点副屏上的"发送"按钮（聊天场景），找不到返回 false。 */
    private boolean clickSendButton(int displayId) {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) return false;
        try {
            android.util.SparseArray<java.util.List<android.view.accessibility.AccessibilityWindowInfo>> all =
                    service.getWindowsOnAllDisplays();
            if (all == null) return false;
            java.util.List<android.view.accessibility.AccessibilityWindowInfo> windows = all.get(displayId);
            if (windows == null) return false;
            for (android.view.accessibility.AccessibilityWindowInfo window : windows) {
                android.view.accessibility.AccessibilityNodeInfo root = window.getRoot();
                if (root == null) continue;
                android.view.accessibility.AccessibilityNodeInfo send = findNodeWithText(root, "发送", 0);
                if (send != null) {
                    boolean ok = send.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK);
                    send.recycle();
                    if (ok) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 深度优先找文本为指定内容的可见节点。 */
    private static android.view.accessibility.AccessibilityNodeInfo findNodeWithText(
            android.view.accessibility.AccessibilityNodeInfo node, String text, int depth) {
        if (node == null || depth > 40) return null;
        CharSequence label = node.getText();
        if (label != null && text.contentEquals(label)) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            android.view.accessibility.AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            android.view.accessibility.AccessibilityNodeInfo found = findNodeWithText(child, text, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // 预览页退出后把帧监听交还悬浮窗（悬浮窗显示中时）
        if (MainApplication.getInstance().getService() != null
                && MainApplication.getInstance().getService().isVirtualFloatShowing()) {
            MainApplication.getInstance().getService().retakeVirtualFloatListener();
        }
        watchStopped = true;
        statusTickRunning = false;
        mainHandler.removeCallbacks(statusTick);
        // 直渲模式下先把输出切回 ImageReader（onSurfaceTextureDestroyed 可能先于/晚于本方法）
        switchBackToReader();
        if (session != null) session.setFrameListener(null);
        // 清空主线程队列与待绘帧：销毁后任何残留的可见性/绘制回调都可能在
        // 无 Surface 的窗口上执行（drawRenderNode SIGABRT 的竞态源）
        mainHandler.removeCallbacksAndMessages(null);
        synchronized (pendingLock) {
            if (pendingFrame != null && !pendingFrame.isRecycled()) pendingFrame.recycle();
            pendingFrame = null;
            drawScheduled = false;
        }
        if (lastBitmap != null && !lastBitmap.isRecycled()) lastBitmap.recycle();
        lastBitmap = null;
    }
}
