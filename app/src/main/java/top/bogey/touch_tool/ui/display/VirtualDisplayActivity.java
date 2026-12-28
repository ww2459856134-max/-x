package top.bogey.touch_tool.ui.display;

import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textview.MaterialTextView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager;

/**
 * 副屏管理页，界面沿用 App 现有的 Material3 风格：
 * 工具栏 + 引擎状态卡 + 每块副屏一张卡片。
 */
public class VirtualDisplayActivity extends AppCompatActivity {
    private LinearLayout sessionBox;
    private MaterialTextView txtQuota;
    private MaterialTextView txtChannelBadge;
    private MaterialTextView txtCapabilityDetail;
    private MaterialTextView txtEmpty;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_virtual_display);

        com.google.android.material.appbar.MaterialToolbar toolBar = findViewById(R.id.toolBar);
        toolBar.setNavigationOnClickListener(v -> finish());
        // 维护工具收进右上角菜单：刷新常驻图标，其余进 ⋮ 溢出列表
        toolBar.inflateMenu(R.menu.menu_virtual_display);
        toolBar.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_refresh) {
                refresh();
            } else if (id == R.id.action_save_preset) {
                savePreset();
            } else if (id == R.id.action_apply_preset) {
                applyPreset();
            } else if (id == R.id.action_probe_windows) {
                toast(top.bogey.touch_tool.service.display.NodeVisibilityProbe.run());
            } else if (id == R.id.action_inject_diag) {
                ShizukuVirtualDisplayManager.async(this, (text, error) -> {
                    if (error != null) {
                        toast("诊断失败：" + error);
                        return;
                    }
                    new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                            .setTitle("注入链路诊断")
                            .setMessage(text)
                            .setPositiveButton("好", null)
                            .show();
                }, ShizukuVirtualDisplayManager::diagnoseInjection);
            } else if (id == R.id.action_view_log) {
                showRunLog();
            } else if (id == R.id.action_refresh_diag) {
                showRefreshDiag();
            } else if (id == R.id.action_back_diag) {
                showBackDiag();
            } else if (id == R.id.action_talkback) {
                toggleTalkback(item);
            } else if (id == R.id.action_restart_service) {
                new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                        .setTitle("重启用户服务")
                        .setMessage("shell 用户服务是常驻进程，app 升级后它还在跑旧代码（诊断/内核修复不生效）。"
                                + "\n\n重启会杀掉它建的所有虚拟屏（含正在运行的副屏应用），之后需重新创建副屏。"
                                + "\n\n现在重启吗？")
                        .setPositiveButton("重启", (d, w) -> new Thread(() -> {
                            ShizukuVirtualDisplayManager.closeAllManual();
                            ShizukuVirtualDisplayManager.releaseOrphanDisplays();
                            runOnUiThread(() -> toast("用户服务已重启，重新创建副屏即可生效"));
                        }, "vd-restart-svc").start())
                        .setNegativeButton("取消", null)
                        .show();
            } else if (id == R.id.action_crash_diag) {
                showCrashDiag();
            } else if (id == R.id.action_shot_diag) {
                showShotDiag();
            } else if (id == R.id.action_close_stop_apps) {
                boolean now = !top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_CLOSE_STOP_APPS.get();
                top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_CLOSE_STOP_APPS.set(now);
                item.setChecked(now);
                toast(now ? "已开启：关闭副屏时同时关闭该屏上的应用"
                        : "已关闭：关闭副屏后应用任务迁回主屏");
            } else if (id == R.id.action_close_all) {
                closeAll();
            }
            return true;
        });
        // 进入页面同步勾选态
        toolBar.getMenu().findItem(R.id.action_close_stop_apps)
                .setChecked(top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_CLOSE_STOP_APPS.get());
        // 读屏兼容勾选态：异步探测（走 shell）
        ShizukuVirtualDisplayManager.async(this, (on, error) -> {
            if (error == null && Boolean.TRUE.equals(on)) {
                android.view.MenuItem mi = toolBar.getMenu().findItem(R.id.action_talkback);
                if (mi != null) mi.setChecked(true);
            }
        }, ShizukuVirtualDisplayManager::isTalkBackCompanionOn);

        sessionBox = findViewById(R.id.sessionBox);
        txtQuota = findViewById(R.id.txtQuota);
        txtChannelBadge = findViewById(R.id.txtChannelBadge);
        txtCapabilityDetail = findViewById(R.id.txtCapabilityDetail);
        txtEmpty = findViewById(R.id.txtEmpty);

        // 创建副屏：下拉菜单选择分辨率预设（含横屏/多开）
        findViewById(R.id.btnCreate).setOnClickListener(v -> {
            androidx.appcompat.widget.PopupMenu menu = new androidx.appcompat.widget.PopupMenu(this, v);
            menu.getMenu().add("1080P 竖屏（1080×1920）").setOnMenuItemClickListener(item -> {
                create(ShizukuVirtualDisplayManager.PRESET_PORTRAIT_1080);
                return true;
            });
            menu.getMenu().add("720P 竖屏（720×1280）").setOnMenuItemClickListener(item -> {
                create(ShizukuVirtualDisplayManager.PRESET_PORTRAIT_720);
                return true;
            });
            menu.getMenu().add("900P 横屏（1600×900）").setOnMenuItemClickListener(item -> {
                create(ShizukuVirtualDisplayManager.PRESET_LANDSCAPE_900);
                return true;
            });
            menu.getMenu().add("本机尺寸").setOnMenuItemClickListener(item -> {
                String preset;
                try {
                    preset = ShizukuVirtualDisplayManager.nativePreset(this);
                } catch (Throwable throwable) {
                    toast("获取本机尺寸失败：" + throwable.getMessage());
                    return true;
                }
                toast("本机尺寸：" + preset.replace("/", " / "));
                create(preset);
                return true;
            });
            menu.getMenu().add("自定义分辨率…").setOnMenuItemClickListener(item -> {
                showCustomPresetDialog();
                return true;
            });
            // 已存档的自定义分辨率：点击直接创建
            for (String spec : ShizukuVirtualDisplayManager.customSpecs()) {
                menu.getMenu().add("已存： " + spec.replace("/", " / ")).setOnMenuItemClickListener(it -> {
                    create(spec);
                    return true;
                });
            }
            menu.getMenu().add("多开（选应用批量建屏）").setOnMenuItemClickListener(item -> {
                pickAppForAll();
                return true;
            });
            menu.show();
        });
        com.google.android.material.materialswitch.MaterialSwitch publicSwitch = findViewById(R.id.switchPublic);
        publicSwitch.setChecked(top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_PUBLIC.get());
        publicSwitch.setOnCheckedChangeListener((buttonView, isChecked) ->
                top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_PUBLIC.set(isChecked));

        // 副屏启动器：建屏后自动打开指定应用（默认关，开关联动选择应用）
        com.google.android.material.materialswitch.MaterialSwitch autoSwitch = findViewById(R.id.switchAutoLaunch);
        autoSwitch.setChecked(top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_AUTO_LAUNCH.get());
        autoSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_AUTO_LAUNCH.set(isChecked);
            if (isChecked && top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_AUTO_LAUNCH_PKG.get().isEmpty()) {
                pickAutoLaunchApp();
            } else if (isChecked) {
                toast("建屏后将自动打开 " + top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_AUTO_LAUNCH_PKG.get());
            }
        });
        findViewById(R.id.btnAutoLaunchApp).setOnClickListener(v -> pickAutoLaunchApp());
        updateAutoLaunchLabel();
        // 息屏挂机开关：熄屏时前台服务持有唤醒锁，保副屏合成与任务执行
        com.google.android.material.materialswitch.MaterialSwitch awakeSwitch = findViewById(R.id.switchKeepAwake);
        awakeSwitch.setChecked(top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_KEEP_AWAKE.get());
        awakeSwitch.setOnCheckedChangeListener((buttonView, isChecked) ->
                top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_KEEP_AWAKE.set(isChecked));

        refresh();
    }

    private void refresh() {
        txtChannelBadge.setText("Shizuku 检测中");
        ShizukuVirtualDisplayManager.async(this, (sessions, error) -> {
            if (error != null) {
                txtChannelBadge.setText("不可用");
                txtCapabilityDetail.setText("Shizuku 未授权或未连接：" + error);
                render(new ArrayList<>());
                return;
            }
            txtChannelBadge.setText("Shizuku 就绪");
            txtCapabilityDetail.setText("在 shell 权限下建独立虚拟屏，带实时画面，可直接在预览里点按。");
            List<ShizukuVirtualDisplayManager.Session> list = sessions == null ? new ArrayList<>() : sessions;
            render(list);
            checkTargetAlive(list);
            VirtualDisplayNotifier.update(this, list);
            if (!list.isEmpty()) {
                top.bogey.touch_tool.service.display.VirtualScreenService.ensureRunning(getApplicationContext());
            }
        }, ShizukuVirtualDisplayManager::listSessions);
    }

    private void render(List<ShizukuVirtualDisplayManager.Session> sessions) {
        for (int i = 0; i < sessionBox.getChildCount(); i++) {
            View old = sessionBox.getChildAt(i);
            Object tag = old.getTag();
            if (tag instanceof ShizukuVirtualDisplayManager.Session s) {
                if (s.mirror != null) s.mirror.removeAuxListener(s.displayId);
            }
        }
        sessionBox.removeAllViews();
        txtQuota.setText(sessions.size() + " 块");
        txtEmpty.setVisibility(sessions.isEmpty() ? View.VISIBLE : View.GONE);
        LayoutInflater inflater = LayoutInflater.from(this);
        for (ShizukuVirtualDisplayManager.Session session : sessions) {
            View item = inflater.inflate(R.layout.item_virtual_display, sessionBox, false);
            item.setTag(session);
            ((MaterialTextView) item.findViewById(R.id.txtTitle)).setText("副屏 #" + session.displayId);
            ((MaterialTextView) item.findViewById(R.id.txtProfile)).setText(session.width + " × " + session.height);
            MaterialTextView running = item.findViewById(R.id.txtRunning);
            boolean hasApp = session.packageName != null && !session.packageName.isEmpty();
            running.setText(hasApp ? "运行 " + session.packageName : "未运行应用");
            // 卡片显示累计帧数：多屏时一眼看出哪块屏在出帧（挂机状态可视化）
            Long frames = ShizukuVirtualDisplayManager.frameCounts().get(session.displayId);
            if (frames != null) {
                MaterialTextView framesView = item.findViewById(R.id.txtFrames);
                if (framesView != null) framesView.setText("帧 " + frames);
            }

            ImageView thumb = item.findViewById(R.id.imgThumb);
            android.widget.TextView noPreview = item.findViewById(R.id.txtNoPreview);
            if (session.mirror != null) {
                session.mirror.setMaxFps(1);
                // 先立即显示缓存的最近一帧（降采样小图）：副屏静止时不出新帧，不能只等回调
                final android.graphics.Bitmap[] initialThumb = {session.mirror.getLastFrameScaled(480)};
                if (initialThumb[0] != null) {
                    thumb.setImageBitmap(initialThumb[0]);
                    noPreview.setVisibility(View.GONE);
                }
                session.mirror.setAuxListener(session.displayId, new top.bogey.touch_tool.service.display.MirrorDisplaySession.FrameListener() {
                    @Override
                    public void onFrame(android.graphics.Bitmap bitmap, long timestampMs) {
                        runOnUiThread(() -> {
                            // 开局那张小图是自持拷贝，收到会话帧后回收；此后下发的位图
                            // 由会话统一管理生命周期（复用缓存），这里绝不回收
                            if (initialThumb[0] != null) {
                                initialThumb[0].recycle();
                                initialThumb[0] = null;
                            }
                            thumb.setImageBitmap(bitmap);
                            noPreview.setVisibility(View.GONE);
                        });
                    }

                    @Override
                    public void onError(String message) {
                    }
                });
                noPreview.setVisibility(View.GONE);
            }

            MaterialButton launch = item.findViewById(R.id.btnLaunch);
            launch.setOnClickListener(v -> pickApp(session.displayId));
            item.findViewById(R.id.thumbBox).setOnClickListener(v -> openPreview(session.displayId));
            item.findViewById(R.id.btnRestart).setOnClickListener(v -> restartOne(session.displayId));
            // 切换任务目标屏：识别/点击/截图整体路由到该副屏；再点一次切回主屏
            MaterialButton target = item.findViewById(R.id.btnTarget);
            int currentTarget = top.bogey.touch_tool.bean.save.setting.SettingSaver.TARGET_DISPLAY_ID.get();
            boolean isTarget = currentTarget == session.displayId;
            target.setText(isTarget ? "已识别此屏" : "识别到此屏");
            target.setOnClickListener(v -> {
                int now = top.bogey.touch_tool.bean.save.setting.SettingSaver.TARGET_DISPLAY_ID.get();
                int next = (now == session.displayId) ? 0 : session.displayId;
                top.bogey.touch_tool.bean.save.setting.SettingSaver.TARGET_DISPLAY_ID.set(next);
                toast(next == 0 ? "任务已切回主屏" : "任务目标已切到副屏 #" + session.displayId);
                refresh();
            });
            item.findViewById(R.id.btnClose).setOnClickListener(v -> {
                // 关屏时如果目标是它，自动切回主屏
                if (top.bogey.touch_tool.bean.save.setting.SettingSaver.TARGET_DISPLAY_ID.get() == session.displayId) {
                    top.bogey.touch_tool.bean.save.setting.SettingSaver.TARGET_DISPLAY_ID.set(0);
                }
                closeOne(session.displayId);
            });
            sessionBox.addView(item);
        }
    }

    /** 自定义分辨率：宽/高/密度 + 横竖屏方向，创建过自动记档，可单条删除。 */
    private void showCustomPresetDialog() {
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (getResources().getDisplayMetrics().density * 20);
        box.setPadding(pad, pad, pad, 0);

        android.widget.EditText etSize = new android.widget.EditText(this);
        etSize.setSingleLine(true);
        etSize.setHint("分辨率，如 1920x1080");
        etSize.setText("1920x1080");
        box.addView(etSize);

        // 横竖屏方向：宽高谁前谁后自动整理（虚拟屏方向由 WxH 顺序决定）
        android.widget.RadioGroup dirGroup = new android.widget.RadioGroup(this);
        dirGroup.setOrientation(android.widget.RadioGroup.HORIZONTAL);
        android.widget.RadioButton rbPortrait = new android.widget.RadioButton(this);
        rbPortrait.setText("竖屏");
        rbPortrait.setId(android.view.View.generateViewId());
        android.widget.RadioButton rbLandscape = new android.widget.RadioButton(this);
        rbLandscape.setText("横屏");
        rbLandscape.setId(android.view.View.generateViewId());
        rbLandscape.setChecked(true);
        android.widget.RadioGroup.LayoutParams rlp =
                new android.widget.RadioGroup.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.rightMargin = pad;
        dirGroup.addView(rbPortrait, rlp);
        dirGroup.addView(rbLandscape);
        box.addView(dirGroup);

        android.widget.EditText etDpi = new android.widget.EditText(this);
        etDpi.setSingleLine(true);
        etDpi.setHint("密度 DPI（常用 300~440）");
        etDpi.setText("320");
        box.addView(etDpi);

        // AQ2：DPI 微调滑条——同分辨率下 DPI 越低界面元素越小越精细（越"清晰"）
        android.widget.LinearLayout dpiRow = new android.widget.LinearLayout(this);
        dpiRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        android.widget.SeekBar dpiBar = new android.widget.SeekBar(this);
        dpiBar.setMax(480 - 120);
        dpiBar.setProgress(320 - 120);
        android.widget.TextView dpiLabel = new android.widget.TextView(this);
        dpiLabel.setText("密度 320");
        dpiLabel.setMinWidth((int) (getResources().getDisplayMetrics().density * 70));
        android.widget.LinearLayout.LayoutParams blp =
                new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        blp.leftMargin = pad / 2;
        dpiRow.addView(dpiLabel);
        dpiRow.addView(dpiBar, blp);
        dpiBar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar bar, int progress, boolean fromUser) {
                int dpi = 120 + progress;
                dpiLabel.setText("密度 " + dpi);
                if (fromUser) etDpi.setText(String.valueOf(dpi));
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar bar) {
            }
        });
        box.addView(dpiRow);

        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("自定义副屏分辨率")
                .setView(box)
                .setNegativeButton("取消", null)
                .setNeutralButton("管理存档", (d, w) -> showArchiveManager())
                .setPositiveButton("创建", (d, w) -> {
                    String size = etSize.getText().toString().trim().toLowerCase();
                    String dpi = etDpi.getText().toString().trim();
                    if (!size.matches("\\d+x\\d+") || !dpi.matches("\\d+")) {
                        toast("格式不对：分辨率填 宽x高，DPI 填数字");
                        return;
                    }
                    int w2 = Integer.parseInt(size.split("x")[0]);
                    int h2 = Integer.parseInt(size.split("x")[1]);
                    int d2 = Integer.parseInt(dpi);
                    if (w2 < 120 || h2 < 120 || w2 > 4096 || h2 > 4096 || d2 < 60 || d2 > 1000) {
                        toast("数值超出范围（分辨率 120~4096，DPI 60~1000）");
                        return;
                    }
                    // 按方向整理宽高：竖屏高>宽，横屏宽>高
                    if (rbPortrait.isChecked() && w2 > h2) {
                        int t = w2;
                        w2 = h2;
                        h2 = t;
                    } else if (rbLandscape.isChecked() && h2 > w2) {
                        int t = w2;
                        w2 = h2;
                        h2 = t;
                    }
                    String preset = w2 + "x" + h2 + "/" + d2;
                    toast("自定义副屏：" + preset.replace("/", " / "));
                    ShizukuVirtualDisplayManager.rememberCustom(preset);
                    create(preset);
                })
                .show();
    }

    /** 存档管理：点条目即删除该条。 */
    private void showArchiveManager() {
        java.util.List<String> list = ShizukuVirtualDisplayManager.customSpecs();
        if (list.isEmpty()) {
            toast("还没有自定义分辨率存档");
            return;
        }
        String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++) items[i] = list.get(i).replace("/", " / ") + "　（点击删除）";
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("自定义分辨率存档")
                .setItems(items, (d, which) -> {
                    ShizukuVirtualDisplayManager.removeCustom(list.get(which));
                    toast("已删除：" + list.get(which).replace("/", " / "));
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void create(String preset) {        txtCapabilityDetail.setText("正在创建副屏…");
        ShizukuVirtualDisplayManager.async(this, (displayId, error) -> {
            if (error != null) {
                toast("创建失败：" + error);
            } else {
                toast("副屏已创建，displayId=" + displayId);
                maybeAutoLaunch(displayId);
                refresh();
            }
        }, () -> ShizukuVirtualDisplayManager.createDisplay(preset));
    }

    /** 虚拟屏重建后 displayId 会变，旧任务目标会静默失败——进页面时检测并提醒。 */
    private int lastInvalidTargetToast = -1;

    private void checkTargetAlive(List<ShizukuVirtualDisplayManager.Session> sessions) {
        int target = top.bogey.touch_tool.bean.save.setting.SettingSaver.TARGET_DISPLAY_ID.get();
        if (target <= 0) return;
        for (ShizukuVirtualDisplayManager.Session session : sessions) {
            if (session.displayId == target) return;
        }
        if (lastInvalidTargetToast == target) return;
        lastInvalidTargetToast = target;
        toast("原任务目标副屏 #" + target + " 已不存在（虚拟屏重建后编号会变），"
                + "请点击对应副屏的「识别到此屏」重新指定，否则任务点击会失败");
    }

    /** 副屏启动器：开关打开且选了应用时，建屏完成后自动把应用拉到副屏。 */    private void maybeAutoLaunch(int displayId) {
        if (!top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_AUTO_LAUNCH.get()) return;
        String pkg = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_AUTO_LAUNCH_PKG.get();
        if (pkg.isEmpty()) return;
        // 等副屏桌面就绪再拉应用，太早启动会被系统丢回主屏
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() ->
                ShizukuVirtualDisplayManager.async(this, (error, err) ->
                        toast(err == null ? "已自动在副屏 #" + displayId + " 打开 " + pkg : "自动启动失败：" + err),
                        () -> ShizukuVirtualDisplayManager.launchAppReliable(displayId, pkg)), 1500L);
    }

    private void closeAll() {
        ShizukuVirtualDisplayManager.async(this, (value, error) -> {
            toast(error == null ? "已关闭全部副屏" : "关闭失败：" + error);
            VirtualDisplayNotifier.cancel(this);
            refresh();
        }, () -> {
            ShizukuVirtualDisplayManager.closeAllManual();
            return null;
        });
    }

    private void openHome(int displayId) {
        ShizukuVirtualDisplayManager.async(this, (error, err) -> {
            if (err != null) toast("打开桌面失败：" + err);
        }, () -> ShizukuVirtualDisplayManager.launchHome(displayId));
    }

    private void openPreview(int displayId) {
        android.content.Intent intent = new android.content.Intent(this, VirtualMirrorActivity.class);
        intent.putExtra(VirtualMirrorActivity.EXTRA_DISPLAY_ID, displayId);
        startActivity(intent);
    }

    private void tapTest(ShizukuVirtualDisplayManager.Session session) {
        int x = session.width / 2;
        int y = session.height - 120;
        ShizukuVirtualDisplayManager.async(this, (value, error) -> {
            toast(error == null ? "已点击 (" + x + "," + y + ")" : "失败：" + error);
        }, () -> {
            ShizukuVirtualDisplayManager.tap(session.displayId, x, y);
            return null;
        });
    }

    /** 同一个应用在所有副屏各开一份。 */
    private void pickAppForAll() {
        if (sessionBox.getChildCount() == 0) {
            toast("先建一块副屏");
            return;
        }
        pickApp(-1);
    }

    private void savePreset() {
        ShizukuVirtualDisplayManager.async(this, (value, error) -> {
            toast(error == null ? "已保存当前布局" : "保存失败：" + error);
        }, () -> {
            ShizukuVirtualDisplayManager.savePreset();
            return null;
        });
    }

    private void applyPreset() {
        ShizukuVirtualDisplayManager.async(this, (value, error) -> {
            toast(error == null ? "已按预设恢复" : "恢复失败：" + error);
            refresh();
        }, ShizukuVirtualDisplayManager::applyPreset);
    }

    /** 重启副屏：按原尺寸重建并拉回原应用；目标屏自动迁移到新屏。应用被占用时自动热启动不杀进程 */
    private void restartOne(int displayId) {
        toast("正在重启副屏 #" + displayId + "…");
        ShizukuVirtualDisplayManager.async(this, (value, error) -> {
            if (error == null) {
                String decision = ShizukuVirtualDisplayManager.lastRestartDecision;
                toast("副屏已重启，新编号 #" + value + (decision.isEmpty() ? "" : "：" + decision));
            } else {
                toast("重启失败：" + error);
            }
            refresh();
        }, () -> ShizukuVirtualDisplayManager.restartDisplay(displayId));
    }

    /** 运行日志对话框：守护/建屏/关屏重要事件最近 150 条，可复制给开发者排查。 */
    private void showRunLog() {
        String logs = ShizukuVirtualDisplayManager.recentLogs();
        final String text = logs.isEmpty()
                ? "（暂无日志。建屏、关屏、守护恢复等事件会记录在这里）" : logs;
        android.widget.TextView view = new android.widget.TextView(this);
        view.setText(text);
        view.setTextIsSelectable(true);
        view.setTextSize(11);
        view.setPadding(48, 32, 48, 32);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(view);
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("虚拟屏运行日志")
                .setView(scroll)
                .setPositiveButton("复制", (d, w) -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("vd-log", text));
                    toast("已复制全部日志");
                })
                .setNeutralButton("清空", (d, w) -> {
                    ShizukuVirtualDisplayManager.clearRecentLogs();
                    toast("已清空");
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 刷新率诊断：确认 ROM 是否把副屏压在低刷新率上；可一键强制全局 120Hz 或恢复自适应。 */
    private void showRefreshDiag() {
        toast("正在读取各屏刷新率…");
        ShizukuVirtualDisplayManager.async(this, (text, error) -> {
            if (error != null) {
                toast("诊断失败：" + error);
                return;
            }
            android.widget.TextView view = new android.widget.TextView(this);
            view.setText(text);
            view.setTextIsSelectable(true);
            view.setTextSize(11);
            view.setPadding(48, 32, 48, 32);
            android.widget.ScrollView scroll = new android.widget.ScrollView(this);
            scroll.addView(view);
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                    .setTitle("刷新率诊断")
                    .setView(scroll)
                    .setPositiveButton("强制 120Hz", (d, w) -> {
                        new Thread(() -> ShizukuVirtualDisplayManager.setGlobalHighRefreshRate(true), "vd-refresh").start();
                        toast("已下发，滑动副屏应用试试手感；耗电略增，可随时恢复");
                    })
                    .setNeutralButton("恢复自适应", (d, w) -> {
                        new Thread(() -> ShizukuVirtualDisplayManager.setGlobalHighRefreshRate(false), "vd-refresh").start();
                        toast("已恢复系统自适应刷新率");
                    })
                    .setNegativeButton("复制", (d, w) -> {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("vd-refresh", text));
                        toast("已复制诊断内容");
                    })
                    .show();
        }, ShizukuVirtualDisplayManager::buildRefreshRateReport);
    }

    /** 微信读屏兼容开关：系统读屏（TalkBack）与自家服务同挂无障碍列表，绕开 8.0.81 空白节点打击。 */
    private void toggleTalkback(android.view.MenuItem item) {
        boolean turningOn = !item.isChecked();
        toast(turningOn ? "正在开启读屏兼容…" : "正在恢复原设置…");
        ShizukuVirtualDisplayManager.async(this, (result, error) -> {
            if (error != null) {
                toast("操作失败：" + error);
                item.setChecked(false);
                return;
            }
            if (turningOn) {
                if ("already".equals(result)) {
                    item.setChecked(true);
                    toast("系统读屏已在服务列表中，无需重复开启");
                    return;
                }
                if (result == null) {
                    item.setChecked(true);
                    toast("已开启：系统读屏陪跑中，无障碍服务将自动重连（微信页面控件应可拾取）\n"
                            + "注意：TalkBack 可能朗读/高亮焦点，可在系统设置里把读屏音量调 0");
                    return;
                }
                toast(result);
                item.setChecked(false);
            } else {
                item.setChecked(false);
                toast(result == null ? "已恢复原无障碍服务列表" : String.valueOf(result));
            }
        }, turningOn ? ShizukuVirtualDisplayManager::enableTalkBackCompanion : ShizukuVirtualDisplayManager::disableTalkBackCompanion);
    }

    /** 切回主屏诊断：看前台识别/启动入口解析是否正常，可一键试拉起。 */
    private void showBackDiag() {
        toast("正在读取前台焦点…");
        ShizukuVirtualDisplayManager.async(this, (text, error) -> {
            if (error != null) {
                toast("诊断失败：" + error);
                return;
            }
            android.widget.TextView view = new android.widget.TextView(this);
            view.setText(text);
            view.setTextIsSelectable(true);
            view.setTextSize(11);
            view.setPadding(48, 32, 48, 32);
            android.widget.ScrollView scroll = new android.widget.ScrollView(this);
            scroll.addView(view);
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                    .setTitle("切回主屏诊断")
                    .setView(scroll)
                    .setPositiveButton("试切副屏应用回主屏", (d, w) -> {
                        toast("正在搬回…");
                        new Thread(() -> {
                            // 与任务结束 teardown 同逻辑：副屏会话应用优先
                            String pkg = null;
                            for (ShizukuVirtualDisplayManager.Session s : ShizukuVirtualDisplayManager.listSessions()) {
                                if (s.packageName != null && !s.packageName.isEmpty()) {
                                    pkg = s.packageName;
                                    break;
                                }
                            }
                            if (pkg == null) pkg = ShizukuVirtualDisplayManager.mainFrontPackage();
                            final String target = pkg;
                            if (target == null) {
                                runOnUiThread(() -> toast("无切回目标（无副屏会话、前台未识别）"));
                                return;
                            }
                            String err = ShizukuVirtualDisplayManager.backToMainApp(target);
                            runOnUiThread(() -> toast(err == null
                                    ? "已切回 " + target + "（请确认应用是否已回主屏）"
                                    : "切回失败：" + err));
                        }, "vd-back-test").start();
                    })
                    .setNegativeButton("复制", (d, w) -> {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("vd-back-diag", text));
                        toast("已复制诊断内容");
                    })
                    .show();
        }, ShizukuVirtualDisplayManager::buildBackToMainReport);
    }

    /** 崩溃诊断：读系统 dropbox，判定进程是崩溃/ANR/低内存被杀，还是别的。 */
    private void showCrashDiag() {
        toast("正在读取系统崩溃记录…");
        ShizukuVirtualDisplayManager.async(this, (text, error) -> {
            if (error != null) {
                toast("诊断失败：" + error);
                return;
            }
            android.widget.TextView view = new android.widget.TextView(this);
            view.setText(text);
            view.setTextIsSelectable(true);
            view.setTextSize(11);
            view.setPadding(48, 32, 48, 32);
            android.widget.ScrollView scroll = new android.widget.ScrollView(this);
            scroll.addView(view);
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                    .setTitle("崩溃诊断")
                    .setView(scroll)
                    .setPositiveButton("复制", (d, w) -> {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("crash-diag", text));
                        toast("已复制");
                    })
                    .setNegativeButton("关闭", null)
                    .show();
        }, ShizukuVirtualDisplayManager::buildCrashReport);
    }

    /** 截图诊断：逐项实测主屏镜像 / 录屏 / 无障碍截屏，报告可用性与耗时。 */
    private void showShotDiag() {
        top.bogey.touch_tool.service.MainAccessibilityService svc =
                top.bogey.touch_tool.MainApplication.getInstance().getService();
        if (svc == null || !svc.isEnabled()) {
            toast("需要先开启无障碍服务");
            return;
        }
        toast("正在逐项实测截图来源…");
        int mode = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_MAIN_SHOT_MODE.get();
        if (mode == 5 || mode == 6) mode = 0;
        String modeName = switch (mode) {
            case 1 -> "录屏";
            case 2 -> "无障碍截屏";
            case 3 -> "主屏镜像";
            case 4 -> "H.264帧流";
            case 7 -> "无障碍1";
            case 8 -> "隐藏直采";
            default -> "智能";
        };
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            sb.append("—— 截图诊断（当前模式：").append(modeName)
                    .append("｜app v").append(top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser.USER_SERVICE_VERSION)
                    .append("/服务 v").append(top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser.USER_SERVICE_VERSION)
                    .append("）——\n\n");

            // 0) 主屏镜像（DisplayManager 通道）：诊断时清掉会话黑名单重新实测
            top.bogey.touch_tool.service.display.MainScreenMirror.resetBanForDiag();
            String mErr = top.bogey.touch_tool.service.display.MainScreenMirror.start();
            if (mErr == null) {
                android.graphics.Bitmap mB = top.bogey.touch_tool.service.display.MainScreenMirror.getLatestMainFrame();
                if (mB == null) {
                    try { Thread.sleep(1200L); } catch (InterruptedException ignored) { }
                    mB = top.bogey.touch_tool.service.display.MainScreenMirror.getLatestMainFrame();
                }
                if (mB != null && !mB.isRecycled()) {
                    sb.append("⓪ 主屏镜像（DisplayManager）：✅ 正常，已出帧 ")
                            .append(mB.getWidth()).append("x").append(mB.getHeight())
                            .append("｜").append(top.bogey.touch_tool.service.display.MainScreenMirror.diagSnapshot())
                            .append("\n");
                } else {
                    sb.append("⓪ 主屏镜像（DisplayManager）：⚠️ 建屏成功但暂无帧，")
                            .append(top.bogey.touch_tool.service.display.MainScreenMirror.diagSnapshot())
                            .append("（2.5 秒后仍无帧会自动停机回退）\n");
                }
            } else {
                sb.append("⓪ 主屏镜像（DisplayManager）：❌ ").append(mErr)
                        .append(top.bogey.touch_tool.service.display.MainScreenMirror.isBannedForSession()
                                ? "（已加入本会话黑名单，取图不再尝试镜像）" : "").append("\n");
            }
            // ⓪ 镜像同样不在此处 stop：保持运行，让 ④ 端到端实测走真实的「镜像已预热」路径

            // 0c) 隐藏 captureDisplay 直采（shell UserService 反射 captureDisplay，按需当前帧）
            top.bogey.touch_tool.service.display.HiddenDisplayCapture.resetDiag();
            long tDirect = android.os.SystemClock.elapsedRealtime();
            android.graphics.Bitmap directB = top.bogey.touch_tool.service.display.HiddenDisplayCapture.capture();
            long directCost = android.os.SystemClock.elapsedRealtime() - tDirect;
            if (directB != null && !directB.isRecycled()) {
                sb.append("⓪c 隐藏直采（captureDisplay）：✅ 正常，全程 ").append(directCost).append("ms，")
                        .append(directB.getWidth()).append("x").append(directB.getHeight())
                        .append("｜").append(top.bogey.touch_tool.service.display.HiddenDisplayCapture.lastDiag)
                        .append("\n");
            } else {
                sb.append("⓪c 隐藏直采（captureDisplay）：❌ ").append(directCost).append("ms，")
                        .append(top.bogey.touch_tool.service.display.HiddenDisplayCapture.lastError)
                        .append("\n");
            }

            // 0b) H.264 帧流（screenrecord 通道）
            top.bogey.touch_tool.service.display.ShellFrameStream.resetBanForDiag();
            String sErr = top.bogey.touch_tool.service.display.ShellFrameStream.start();
            if (sErr == null) {
                // 轮询 12 秒：要覆盖 screenrecord 首帧 + Surface 失败切无 Surface + 重启取流 + IDR 出帧
                android.graphics.Bitmap sB = top.bogey.touch_tool.service.display.ShellFrameStream.getLatestMainFrame();
                for (int i = 0; i < 40 && (sB == null || sB.isRecycled()); i++) {
                    try { Thread.sleep(300L); } catch (InterruptedException ignored) { }
                    if (!top.bogey.touch_tool.service.display.ShellFrameStream.isRunning()) break;
                    sB = top.bogey.touch_tool.service.display.ShellFrameStream.getLatestMainFrame();
                }
                if (sB != null && !sB.isRecycled()) {
                    sb.append("⓪b H.264 帧流（screenrecord）：✅ 正常，已出帧 ")
                            .append(sB.getWidth()).append("x").append(sB.getHeight()).append("\n");
                } else {
                    sb.append("⓪b H.264 帧流（screenrecord）：⚠️ 进程在但暂无解码帧，")
                            .append(top.bogey.touch_tool.service.display.ShellFrameStream.diagSnapshot()).append("\n");
                }
            } else {
                sb.append("⓪b H.264 帧流（screenrecord）：❌ ").append(sErr)
                        .append(top.bogey.touch_tool.service.display.ShellFrameStream.isBannedForSession()
                                ? "（已加入本会话黑名单）" : "").append("\n");
            }
            // ⓪b 不在此处 stop：保持运行，让 ④ 端到端实测走真实的「流已预热」路径，
            // 与任务运行时一致（常驻流取最新帧）；诊断结束后随会话由服务管理生命周期

            // 1) shell 截屏（screencap）实测
            long tCap = android.os.SystemClock.elapsedRealtime();
            android.graphics.Bitmap cap = svc.getScreenShotByShellCap();
            long cost0 = android.os.SystemClock.elapsedRealtime() - tCap;
            if (cap != null && !cap.isRecycled()) {
                sb.append("① shell 截屏（").append(top.bogey.touch_tool.service.MainAccessibilityService.lastShellCapWasRaw ? "screencap raw" : "screencap PNG兜底").append("）：✅ 正常，全程 ").append(cost0).append("ms，")
                        .append(cap.getWidth()).append("x").append(cap.getHeight())
                        .append("（无频控，可连续调用）\n");
            } else {
                sb.append("① shell 截屏（screencap raw/PNG 兜底均失败）：❌ （").append(cost0).append("ms，需 Shizuku 可用）\n");
            }

            // 2) 录屏
            if (svc.isCaptureEnabled()) {
                long t1 = android.os.SystemClock.elapsedRealtime();
                android.graphics.Bitmap b = svc.getScreenShotByCapture();
                long cost = android.os.SystemClock.elapsedRealtime() - t1;
                if (b != null) {
                    sb.append("② 录屏：✅ 正常，取图 ").append(cost).append("ms，")
                            .append(b.getWidth()).append("x").append(b.getHeight())
                            .append("，帧龄 ").append(top.bogey.touch_tool.service.capture.CaptureService.lastFrameLatencyMs)
                            .append("ms｜").append(top.bogey.touch_tool.service.capture.CaptureService.diagSnapshot()).append("\n");
                } else {
                    sb.append("② 录屏：⚠️ 已授权但取图失败（").append(cost).append("ms）｜")
                            .append(top.bogey.touch_tool.service.capture.CaptureService.diagSnapshot()).append("\n");
                }
            } else {
                sb.append("② 录屏：⏭️ 未授权，跳过（可在工具页开启录屏或跑一次任务补授权）\n");
            }

            // 3) 无障碍截屏
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                long t2 = android.os.SystemClock.elapsedRealtime();
                android.graphics.Bitmap b = svc.getScreenShotByAccessibility();
                long cost = android.os.SystemClock.elapsedRealtime() - t2;
                if (b != null && !b.isRecycled()) {
                    sb.append("③ 无障碍截屏：✅ 正常，取图 ").append(cost).append("ms，")
                            .append(b.getWidth()).append("x").append(b.getHeight())
                            .append("（有约 1 秒系统频控）\n");
                } else {
                    sb.append("③ 无障碍截屏：⚠️ 未取到图（").append(cost)
                            .append("ms，可能触发 1 秒频控）\n");
                }
            } else {
                sb.append("③ 无障碍截屏：⏭️ 系统版本低于 Android 11，不支持\n");
            }

            // 3b) 无障碍1（预截巡逻版）：巡逻需一两拍才有缓存，首测即预热
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                svc.getScreenShotByAccessibilityV1(); // 首调触发巡逻启动（兜底路径）
                try {
                    Thread.sleep(1200); // 等一拍预截落缓存
                } catch (InterruptedException ignored) {
                }
                long t2b = android.os.SystemClock.elapsedRealtime();
                android.graphics.Bitmap b1 = svc.getScreenShotByAccessibilityV1();
                long cost1 = android.os.SystemClock.elapsedRealtime() - t2b;
                if (b1 != null && !b1.isRecycled()) {
                    sb.append("③b 无障碍1（预截巡逻）：✅ 正常，取图 ").append(cost1).append("ms，")
                            .append(b1.getWidth()).append("x").append(b1.getHeight())
                            .append("（巡逻间隔 ").append(top.bogey.touch_tool.service.MainAccessibilityService.patrolInterval)
                            .append("ms｜失败连拍 ").append(top.bogey.touch_tool.service.MainAccessibilityService.patrolFailStreak)
                            .append("｜eco ").append(top.bogey.touch_tool.service.MainAccessibilityService.patrolEco ? "开" : "关")
                            .append("｜最近预截 ")
                            .append(Math.max(0, android.os.SystemClock.elapsedRealtime() - top.bogey.touch_tool.service.MainAccessibilityService.lastPatrolAt))
                            .append("ms 前）\n");
                } else {
                    sb.append("③b 无障碍1（预截巡逻）：⚠️ 未取到图（").append(cost1).append("ms）\n");
                }
            }

            // 4) 端到端实测：按当前模式真实取一张图，判定实际来源与耗时
            top.bogey.touch_tool.service.MainAccessibilityService.lastShotSource = "";
            long t3 = android.os.SystemClock.elapsedRealtime();
            android.graphics.Bitmap end = svc.tryGetMainScreenShot();
            long cost3 = android.os.SystemClock.elapsedRealtime() - t3;
            if (end != null && !end.isRecycled()) {
                sb.append("\n④ 端到端实测（当前模式取图）：✅ ").append(cost3).append("ms，")
                        .append(end.getWidth()).append("x").append(end.getHeight())
                        .append("，实际来源：")                        .append(top.bogey.touch_tool.service.MainAccessibilityService.lastShotSource)
                        .append("｜镜像取图耗时 ").append(top.bogey.touch_tool.service.display.MainScreenMirror.lastFetchCost).append("ms")
                        .append("｜镜像帧龄 ").append(top.bogey.touch_tool.service.display.MainScreenMirror.lastFrameLatencyMs).append("ms")
                        .append("｜帧流链路 ").append(top.bogey.touch_tool.service.display.ShellFrameStream.lastChainLatencyMs).append("ms")
                        .append("｜本次帧龄 ").append(top.bogey.touch_tool.service.MainAccessibilityService.lastShotFrameAgeMs).append("ms")
                        .append(top.bogey.touch_tool.service.MainAccessibilityService.lastShotFallback.isEmpty()
                                ? "" : "｜" + top.bogey.touch_tool.service.MainAccessibilityService.lastShotFallback)
                        .append("\n");
            } else {
                sb.append("\n④ 端到端实测（当前模式取图）：❌ ").append(cost3).append("ms 未取到图\n");
            }

            sb.append("\n提示：智能模式优先级 = 主屏镜像 → 隐藏直采 → H.264 帧流 → 无障碍截屏（频控 1s）→ shell 截屏 → 录屏；"
                    + "镜像/上一级不可用时自动落到下一级，无需手动干预。");
            sb.append("\n\nPhase0 性能统计（P50/P95 + 原始帧直读）：\n")
                    .append(top.bogey.touch_tool.utils.ShotPerf.snapshot());
            String text = sb.toString();
            top.bogey.touch_tool.utils.AppLog.add("截图诊断", "结果", text);
            runOnUiThread(() -> {
                android.widget.TextView view = new android.widget.TextView(this);
                view.setText(text);
                view.setTextIsSelectable(true);
                view.setTextSize(12);
                view.setPadding(48, 32, 48, 32);
                android.widget.ScrollView scroll = new android.widget.ScrollView(this);
                scroll.addView(view);
                new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                        .setTitle("截图诊断")
                        .setView(scroll)
                        .setPositiveButton("复制", (d, w) -> {
                            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("shot-diag", text));
                            toast("已复制");
                        })
                        .setNegativeButton("关闭", null)
                        .show();
            });
        }, "shot-diag").start();
    }

    private void closeOne(int displayId) {        ShizukuVirtualDisplayManager.async(this, (value, error) -> {
            toast(error == null ? "已关闭副屏 #" + displayId : "关闭失败：" + error);
            refresh();
        }, () -> {
            ShizukuVirtualDisplayManager.closeDisplayManual(displayId);
            return null;
        });
    }

    private void pickApp(int displayId) {
        showAppPicker("选择要拉到副屏的应用", pkg -> launch(displayId, pkg));
    }

    /** 副屏启动器：只选择不启动，选完存设置供建屏后自动打开。 */
    private void pickAutoLaunchApp() {
        showAppPicker("选择建屏后自动打开的应用", pkg -> {
            top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_AUTO_LAUNCH_PKG.set(pkg);
            updateAutoLaunchLabel();
            toast("已设为自动启动：" + pkg);
        });
    }

    /** 按钮文本显示当前选中的自动启动应用。 */
    private void updateAutoLaunchLabel() {
        String pkg = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_AUTO_LAUNCH_PKG.get();
        findViewById(R.id.btnAutoLaunchApp).setEnabled(true);
        ((android.widget.TextView) findViewById(R.id.btnAutoLaunchApp)).setText(
                pkg.isEmpty() ? "选择自动启动的应用" : "自动启动：" + pkg + "（点击更换）");
    }

    /** 通用应用选择器：带搜索过滤的应用列表，选中回调包名。 */
    private void showAppPicker(String title, java.util.function.Consumer<String> onPick) {
        PackageManager packageManager = getPackageManager();
        List<ResolveInfo> apps = packageManager.queryIntentActivities(
                new android.content.Intent(android.content.Intent.ACTION_MAIN)
                        .addCategory(android.content.Intent.CATEGORY_LAUNCHER), 0);
        List<ResolveInfo> sorted = new ArrayList<>(apps);
        sorted.sort(Comparator.comparing(o -> String.valueOf(o.loadLabel(packageManager))));
        List<String> allNames = new ArrayList<>();
        List<String> allPackages = new ArrayList<>();
        for (ResolveInfo info : sorted) {
            if (info.activityInfo == null) continue;
            String pkg = info.activityInfo.packageName;
            if (pkg.equals(getPackageName()) || allPackages.contains(pkg)) continue;
            allNames.add(info.loadLabel(packageManager) + "\n" + pkg);
            allPackages.add(pkg);
        }

        // 应用太多翻着累：标题下加搜索框，实时过滤（应用名和包名都能搜）
        android.widget.EditText search = new android.widget.EditText(this);
        search.setHint("搜索应用名或包名");
        search.setSingleLine(true);
        search.setTextSize(15f);

        List<String> shownNames = new ArrayList<>(allNames);
        List<String> shownPackages = new ArrayList<>(allPackages);
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, shownNames);
        android.widget.ListView list = new android.widget.ListView(this);
        list.setAdapter(adapter);
        list.setDividerHeight(0);

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) top.bogey.touch_tool.utils.DisplayUtil.dp2px(this, 8);
        box.setPadding(pad, pad, pad, 0);
        box.addView(search);
        box.addView(list, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                (int) top.bogey.touch_tool.utils.DisplayUtil.dp2px(this, 400)));

        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("取消", null)
                .create();
        list.setOnItemClickListener((parent, view, position, id) -> {
            String pkg = shownPackages.get(position);
            dialog.dismiss();
            onPick.accept(pkg);
        });
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                String query = s.toString().trim().toLowerCase();
                shownNames.clear();
                shownPackages.clear();
                for (int i = 0; i < allNames.size(); i++) {
                    if (query.isEmpty() || allNames.get(i).toLowerCase().contains(query)) {
                        shownNames.add(allNames.get(i));
                        shownPackages.add(allPackages.get(i));
                    }
                }
                adapter.notifyDataSetChanged();
                list.setSelection(0);
            }
        });
        dialog.show();
    }

    private void launch(int displayId, String packageName) {
        if (displayId < 0) {
            ShizukuVirtualDisplayManager.async(this, (error, err) -> {
                if (err != null) {
                    toast("多开失败：" + err);
                } else {
                    toast("已在所有副屏启动 " + packageName);
                    refresh();
                }
            }, () -> ShizukuVirtualDisplayManager.launchOnAll(packageName));
            return;
        }
        ShizukuVirtualDisplayManager.async(this, (error, err) -> {
            if (err != null) {
                toast("启动失败：" + err);
            } else {
                toast("已在副屏 #" + displayId + " 启动");
                refresh();
            }
        }, () -> ShizukuVirtualDisplayManager.launchApp(getApplicationContext(), displayId, packageName));
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }
}
