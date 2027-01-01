package com.example.replayrecorder;

import android.os.Handler;
import android.os.Looper;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 録画サービスの状態(録画中か、マイクがONか)を、アプリ画面に伝えるための共有オブジェクト。
 * サービスと画面は同じプロセスで動くので、static で共有できる。
 * プロセスが終了すれば自然に「録画していない」状態に戻る。
 * 通知は常にメインスレッドで行う。
 */
public final class RecordingState {

    public interface Listener {
        /** 録画の開始・停止が変わったとき */
        void onRecordingStateChanged(boolean recording);

        /** サービス側の都合でマイクのON/OFFが変わったとき(マイクを開始できなかった場合など) */
        void onMicStateChanged(boolean enabled);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private static volatile boolean recording = false;
    private static volatile int bufferSeconds = 0;

    private RecordingState() {
    }

    public static boolean isRecording() {
        return recording;
    }

    /** 録画中のバッファの長さ(秒)。録画していないときは0 */
    public static int getBufferSeconds() {
        return bufferSeconds;
    }

    public static void addListener(Listener listener) {
        if (!LISTENERS.contains(listener)) LISTENERS.add(listener);
    }

    public static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }

    /** サービスから呼ぶ。録画の開始・停止を知らせる */
    public static void setRecording(boolean isRecording, int bufferSec) {
        boolean changed = (recording != isRecording);
        recording = isRecording;
        bufferSeconds = isRecording ? bufferSec : 0;
        if (!changed) return;
        MAIN.post(() -> {
            for (Listener l : LISTENERS) l.onRecordingStateChanged(isRecording);
        });
    }

    /** サービスから呼ぶ。サービス側でマイクのON/OFFが変わったことを知らせる */
    public static void setMicEnabled(boolean enabled) {
        MAIN.post(() -> {
            for (Listener l : LISTENERS) l.onMicStateChanged(enabled);
        });
    }
}
