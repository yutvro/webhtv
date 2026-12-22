package com.fongmi.android.tv.music;

public class MusicSource {
    public String id = "";
    public String name = "未命名音源";
    public String description = "";
    public String version = "";
    public String author = "";
    public String homepage = "";
    public String fileName = "";
    public long importedAt;
    /**
     * 是否启用（参与洛雪多源容灾）。用 Boolean 而非 boolean：旧版本 JSON 没有此字段，
     * Gson 反序列化会给 null，null 视为启用，避免升级后已导入音源被误判全部停用。
     */
    public Boolean enabled;
    /** 脚本内容 SHA-256（重复导入同一脚本时去重）；旧数据为空。 */
    public String scriptHash = "";

    public boolean isEnabled() {
        return enabled == null || enabled;
    }

    public String displayName() {
        return name == null || name.isEmpty() ? "未命名音源" : name;
    }
}
