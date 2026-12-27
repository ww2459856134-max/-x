package top.bogey.touch_tool.ui.tool.clip;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.databinding.DialogClipHistoryBinding;
import top.bogey.touch_tool.service.clipboard.ClipHistoryStore;

/**
 * 剪贴板历史查看器：列出剪贴板监听交付过的内容（最近 50 条，持久化），
 * 点击条目复制到剪贴板，支持清空。
 */
public final class ClipHistoryDialog {

    private static final SimpleDateFormat FORMAT = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault());

    private ClipHistoryDialog() {
    }

    public static void show(Context context) {
        DialogClipHistoryBinding binding = DialogClipHistoryBinding.inflate(LayoutInflater.from(context));
        List<ClipHistoryStore.Entry> items = ClipHistoryStore.get();

        TextView empty = binding.clipHistoryEmpty;
        empty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        binding.clipHistorySwitch.setChecked(top.bogey.touch_tool.bean.save.setting.SettingSaver.CLIP_HISTORY_ENABLE.get());
        binding.clipHistorySwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            top.bogey.touch_tool.bean.save.setting.SettingSaver.CLIP_HISTORY_ENABLE.set(isChecked);
            // 开关独立生效（2231）：切换时让无障碍服务立即挂起/解除监听，
            // 不需要存在剪贴板触发任务（服务未运行时仅保存，下次启动生效）
            top.bogey.touch_tool.service.MainAccessibilityService service =
                    top.bogey.touch_tool.MainApplication.getInstance().getService();
            if (service != null) service.updateClipboardWatcher();
        });

        BaseAdapter adapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return items.size();
            }

            @Override
            public Object getItem(int position) {
                return items.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View view = convertView;
                if (view == null) {
                    view = LayoutInflater.from(context).inflate(R.layout.item_clip_history, parent, false);
                }
                ClipHistoryStore.Entry entry = items.get(position);
                TextView content = view.findViewById(R.id.clipContent);
                TextView meta = view.findViewById(R.id.clipMeta);
                content.setText(entry.content);
                String metaText = FORMAT.format(new Date(entry.at));
                if (entry.pkg != null && !entry.pkg.isEmpty()) metaText += " · " + entry.pkg;
                meta.setText(metaText);
                return view;
            }
        };
        binding.clipHistoryList.setAdapter(adapter);

        AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.clipboard_history_tool)
                .setView(binding.getRoot())
                .setPositiveButton("关闭", null)
                .setNeutralButton("清空", (d, w) -> {
                    ClipHistoryStore.clear();
                    Toast.makeText(context, R.string.clipboard_history_cleared, Toast.LENGTH_SHORT).show();
                })
                .show();

        binding.clipHistoryList.setOnItemClickListener((parent, view, position, id) -> {
            ClipHistoryStore.Entry entry = items.get(position);
            try {
                ClipboardManager manager = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (manager != null) {
                    manager.setPrimaryClip(ClipData.newPlainText("clip_history", entry.content));
                    Toast.makeText(context, R.string.clipboard_history_copied, Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable ignored) {
            }
            dialog.dismiss();
        });
    }
}
