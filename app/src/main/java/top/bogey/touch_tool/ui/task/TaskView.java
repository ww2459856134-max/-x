package top.bogey.touch_tool.ui.task;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Bundle;
import android.text.Editable;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;
import android.widget.LinearLayout;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.MenuProvider;
import androidx.fragment.app.Fragment;

import com.google.android.material.chip.Chip;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.search.SearchView;
import com.google.android.material.tabs.TabLayout;
import com.google.android.material.tabs.TabLayoutMediator;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.other.Usage;
import top.bogey.touch_tool.bean.save.SearchHistorySaver;
import top.bogey.touch_tool.bean.save.task.TaskSaveListener;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.bean.task.Variable;
import top.bogey.touch_tool.databinding.ViewTagListItemBinding;
import top.bogey.touch_tool.databinding.ViewTaskBinding;
import top.bogey.touch_tool.ui.MainActivity;
import top.bogey.touch_tool.ui.blueprint.selecter.select_action.SelectActionItemRecyclerViewAdapter;
import top.bogey.touch_tool.ui.custom.dialog.EditTaskDialog;
import top.bogey.touch_tool.ui.tool.task_manager.ExportTaskDialog;
import top.bogey.touch_tool.ui.tool.task_manager.ImportTaskDialog;
import top.bogey.touch_tool.ui.tool.task_manager.TaskRecord;
import top.bogey.touch_tool.utils.GsonUtil;
import top.bogey.touch_tool.utils.ThreadUtil;
import top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.DisplayUtil;
import top.bogey.touch_tool.utils.listener.TextChangedListener;

public class TaskView extends Fragment implements TaskSaveListener {
    private ViewTaskBinding binding;
    private MenuItem searchMenuItem = null;

    boolean selecting = false;
    Set<String> selected = new HashSet<>();

    private TaskPageViewAdapter adapter;

    private final MenuProvider menuProvider = new MenuProvider() {

        @Override
        public void onCreateMenu(@NonNull Menu menu, @NonNull MenuInflater menuInflater) {
            menuInflater.inflate(R.menu.menu_task, menu);
            searchMenuItem = menu.findItem(R.id.cleanSearch);
        }

        @Override
        public boolean onMenuItemSelected(@NonNull MenuItem menuItem) {
            if (menuItem.getItemId() == R.id.cleanSearch) {
                binding.searchBar.setText("");
                resetTags();
            }
            return false;
        }
    };

    private final OnBackPressedCallback callback = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            if (selecting) {
                unselectAll();
                hideBottomBar();
            } else {
                binding.searchView.hide();
            }
        }
    };

    @Override
    public void onDestroyView() {
        TaskSaver.getInstance().removeListener(this);
        binding.tasksBox.setAdapter(null);
        super.onDestroyView();
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        getParentFragmentManager().beginTransaction().detach(this).commitAllowingStateLoss();
        getParentFragmentManager().beginTransaction().attach(this).commitAllowingStateLoss();
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        MainActivity activity = (MainActivity) requireActivity();
        activity.getOnBackPressedDispatcher().addCallback(getViewLifecycleOwner(), callback);

        binding = ViewTaskBinding.inflate(inflater, container, false);

        binding.searchBar.addMenuProvider(menuProvider, getViewLifecycleOwner());

        TaskSaver.getInstance().addListener(this);

        TaskSearchItemAdapter searchAdapter = new TaskSearchItemAdapter(this);
        binding.searchBox.setAdapter(searchAdapter);

        binding.searchView.getEditText().addTextChangedListener(new TextChangedListener() {
            @Override
            public void afterTextChanged(Editable s) {
                if (s.length() == 0) {
                    searchAdapter.setTasks("", new ArrayList<>());
                } else {
                    searchAdapter.setTasks(s.toString(), TaskSaver.getInstance().searchTasks(s.toString()));
                }
            }
        });

        binding.searchView.addTransitionListener((searchView, oldState, newState) -> callback.setEnabled(newState == SearchView.TransitionState.SHOWN || selecting));

        binding.searchView.getEditText().setOnEditorActionListener((textView, i, keyEvent) -> {
            Editable text = binding.searchView.getText();
            String textString = text.toString();
            SearchHistorySaver.getInstance().addSearchHistory(textString);
            refreshSearchHistory();
            binding.searchBar.setText(textString);
            resetTags();
            binding.searchView.hide();
            return false;
        });

        binding.cleanButton.setOnClickListener(v -> {
            SearchHistorySaver.getInstance().cleanSearchHistory();
            refreshSearchHistory();
        });
        refreshSearchHistory();

        binding.importButton.setOnClickListener(v -> activity.launcherOpenDocument((code, intent) -> {
            if (code == Activity.RESULT_OK && intent != null) {
                ImportTaskDialog.showDialog(activity, intent.getData());
            }
        }, "*/*"));

        // 分享码导入：优先直接读剪贴板（粘贴容错解码），有码直接进导入对话框，无码再弹手输框
        binding.shareImportButton.setOnClickListener(v -> {
            String clip = getClipboardText();
            TaskRecord clipRecord = tryDecodeShareText(clip);
            if (clipRecord != null) {
                showShareImportHints();
                ImportTaskDialog.showDialog(requireContext(), clipRecord, top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.lastFingerprint);
                return;
            }
            AppUtil.showEditDialog(requireContext(), R.string.task_share_code_import, "", code -> {
                if (code == null || code.trim().isEmpty()) return;
                tryDecodeShareText(code, record -> {
                    if (record == null) {
                        Toast.makeText(requireContext(), getShareDecodeError(), Toast.LENGTH_LONG).show();
                        return;
                    }
                    showShareImportHints();
                    ImportTaskDialog.showDialog(requireContext(), record, top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.lastFingerprint);
                });
            });
        });

        // 分享码生成：把选中任务（含引用的子任务和变量）打包成一段分享码，复制即可发给别人
        binding.shareCodeButton.setOnClickListener(v -> {
            Set<Task> taskSet = new HashSet<>();
            for (String id : selected) {
                Task task = TaskSaver.getInstance().getTask(id);
                if (task == null) continue;
                TaskRecord temp = new TaskRecord(new HashSet<>(Set.of(task)), new HashSet<>());
                taskSet.add(task);
                taskSet.addAll(temp.getTaskReferences(task));
            }

            TaskRecord tempRecord = new TaskRecord(taskSet, new HashSet<>());
            Set<Variable> variableSet = new HashSet<>();
            for (Task task : taskSet) {
                variableSet.addAll(task.getVariableReferences());
            }

            TaskRecord record = new TaskRecord(taskSet, variableSet);
            // 分享文本生成（_46）：短码直接文本；长码优先云端短链（需部署分享服务），
            // 未部署则自动走文件分享（微信传文件不截断，最简单可靠）
            String shareCode = top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.encodeShareText(record);
            if (shareCode == null) {
                Toast.makeText(requireContext(), R.string.task_share_code_invalid, Toast.LENGTH_SHORT).show();
                unselectAll();
                hideBottomBar();
                return;
            }
            if (top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.SEGMENT_SIZE * 2 < shareCode.length()
                    && top.bogey.touch_tool.ui.tool.task_manager.TaskShareCloud.isConfigured()) {
                Toast.makeText(requireContext(), R.string.task_share_cloud_uploading, Toast.LENGTH_SHORT).show();
                top.bogey.touch_tool.ui.tool.task_manager.TaskShareCloud.upload(requireContext(), shareCode, (link, error) -> {
                    if (link != null) {
                        doShareShareText(getString(R.string.task_share_cloud_link_text, link));
                    } else {
                        Toast.makeText(requireContext(), getString(R.string.task_share_cloud_fallback) + "（" + error + "）", Toast.LENGTH_LONG).show();
                        doShareShareText(shareCode);
                    }
                });
            } else if (top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.SEGMENT_SIZE * 2 < shareCode.length()) {
                shareTaskFile(record, shareCode);
            } else {
                doShareShareText(shareCode);
            }

            unselectAll();
            hideBottomBar();
        });

        adapter = new TaskPageViewAdapter(this);
        binding.tasksBox.setAdapter(adapter);
        new TabLayoutMediator(binding.tabBox, binding.tasksBox, (tab, position) -> tab.setText(adapter.tags.get(position))).attach();
        resetTags();

        binding.tagButton.setOnClickListener(v -> new TagView(requireContext(), this).show());

        binding.selectAllButton.setOnClickListener(v -> selectAll());

        binding.deleteButton.setOnClickListener(v -> {
            List<Usage> usages = new ArrayList<>();
            for (String id : selected) {
                usages.addAll(TaskSaver.getInstance().getTaskUses(id));
            }
            if (!usages.isEmpty()) {
                LinearLayout linearLayout = SelectActionItemRecyclerViewAdapter.getTipsLinearLayout(requireContext(), usages, R.string.task_delete_tips);
                new MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.remove_task)
                        .setView(linearLayout)
                        .setPositiveButton(R.string.enter, null)
                        .setNegativeButton(R.string.force_delete, (dialog, which) -> {
                            for (String id : selected) {
                                TaskSaver.getInstance().removeTask(id);
                            }
                            hideBottomBar();
                        })
                        .show();

                int px = (int) DisplayUtil.dp2px(requireContext(), 32);
                DisplayUtil.setViewMargin(linearLayout, px, px / 2, px, px / 2);
            } else {
                AppUtil.showDialog(requireContext(), R.string.remove_tips, result -> {
                    if (result) {
                        for (String id : selected) {
                            TaskSaver.getInstance().removeTask(id);
                        }
                        hideBottomBar();
                    }
                });
            }
        });

        binding.exportButton.setOnClickListener(v -> {
            List<Task> tasks = new ArrayList<>();
            selected.forEach(id -> {
                Task task = TaskSaver.getInstance().getTask(id);
                if (task == null) return;
                tasks.add(task);
            });
            ExportTaskDialog.showDialog(requireContext(), tasks);

            unselectAll();
            hideBottomBar();
        });

        binding.moveButton.setOnClickListener(v -> new TagView(requireContext(), this).show());

        binding.copyButton.setOnClickListener(v -> {
            selected.forEach(id -> {
                Task task = TaskSaver.getInstance().getTask(id);
                if (task == null) return;
                Task copy = task.newCopy();
                if (copy == null) return;
                copy.setTitle(getString(R.string.copy_title, task.getTitle()));
                copy.save();
            });

            unselectAll();
            hideBottomBar();
        });

        binding.addButton.setOnClickListener(v -> {
            String currentTag = getCurrentTag();
            Task task = new Task();
            task.addTag(currentTag);
            EditTaskDialog dialog = new EditTaskDialog(requireContext(), task);
            dialog.setTitle(R.string.task_add);
            dialog.setCallback(result -> {
                if (result) task.save();
            });
            dialog.show();
        });

        return binding.getRoot();
    }

    public void resetTags() {
        CharSequence text = binding.searchBar.getText();
        String string = text.toString();
        if (string.isEmpty()) {
            List<String> tags = TaskSaver.getInstance().getTaskTags();
            adapter.setTags(tags);
            if (searchMenuItem != null) searchMenuItem.setVisible(false);
        } else {
            adapter.search(string);
            if (searchMenuItem != null) searchMenuItem.setVisible(true);
        }
    }

    public void refreshSearchHistory() {
        binding.historyBox.removeAllViews();
        for (String history : SearchHistorySaver.getInstance().getSearchHistory()) {
            ViewTagListItemBinding itemBinding = ViewTagListItemBinding.inflate(LayoutInflater.from(getContext()), binding.historyBox, true);
            Chip chip = itemBinding.getRoot();
            chip.setCloseIconVisible(true);
            chip.setOnCloseIconClickListener(v -> {
                SearchHistorySaver.getInstance().removeSearchHistory(history);
                binding.historyBox.removeView(chip);
            });

            chip.setCheckable(false);
            chip.setText(history);

            chip.setOnClickListener(v -> binding.searchView.getEditText().setText(history));
        }
    }

    public String getCurrentTag() {
        TabLayout.Tab tab = binding.tabBox.getTabAt(binding.tabBox.getSelectedTabPosition());
        if (tab == null || tab.getText() == null) return null;
        return tab.getText().toString();
    }

    public void gotoTargetTag(String tag) {
        for (int i = 0; i < binding.tabBox.getTabCount(); i++) {
            TabLayout.Tab tab = binding.tabBox.getTabAt(i);
            if (tab == null || tab.getText() == null) continue;
            if (tag.equals(tab.getText().toString())) {
                binding.tabBox.selectTab(tab);
            }
        }
    }

    public void showBottomBar() {
        MainActivity activity = MainApplication.getInstance().getActivity();
        if (activity != null) activity.hideBottomNavigation(); // onDetachedFromWindow 可能在 Activity 销毁后触发

        binding.addButton.hide();
        binding.bottomBar.setVisibility(View.VISIBLE);

        selecting = true;
        selected.clear();
        callback.setEnabled(true);
    }

    public void hideBottomBar() {
        MainActivity activity = MainApplication.getInstance().getActivity();
        if (activity != null) activity.showBottomNavigation(); // 同上判空

        binding.addButton.show();
        binding.bottomBar.setVisibility(View.GONE);

        selecting = false;
        selected.clear();
        callback.setEnabled(false);
    }

    public void selectAll() {
        TabLayout.Tab tab = binding.tabBox.getTabAt(binding.tabBox.getSelectedTabPosition());
        if (tab == null || tab.getText() == null) return;

        String tag = tab.getText().toString();
        List<Task> tasks = TaskSaver.getInstance().getTasks(tag);

        boolean flag = true;
        if (selected.size() == tasks.size()) {
            boolean matched = true;
            for (Task task : tasks) {
                if (!selected.contains(task.getId())) {
                    matched = false;
                    break;
                }
            }
            if (matched) {
                flag = false;
            }
        }

        if (flag) {
            tasks.forEach(task -> selected.add(task.getId()));
            adapter.notifyItemChanged(binding.tabBox.getSelectedTabPosition());
        } else {
            unselectAll();
        }
    }

    public void unselectAll() {
        selected.clear();
        adapter.notifyItemChanged(binding.tabBox.getSelectedTabPosition());
    }

    @Override
    public void onCreate(Task task) {
        AppUtil.runOnUiThread(this::resetTags);
    }

    @Override
    public void onUpdate(Task task) {
        AppUtil.runOnUiThread(this::resetTags);
    }

    @Override
    public void onRemove(Task task) {
        AppUtil.runOnUiThread(this::resetTags);
    }

    /** 分享码导入（_43）：读剪贴板纯文本，空/不可读返回 null */
    @Nullable
    private String getClipboardText() {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    requireContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            android.content.ClipData data = cm != null ? cm.getPrimaryClip() : null;
            if (data != null && data.getItemCount() > 0) {
                CharSequence text = data.getItemAt(0).getText();
                return text == null ? null : text.toString();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ---- 分享码体验优化（_46）----

    /** 复制到剪贴板兜底 + 拉起系统分享面板（微信/QQ 一键发送） */
    private void doShareShareText(String text) {
        AppUtil.copyToClipboard(requireContext(), text);
        Toast.makeText(requireContext(), R.string.task_share_code_copied, Toast.LENGTH_SHORT).show();
        android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(android.content.Intent.EXTRA_TEXT, text);
        startActivity(android.content.Intent.createChooser(send, getString(R.string.task_share_code)));
    }

    /**
     * 长码文件分享（_46，简单方案）：任务记录存成 .json 文件拉起系统分享面板，
     * 微信传文件天然不截断，比分段码省事得多；接收方用「导出任务」旁的导入按钮选文件即可。
     * 任何一步失败回退分段码。
     */
    private void shareTaskFile(TaskRecord record, String fallbackCode) {
        try {
            String name = record.getDefaultName(requireContext()).replaceAll("[\\\\/:*?\"<>|]", "_");
            java.io.File dir = new java.io.File(requireContext().getCacheDir(), "share");
            if (!dir.exists()) dir.mkdirs();
            java.io.File file = new java.io.File(dir, name + ".json");
            try (java.io.Writer writer = new java.io.FileWriter(file)) {
                writer.write(GsonUtil.toJson(record));
            }
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(requireContext(),
                    requireContext().getPackageName() + ".file_provider", file);
            android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
            send.setType("application/json");
            send.putExtra(android.content.Intent.EXTRA_STREAM, uri);
            send.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(android.content.Intent.createChooser(send, getString(R.string.task_share_code)));
        } catch (Exception e) {
            doShareShareText(fallbackCode);
        }
    }

    /**
     * 解码分享文本（_46）：普通码直接解；文本含云端分享链接时后台拉取再解。
     * 异步路径（链接）通过 callback 回主线程返回；纯文本码走同步立即返回。
     */
    private void tryDecodeShareText(String text, java.util.function.Consumer<TaskRecord> callback) {
        if (text == null || text.trim().isEmpty()) {
            callback.accept(null);
            return;
        }
        // 云端分享链接：<服务地址>/s/<id>
        String link = top.bogey.touch_tool.ui.tool.task_manager.TaskShareCloud.findLink(text);
        if (link != null) {
            top.bogey.touch_tool.ui.tool.task_manager.TaskShareCloud.fetch(link, (shareCode, error) -> {
                if (shareCode == null) {
                    Toast.makeText(requireContext(), getString(R.string.task_share_cloud_fetch_fail) + "（" + error + "）", Toast.LENGTH_LONG).show();
                    callback.accept(null);
                    return;
                }
                TaskRecord record = top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.decode(shareCode);
                callback.accept(record);
            });
            return;
        }
        callback.accept(top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.decode(text));
    }

    /** 同步解码（只处理纯文本码，无网络），供剪贴板快速判断 */
    @Nullable
    private TaskRecord tryDecodeShareText(String text) {
        if (text == null || top.bogey.touch_tool.ui.tool.task_manager.TaskShareCloud.findLink(text) != null) return null;
        return top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.decode(text);
    }


    /** 上次自动发现弹提示的码指纹，同一码只提示一次 */
    private static long lastClipboardFingerprint = 0;

    /** 解码失败的精确提示（_46）：普通无效 / 截断损坏 / 分段不完整 */
    private String getShareDecodeError() {
        if (top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.ERR_BROKEN.equals(top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.lastError)) {
            return getString(R.string.task_share_code_broken);
        }
        if (top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.ERR_SEGMENT.equals(top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.lastError)) {
            return getString(R.string.task_share_code_segments_missing,
                    top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.segTotal,
                    top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.segHave,
                    top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.segMissing);
        }
        return getString(R.string.task_share_code_invalid);
    }

    /** 解码成功后的导入前提示（_46）：来源版本更高 → 建议先升级；导入过 → 重复导入提醒 */
    private void showShareImportHints() {
        if (top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.lastSourceVersion > AppUtil.getAppVersionCode(requireContext())) {
            Toast.makeText(requireContext(), getString(R.string.task_share_code_from_newer,
                    top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.lastSourceVersion), Toast.LENGTH_LONG).show();
        }
        String history = top.bogey.touch_tool.bean.save.setting.SettingSaver.SHARE_IMPORT_HISTORY.get();
        if (top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.lastFingerprint != 0 && history != null) {
            for (String item : history.split(",")) {
                if (String.valueOf(top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.lastFingerprint).equals(item)) {
                    Toast.makeText(requireContext(), R.string.task_share_code_imported_before, Toast.LENGTH_LONG).show();
                    break;
                }
            }
        }
    }

    /** 剪贴板自动发现（_46）：进页面时剪贴板里有有效分享码/分享链接，Snackbar 轻提示一键导入 */
    @Override
    public void onResume() {
        super.onResume();
        ThreadUtil.execute(() -> {
            try {
                String clip = getClipboardText();
                if (clip == null) return;
                // 链接要走网络拉取，用闭等统一回主线程前收齐结果
                final TaskRecord[] holder = new TaskRecord[1];
                final long[] fp = {0};
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                tryDecodeShareText(clip, record -> {
                    holder[0] = record;
                    fp[0] = top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode.lastFingerprint;
                    latch.countDown();
                });
                latch.await(20, java.util.concurrent.TimeUnit.SECONDS);
                if (holder[0] == null) return;
                if (fp[0] != 0 && fp[0] == lastClipboardFingerprint) return;
                lastClipboardFingerprint = fp[0];
                AppUtil.runOnUiThread(() -> {
                    if (!isAdded()) return;
                    com.google.android.material.snackbar.Snackbar.make(requireView(),
                                    R.string.task_share_code_detected, com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                            .setAction(R.string.task_import, v ->
                                    ImportTaskDialog.showDialog(requireContext(), holder[0], fp[0]))
                            .show();
                });
            } catch (Throwable ignored) {
            }
        });
    }
}
