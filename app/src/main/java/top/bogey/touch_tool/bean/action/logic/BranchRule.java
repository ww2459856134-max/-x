package top.bogey.touch_tool.bean.action.logic;

import android.graphics.Color;

import androidx.annotation.NonNull;

import com.google.gson.annotations.SerializedName;

import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinArea;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinImage;
import top.bogey.touch_tool.utils.GsonUtil;

/**
 * 分流跳转的单条规则：一条触发条件 + 一个点击后跳转配置。
 * 规则挂在 PinBranchExecute（分支引脚）上，随动作存档一起序列化。
 */
public class BranchRule {
    // 条件类型
    public static final int TYPE_IMAGE = 0;      // 包含图片
    public static final int TYPE_NODE_TEXT = 1;  // 包含控件（按文本）
    public static final int TYPE_NODE_ID = 2;    // 包含控件（按 ID）
    public static final int TYPE_NODE_PATH = 3;  // 包含控件（按路径）
    public static final int TYPE_COLOR = 4;      // 包含颜色
    public static final int TYPE_OCR = 5;        // 包含文字（OCR）
    public static final int TYPE_VARIABLE = 6;   // 变量为真

    @SerializedName("type")
    public int type = TYPE_IMAGE;
    // 未匹配到（取反）：屏幕上不存在该条件时命中
    @SerializedName("not")
    public boolean not = false;

    // 条件内容
    @SerializedName("image")
    public PinImage image = new PinImage();
    @SerializedName("text")
    public String text = "";       // 控件文本 / OCR 文字共用
    @SerializedName("id")
    public String id = "";         // 控件 ID
    @SerializedName("path")
    public String path = "";       // 控件路径
    @SerializedName("color")
    public int color = Color.BLACK;

    // 通用参数
    @SerializedName("similarity")
    public int similarity = 80;    // 图片/颜色/OCR 相似度
    @SerializedName("area")
    public PinArea area = new PinArea();
    @SerializedName("index")
    public int index = 0;          // 第几个元素，0 表示第一个
    @SerializedName("timeout")
    public int timeout = 5000;     // 匹配超时（毫秒）
    @SerializedName("varName")
    public String varName = "";    // 「变量为真」条件的变量名

    // 点击后跳转
    @SerializedName("clickAfter")
    public boolean clickAfter = false;
    @SerializedName("offsetX")
    public int offsetX = 0;
    @SerializedName("offsetY")
    public int offsetY = 0;

    // 命中结果写入的变量名（布尔：是否命中）
    @SerializedName("resultVar")
    public String resultVar = "";

    public BranchRule() {
    }

    // Gson 反序列化不走构造函数：旧存档/异常存档缺字段时对象类型会为 null，这里兜底补默认值
    private Object readResolve() {
        if (image == null) image = new PinImage();
        if (area == null) area = new PinArea();
        if (text == null) text = "";
        if (id == null) id = "";
        if (path == null) path = "";
        if (varName == null) varName = "";
        if (resultVar == null) resultVar = "";
        if (similarity <= 0) similarity = 80;
        if (timeout < 0) timeout = 5000;
        return this;
    }

    public BranchRule copy() {
        return GsonUtil.copy(this, BranchRule.class);
    }

    public boolean isValid() {
        return switch (type) {
            case TYPE_IMAGE -> image != null && image.getImage() != null;
            case TYPE_NODE_TEXT, TYPE_OCR -> text != null && !text.isEmpty();
            case TYPE_NODE_ID -> id != null && !id.isEmpty();
            case TYPE_NODE_PATH -> path != null && !path.isEmpty();
            case TYPE_COLOR -> color != 0;
            case TYPE_VARIABLE -> varName != null && !varName.isEmpty();
            default -> false;
        };
    }

    @NonNull
    @Override
    public String toString() {
        String name = switch (type) {
            case TYPE_IMAGE -> "图片";
            case TYPE_NODE_TEXT -> "控件文本";
            case TYPE_NODE_ID -> "控件ID";
            case TYPE_NODE_PATH -> "控件路径";
            case TYPE_COLOR -> "颜色";
            case TYPE_OCR -> "文字";
            case TYPE_VARIABLE -> "变量";
            default -> "条件";
        };
        String detail = switch (type) {
            case TYPE_IMAGE -> image != null && image.getImage() != null ? "已设置" : "未设置";
            case TYPE_NODE_TEXT, TYPE_OCR -> text == null || text.isEmpty() ? "未设置" : text;
            case TYPE_NODE_ID -> id == null || id.isEmpty() ? "未设置" : id;
            case TYPE_NODE_PATH -> path == null || path.isEmpty() ? "未设置" : "路径";
            case TYPE_COLOR -> "色值";
            case TYPE_VARIABLE -> varName == null || varName.isEmpty() ? "未设置" : varName;
            default -> "";
        };
        StringBuilder builder = new StringBuilder();
        if (not) builder.append("未匹配到 ");
        builder.append(name).append(":").append(detail);
        if (clickAfter) builder.append(" · 点击后");
        return builder.toString();
    }
}
