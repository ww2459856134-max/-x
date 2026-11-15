package top.bogey.touch_tool.bean.save.model;

import com.google.gson.annotations.SerializedName;

public abstract class ModelConfig {
    @SerializedName("modelName")
    private final String modelName;

    public ModelConfig(String modelName) {
        modelName = modelName.replace(LiteRTModel.MODEL_SUFFIX, "");
        this.modelName = modelName;
    }

    public String getModelName() {
        return modelName;
    }
}
