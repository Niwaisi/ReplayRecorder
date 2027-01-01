package com.example.replayrecorder;

public class Prefs {
    public static final String NAME = "replay_recorder_prefs";

    public static final String KEY_SAVE_TREE_URI = "save_tree_uri";

    public static final String KEY_BUFFER_SECONDS = "buffer_seconds";
    public static final String KEY_MIC_ENABLED = "mic_enabled"; // マイク音声を録音に含めるか
    public static final String KEY_LAST_EXIT_LOGGED_TS = "last_exit_logged_ts"; // 終了理由を最後にログへ出した時刻
    public static final String KEY_QUALITY_LEVEL = "quality_level"; // 0=低画質 1=標準画質 2=高画質

    public static final int DEFAULT_BUFFER_SECONDS = 60;
    public static final int DEFAULT_QUALITY_LEVEL = 1;

    private Prefs() {
    }
}
