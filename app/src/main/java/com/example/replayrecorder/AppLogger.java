package com.example.replayrecorder;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Logcatに出すのと同時に、端末内のテキストファイルにもログを書き出す簡易ロガー。
 * PCを繋がなくても、保存されたファイルを開くだけでログを確認・共有できる。
 *
 * 使い方: Activity/ServiceのonCreate()の先頭で AppLogger.init(this) を呼んでおけば、
 * 以降 AppLogger.i()/w()/e() を android.util.Log と同じ感覚で使える。
 */
public class AppLogger {

    private static final String LOG_FILE_NAME = "replay_recorder_log.txt";
    // これを超えたら古いログを消して書き直す(単純化のため全削除方式)
    private static final long MAX_LOG_FILE_SIZE_BYTES = 1_000_000L; // 約1MB

    private static final SimpleDateFormat TIME_FORMAT =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.JAPAN);

    private static File logFile;

    private AppLogger() {
    }

    /** アプリ内のどこか(Activity/Serviceの onCreate 冒頭など)で一度呼んでおく。複数回呼んでも安全。 */
    public static synchronized void init(Context context) {
        if (logFile != null) return;
        File dir = context.getExternalFilesDir(null);
        if (dir == null) {
            dir = context.getFilesDir();
        }
        logFile = new File(dir, LOG_FILE_NAME);
        installCrashLogger();
    }

    /**
     * アプリがクラッシュしたとき、その原因(スタックトレース)をログファイルに残す。
     * 次回起動後に「ログを共有」で確認できる(PCやLogcatがなくても原因を調べられる)。
     * 元のクラッシュ処理(システムのダイアログ表示など)は、そのまま実行する。
     */
    private static void installCrashLogger() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                writeToFile("E", "CRASH",
                        "未捕捉の例外でアプリが終了します(スレッド: " + thread.getName() + ")", throwable);
            } catch (Throwable ignored) {
                // ログの書き込みに失敗しても、元のクラッシュ処理は必ず続ける
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable);
            }
        });
    }

    public static void i(String tag, String message) {
        Log.i(tag, message);
        writeToFile("I", tag, message, null);
    }

    public static void w(String tag, String message) {
        Log.w(tag, message);
        writeToFile("W", tag, message, null);
    }

    public static void e(String tag, String message) {
        Log.e(tag, message);
        writeToFile("E", tag, message, null);
    }

    public static void e(String tag, String message, Throwable t) {
        Log.e(tag, message, t);
        writeToFile("E", tag, message, t);
    }

    private static synchronized void writeToFile(String level, String tag, String message, Throwable t) {
        if (logFile == null) return; // init()が呼ばれていない場合はファイル出力をスキップ
        try {
            rotateIfNeeded();
            try (PrintWriter writer = new PrintWriter(new FileWriter(logFile, true))) {
                writer.println(TIME_FORMAT.format(new Date()) + " " + level + "/" + tag + ": " + message);
                if (t != null) {
                    writer.println(Log.getStackTraceString(t));
                }
            }
        } catch (IOException e) {
            Log.e("AppLogger", "ログファイルへの書き込みに失敗しました", e);
        }
    }

    private static void rotateIfNeeded() {
        if (logFile.exists() && logFile.length() > MAX_LOG_FILE_SIZE_BYTES) {
            logFile.delete();
        }
    }

    /** ログファイルの場所を返す(共有・削除用) */
    public static File getLogFile() {
        return logFile;
    }

    /** ログファイルを空にする */
    public static synchronized void clear() {
        if (logFile != null && logFile.exists()) {
            logFile.delete();
        }
    }
}
