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

    public String displayName() {
        return name == null || name.isEmpty() ? "未命名音源" : name;
    }
}
