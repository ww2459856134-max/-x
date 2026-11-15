package top.bogey.touch_tool.bean.save.model;

import com.google.gson.annotations.SerializedName;

public class YoloModelConfig extends ModelConfig {
    @SerializedName("needNMS")
    private final boolean needNMS;

    public YoloModelConfig(String modelName, boolean needNMS) {
        super(modelName);
        this.needNMS = needNMS;
    }

    public boolean isNeedNMS() {
        return needNMS;
    }
}
