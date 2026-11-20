package top.bogey.touch_tool.bean.save.setting;

import com.google.gson.annotations.SerializedName;


import android.os.Parcelable;

import com.tencent.mmkv.MMKV;

public class SettingSave<T> {
    @SerializedName("key")
    private final String key;
    @SerializedName("value")
    private T value = null;
    @SerializedName("defaultValue")
    private final T defaultValue;

    // 设置项统一走加密实例（见 SettingSecureStore）；P0-3 修复：不再明文落盘 OCR 密钥
    private final static MMKV mmkv = SettingSecureStore.get();

    public SettingSave(String key, T defaultValue) {
        this.key = key;
        this.defaultValue = defaultValue;
    }

    /** 存储键名，供加密迁移使用 */
    String getKey() {
        return key;
    }

    /** 默认值（同时决定类型），供加密迁移使用 */
    Object getDefaultValue() {
        return defaultValue;
    }

    public T get() {
        if (value != null) return value;
        Object object = switch (defaultValue) {
            case String stringValue -> mmkv.decodeString(key, stringValue);
            case Integer integerValue -> mmkv.decodeInt(key, integerValue);
            case Boolean booleanValue -> mmkv.decodeBool(key, booleanValue);
            case Float floatValue -> mmkv.decodeFloat(key, floatValue);
            case Parcelable parcelableValue -> {
                Parcelable parcelable = mmkv.decodeParcelable(key, parcelableValue.getClass());
                if (parcelable == null) yield defaultValue;
                yield parcelable;
            }
            default -> defaultValue;
        };
        value = (T) object;
        return value;
    }

    public void set(T value) {
        this.value = value;
        switch (value) {
            case String stringValue -> mmkv.encode(key, stringValue);
            case Integer integerValue -> mmkv.encode(key, integerValue);
            case Boolean booleanValue -> mmkv.encode(key, booleanValue);
            case Float floatValue -> mmkv.encode(key, floatValue);
            case Parcelable parcelableValue -> mmkv.encode(key, parcelableValue);
            default -> {
            }
        }
    }
}
