package top.bogey.touch_tool.bean.save.model;

import com.google.gson.annotations.SerializedName;

public class OcrRecOutput {
    @SerializedName("index")
    private final int[] index;
    @SerializedName("value")
    private final float value;

    public OcrRecOutput(int[] index, float value) {
        this.index = index;
        this.value = value;
    }

    public int[] getIndex() {
        return index;
    }

    public float getValue() {
        return value;
    }
}
