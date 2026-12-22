package top.bogey.touch_tool.utils;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

import android.graphics.Rect;

/**
 * 页面控件树解析（_64）：uiautomator dump XML → 扁平控件列表。
 * 只保留有信息量的节点：有文本 / 可点击 / 有 resource-id。
 */
public final class UiHierarchy {

    public static class Node {
        public String text;    // 显示文本（空串=无）
        public String cls;     // 类名简写（android.widget.Button → Button）
        public String resId;   // 资源 ID（含包名前缀，去掉包名部分）
        public boolean clickable;
        public final Rect bounds = new Rect();

        public String summary() {
            StringBuilder sb = new StringBuilder();
            if (text != null && !text.isEmpty()) sb.append('"').append(text).append("\" ");
            if (resId != null && !resId.isEmpty()) sb.append(resId).append(' ');
            if (cls != null) sb.append(cls);
            if (clickable) sb.append(" [可点]");
            sb.append(' ').append(bounds.toString());
            return sb.toString();
        }
    }

    /** 解析 dump XML，失败返回空列表。xml 可能含 BOM/非 UTF-8 字符，容错解析。 */
    public static List<Node> parse(String xml) {
        List<Node> out = new ArrayList<>();
        if (xml == null || xml.isEmpty()) return out;
        try {
            XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
            p.setInput(new StringReader(xml));
            int event = p.getEventType();
            Node cur = null;
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && "node".equals(p.getName())) {
                    Node n = new Node();
                    n.text = safe(p.getAttributeValue(null, "text"));
                    String cls = safe(p.getAttributeValue(null, "class"));
                    n.cls = cls != null && cls.contains(".") ? cls.substring(cls.lastIndexOf('.') + 1) : cls;
                    String id = safe(p.getAttributeValue(null, "resource-id"));
                    // 去掉包名前缀 com.x.y:id/name → id/name
                    if (id != null && id.contains(":id/")) n.resId = id.substring(id.indexOf(":id/") + 1);
                    n.clickable = "true".equals(p.getAttributeValue(null, "clickable"));
                    parseBounds(p.getAttributeValue(null, "bounds"), n.bounds);
                    boolean keep = (n.text != null && !n.text.isEmpty()) || n.clickable || (n.resId != null && !n.resId.isEmpty());
                    if (keep && out.size() < 300) out.add(n);
                    cur = n;
                } else if (event == XmlPullParser.END_TAG && "node".equals(p.getName())) {
                    cur = null;
                } else if (event == XmlPullParser.TEXT && cur != null) {
                    // uiautomator 通常属性带 text，TEXT 里出现的一般是空白，忽略
                }
                event = p.next();
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static void parseBounds(String s, Rect out) {
        try {
            int i1 = s.indexOf('['), i2 = s.indexOf(']', i1), i3 = s.indexOf('[', i2), i4 = s.indexOf(']', i3);
            String[] a = s.substring(i1 + 1, i2).split(",");
            String[] b = s.substring(i3 + 1, i4).split(",");
            out.set(Integer.parseInt(a[0].trim()), Integer.parseInt(a[1].trim()),
                    Integer.parseInt(b[0].trim()), Integer.parseInt(b[1].trim()));
        } catch (Throwable ignored) {
        }
    }
}
