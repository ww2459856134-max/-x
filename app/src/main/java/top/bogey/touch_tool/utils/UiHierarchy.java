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

    /**
     * 解析 dump XML 为 NodeInfo 树（_64r）：供「控件信息」同款全屏选择器复用。
     * 保留完整层级（容器节点也留着，否则子节点区域定位会断链），可点/长按/可编辑计为可用。
     * 节点上限 2000，超出丢弃（防异常页面撑爆绘制）。
     */
    public static java.util.List<top.bogey.touch_tool.bean.other.NodeInfo> parseTree(String xml) {
        java.util.List<top.bogey.touch_tool.bean.other.SavedNodeInfo> topList = new ArrayList<>();
        if (xml == null || xml.isEmpty()) return new ArrayList<>();
        final int[] count = {0};
        try {
            XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
            p.setInput(new StringReader(xml));
            int event = p.getEventType();
            java.util.Deque<top.bogey.touch_tool.bean.other.SavedNodeInfo> stack = new java.util.ArrayDeque<>();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && "node".equals(p.getName())) {
                    if (count[0] < 2000) {
                        top.bogey.touch_tool.bean.other.SavedNodeInfo s = new top.bogey.touch_tool.bean.other.SavedNodeInfo();
                        String cls = safe(p.getAttributeValue(null, "class"));
                        s.clazz = cls;
                        String id = safe(p.getAttributeValue(null, "resource-id"));
                        if (!id.isEmpty()) s.id = id;
                        s.text = safe(p.getAttributeValue(null, "text"));
                        s.desc = safe(p.getAttributeValue(null, "content-desc"));
                        boolean clickable = "true".equals(p.getAttributeValue(null, "clickable"));
                        boolean longClickable = "true".equals(p.getAttributeValue(null, "long-clickable"));
                        boolean editable = "true".equals(p.getAttributeValue(null, "editable"));
                        boolean enabled = !"false".equals(p.getAttributeValue(null, "enabled"));
                        s.usable = enabled && (clickable || longClickable || editable);
                        s.visible = true;
                        s.area = new Rect();
                        parseBounds(p.getAttributeValue(null, "bounds"), s.area);
                        top.bogey.touch_tool.bean.other.SavedNodeInfo parent = stack.peek();
                        if (parent != null) {
                            s.index = parent.children.size() + 1;
                            parent.children.add(s);
                        } else {
                            topList.add(s);
                        }
                        count[0]++;
                        stack.push(s);
                    } else {
                        stack.push(null); // 占位：超限节点不建数据，但层级深度要保持
                    }
                } else if (event == XmlPullParser.END_TAG && "node".equals(p.getName())) {
                    stack.pop();
                }
                event = p.next();
            }
        } catch (Throwable ignored) {
        }
        // 全部解析完后统一转换（XML 深度优先：根开始时子节点尚未出现）
        java.util.List<top.bogey.touch_tool.bean.other.NodeInfo> roots = new ArrayList<>();
        for (top.bogey.touch_tool.bean.other.SavedNodeInfo s : topList) {
            roots.add(new top.bogey.touch_tool.bean.other.NodeInfo(s));
        }
        return roots;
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
