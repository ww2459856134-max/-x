package top.bogey.touch_tool.service.clipboard;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import top.bogey.touch_tool.MainApplication;

/**
 * 剪贴板历史：剪贴板监听每次成功交付新内容时记录（内容/时间/来源包名），
 * 供工具页「剪贴板历史」查看。SharedPreferences JSON 持久化，最近 50 条，
 * 单条截断 2000 字符（只存展示用，不影响触发链）。同内容连续复制只更新时间戳。
 * 所有访问经 synchronized（deliverNew 主线程 + UI 线程读）。
 */
public final class ClipHistoryStore {
    private static final int MAX_ITEMS = 50;
    private static final int MAX_LEN = 2000;
    private static final String PREFS = "clip_history_prefs";
    private static final String KEY = "history";

    /** at 时间戳(ms)；content 剪贴板文本（已截断）；pkg 来源包名（可 null） */
    public static class Entry {
        public final long at;
        public final String content;
        public final String pkg;

        public Entry(long at, String content, String pkg) {
            this.at = at;
            this.content = content;
            this.pkg = pkg;
        }
    }

    private static final List<Entry> ITEMS = new ArrayList<>();
    private static boolean loaded = false;

    private ClipHistoryStore() {
    }

    /** 剪贴板监听交付新内容时调用；与最后一条相同则只更新时间 */
    public static synchronized void add(String content, String pkg) {
        if (content == null || content.isEmpty()) return;
        if (!top.bogey.touch_tool.bean.save.setting.SettingSaver.CLIP_HISTORY_ENABLE.get()) return;
        load();
        String text = content.length() > MAX_LEN ? content.substring(0, MAX_LEN) : content;
        if (!ITEMS.isEmpty()) {
            Entry head = ITEMS.get(0);
            if (head.content.equals(text)) {
                ITEMS.set(0, new Entry(System.currentTimeMillis(), head.content, pkg != null ? pkg : head.pkg));
                save();
                return;
            }
        }
        ITEMS.add(0, new Entry(System.currentTimeMillis(), text, pkg));
        while (ITEMS.size() > MAX_ITEMS) ITEMS.remove(ITEMS.size() - 1);
        save();
    }

    public static synchronized List<Entry> get() {
        load();
        return new ArrayList<>(ITEMS);
    }

    public static synchronized void clear() {
        ITEMS.clear();
        save();
    }

    private static void load() {
        if (loaded) return;
        loaded = true;
        try {
            Context context = MainApplication.getInstance();
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONArray array = new JSONArray(prefs.getString(KEY, "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                ITEMS.add(new Entry(o.getLong("at"), o.getString("content"), o.optString("pkg", null)));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void save() {
        try {
            Context context = MainApplication.getInstance();
            JSONArray array = new JSONArray();
            for (Entry e : ITEMS) {
                JSONObject o = new JSONObject();
                o.put("at", e.at);
                o.put("content", e.content);
                if (e.pkg != null) o.put("pkg", e.pkg);
                array.put(o);
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY, array.toString()).apply();
        } catch (Throwable ignored) {
        }
    }
}
