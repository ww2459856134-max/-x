package top.bogey.touch_tool.ui.tool.log;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.Nullable;

import java.util.List;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.utils.DisplayUtil;

/**
 * 日志时间线视图（_66d）：甘特图式展示每个动作的发生时刻与耗时。
 * 每行一个动作，色块横向位置 = 发生时刻，长度 = 耗时；数据由外层链式推进构建（_66h）。
 * 点击色块回调选中，由外层展示详情。
 */
public class LogTimelineView extends View {
    public static class Entry {
        public String name;
        public long start, end;
        public int color;
        public boolean fail;
        public int depth;
        public LogInfo source;
    }

    public interface OnEntrySelectListener {
        void onSelect(Entry entry);
    }

    // 刻度步长（微秒，_66j）：10µs~10 分钟，按总时长自动选择
    private static final long[] TICK_STEPS = {10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000,
            100000, 200000, 500000, 1000000, 2000000, 5000000, 10000000, 15000000, 30000000, 60000000, 120000000, 300000000, 600000000};

    private final int rowHeight = (int) DisplayUtil.dp2px(getContext(), 36);
    private final int rulerHeight = (int) DisplayUtil.dp2px(getContext(), 22);
    private final int nameWidth = (int) DisplayUtil.dp2px(getContext(), 156);
    private final int depthIndent = (int) DisplayUtil.dp2px(getContext(), 12);
    private final int barHeight = (int) DisplayUtil.dp2px(getContext(), 20);
    private final int hPadding = (int) DisplayUtil.dp2px(getContext(), 8);
    private final int minBarWidth = (int) DisplayUtil.dp2px(getContext(), 3);

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint selectPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint namePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint timePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint tickPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private List<Entry> entries;
    private long t0, t1;
    private float scale = 0;
    private int selected = -1;
    private int accentColor = 0;
    private OnEntrySelectListener listener;

    private final GestureDetector detector = new GestureDetector(getContext(), new GestureDetector.SimpleOnGestureListener() {
        @Override
        public boolean onSingleTapUp(MotionEvent event) {
            if (entries == null || entries.isEmpty()) return false;
            int index = (int) ((event.getY() - rulerHeight) / rowHeight);
            if (index < 0 || index >= entries.size()) return false;
            selected = index;
            invalidate();
            if (listener != null) listener.onSelect(entries.get(index));
            return true;
        }
    });

    public LogTimelineView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        linePaint.setColor(DisplayUtil.getAttrColor(context, com.google.android.material.R.attr.colorOutlineVariant));
        linePaint.setStrokeWidth(DisplayUtil.dp2px(getContext(), 1));
        accentColor = DisplayUtil.getAttrColor(context, androidx.appcompat.R.attr.colorPrimary);
        selectPaint.setColor(accentColor);
        selectPaint.setAlpha(40);
        namePaint.setColor(DisplayUtil.getAttrColor(context, com.google.android.material.R.attr.colorOnSurface));
        namePaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11, getResources().getDisplayMetrics()));
        timePaint.setColor(DisplayUtil.getAttrColor(context, com.google.android.material.R.attr.colorOutline));
        timePaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9, getResources().getDisplayMetrics()));
        tickPaint.setColor(DisplayUtil.getAttrColor(context, com.google.android.material.R.attr.colorOutline));
        tickPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9, getResources().getDisplayMetrics()));
    }

    public void setEntries(List<Entry> list) {
        entries = list;
        selected = -1;
        if (list == null || list.isEmpty()) {
            t0 = t1 = 0;
        } else {
            t0 = list.get(0).start;
            long last = 0;
            for (Entry entry : list) last = Math.max(last, entry.end);
            t1 = last;
            long span = Math.max(t1 - t0, 1000);
            scale = (getMeasuredWidth() > 0)
                    ? (getMeasuredWidth() - nameWidth - hPadding * 2f) / span : 0;
        }
        setMinimumHeight(rulerHeight + (entries == null ? 0 : entries.size() * rowHeight) + hPadding);
        requestLayout();
        invalidate();
    }

    public void setOnEntrySelectListener(OnEntrySelectListener l) {
        listener = l;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        if (entries != null && !entries.isEmpty()) {
            long span = Math.max(t1 - t0, 1000);
            scale = (w - nameWidth - hPadding * 2f) / span;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (entries == null || entries.isEmpty()) return;

        int width = getMeasuredWidth();
        int chartWidth = width - nameWidth - hPadding;

        // 顶部刻度
        long span = Math.max(t1 - t0, 1000);
        long step = 1000;
        for (long s : TICK_STEPS) {
            if (span / s <= 8) {
                step = s;
                break;
            }
        }
        canvas.drawLine(nameWidth, rulerHeight - DisplayUtil.dp2px(getContext(), 4), width - hPadding, rulerHeight - DisplayUtil.dp2px(getContext(), 4), linePaint);
        for (long t = 0; t <= span; t += step) {
            float x = nameWidth + t * scale;
            canvas.drawLine(x, rulerHeight - DisplayUtil.dp2px(getContext(), 4), x, rulerHeight, linePaint);
            String label = relTime(t);
            float textX = Math.min(Math.max(x - tickPaint.measureText(label) / 2, 0), width - tickPaint.measureText(label));
            canvas.drawText(label, textX, rulerHeight - DisplayUtil.dp2px(getContext(), 8), tickPaint);
        }

        // 网格线 + 行
        float y = rulerHeight;
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (i % 2 == 1) {
                rect.set(0, y, width, y + rowHeight);
                selectPaint.setAlpha(12);
                canvas.drawRect(rect, selectPaint);
            }

            // 两行：动作名（按层级缩进，体现嵌套关系）+ 开始~结束 · 耗时
            int indent = hPadding + entry.depth * depthIndent;
            CharSequence name = TextUtils.ellipsize(entry.name, namePaint, nameWidth - indent - hPadding, TextUtils.TruncateAt.END);
            float line1Y = y + rowHeight / 2f - (namePaint.descent() + namePaint.ascent()) / 2 - DisplayUtil.dp2px(getContext(), 5);
            canvas.drawText(name, 0, name.length(), indent, line1Y, namePaint);

            String timeText = relTime(entry.start - t0) + "~" + relTime(entry.end - t0) + " · " + relTime(entry.end - entry.start);
            CharSequence timeCs = TextUtils.ellipsize(timeText, timePaint, nameWidth - indent - hPadding, TextUtils.TruncateAt.END);
            float line2Y = y + rowHeight / 2f - (timePaint.descent() + timePaint.ascent()) / 2 + DisplayUtil.dp2px(getContext(), 6);
            canvas.drawText(timeCs, 0, timeCs.length(), indent, line2Y, timePaint);

            float left = nameWidth + (entry.start - t0) * scale;
            float right = nameWidth + (entry.end - t0) * scale;
            left = Math.max(left, nameWidth);
            right = Math.min(right, nameWidth + chartWidth);
            if (right < left + minBarWidth) right = left + minBarWidth;
            rect.set(left, y + (rowHeight - barHeight) / 2f, right, y + (rowHeight + barHeight) / 2f);
            barPaint.setColor(entry.color);
            canvas.drawRoundRect(rect, barHeight / 3f, barHeight / 3f, barPaint);
            if (entry.fail) {
                Paint stroke = linePaint;
                stroke.setColor(entry.color);
                stroke.setStrokeWidth(DisplayUtil.dp2px(getContext(), 2));
                canvas.drawRoundRect(rect, barHeight / 3f, barHeight / 3f, stroke);
                stroke.setColor(DisplayUtil.getAttrColor(getContext(), com.google.android.material.R.attr.colorOutlineVariant));
                stroke.setStrokeWidth(DisplayUtil.dp2px(getContext(), 1));
            }

            y += rowHeight;
        }

        // 名字列分隔线
        canvas.drawLine(nameWidth - DisplayUtil.dp2px(getContext(), 2), rulerHeight, nameWidth - DisplayUtil.dp2px(getContext(), 2), y, linePaint);

        // 选中行高亮
        if (selected >= 0 && selected < entries.size()) {
            rect.set(0, rulerHeight + selected * rowHeight, width, rulerHeight + (selected + 1) * rowHeight);
            selectPaint.setAlpha(40);
            canvas.drawRect(rect, selectPaint);
        }
    }

    /** 相对时间格式化（微秒入参）：1ms 内显示 µs，100ms 内显示 ms，60s 内显示秒，以上分秒 */
    private String relTime(long us) {
        if (us < 1000) return us + "µs";
        if (us < 100000) return String.format("%.2fms", us / 1000f);
        if (us < 60000000) return String.format("%.2fs", us / 1000000f);
        long totalSec = us / 1000000;
        return (totalSec / 60) + "m" + String.format("%02d", (int) (totalSec % 60)) + "s";
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return detector.onTouchEvent(event) || super.onTouchEvent(event);
    }
}
