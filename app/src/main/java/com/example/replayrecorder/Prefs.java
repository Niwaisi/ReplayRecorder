package com.example.replayrecorder;

public class Prefs {
    public static final String NAME = "replay_recorder_prefs";

    public static final String KEY_SAVE_TREE_URI = "save_tree_uri";

    public static final String KEY_BUFFER_SECONDS = "buffer_seconds";
    public static final String KEY_FRAME_RATE = "frame_rate";
    public static final String KEY_QUALITY_LEVEL = "quality_level"; // 0=低画質 1=標準画質 2=高画質

    public static final int DEFAULT_BUFFER_SECONDS = 60;
    public static final int DEFAULT_FRAME_RATE = 30;
    public static final int DEFAULT_QUALITY_LEVEL = 1;

    private Prefs() {
    }
}
