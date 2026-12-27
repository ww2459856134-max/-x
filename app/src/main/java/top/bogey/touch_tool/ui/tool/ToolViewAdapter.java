package top.bogey.touch_tool.ui.tool;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.List;

import top.bogey.touch_tool.databinding.ViewToolItemBinding;
import top.bogey.touch_tool.utils.AppUtil;

public class ToolViewAdapter extends RecyclerView.Adapter<ToolViewAdapter.ViewHolder> {

    /**
     * 花瓣底座色板（Material 3 Expressive 风格，2233）：
     * 主题三大容器色循环，深浅主题自动跟随；与 Strata 的多彩花形图标观感一致。
     */
    private static final int[] FLOWER_COLORS = {
            com.google.android.material.R.attr.colorPrimaryContainer,
            com.google.android.material.R.attr.colorSecondaryContainer,
            com.google.android.material.R.attr.colorTertiaryContainer,
    };

    private final List<ToolItem> items;

    public ToolViewAdapter(List<ToolItem> items) {
        this.items = items;
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(ViewToolItemBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        holder.refresh(items.get(position), position);
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {
        private final Context context;
        private final ViewToolItemBinding binding;
        private ToolItem item;

        public ViewHolder(@NonNull ViewToolItemBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
            context = binding.getRoot().getContext();

            binding.getRoot().setOnClickListener(v -> ToolView.openTool(context, item.id()));
            binding.link.setOnClickListener(v -> AppUtil.copyToClipboard(context, "tt://open_tool?" + item.id()));
        }

        public void refresh(ToolItem item, int position) {
            this.item = item;
            binding.icon.setImageResource(item.icon());
            binding.title.setText(item.name());
            // 花瓣底座按主题容器色循环上色（2233），动态取主题 attr（深浅主题都正确）
            android.util.TypedValue tv = new android.util.TypedValue();
            context.getTheme().resolveAttribute(FLOWER_COLORS[position % FLOWER_COLORS.length], tv, true);
            // attr 解析到的是颜色资源引用时需二次取色
            int color = tv.type == android.util.TypedValue.TYPE_REFERENCE
                    ? context.getColor(tv.resourceId) : tv.data;
            binding.icon.setBackgroundTintList(android.content.res.ColorStateList.valueOf(color));
        }
    }
}
