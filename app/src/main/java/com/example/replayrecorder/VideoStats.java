package com.example.replayrecorder;

import java.util.Locale;

/**
 * 映像エンコーダーが実際に出力しているフレームレート等を、一定間隔でログに出す診断用クラス。
 *
 * 「画面は120fpsなのに動画は40fps」のような現象の原因(エンコーダーの処理能力、
 * レート制御によるフレームの間引き、コールバックの詰まり、画面の更新が少ない、など)を
 * 切り分けるための材料を記録する。
 *
 * 映像エンコーダーのコールバックスレッドからのみ呼ぶこと(同期はしていない)。
 */
class VideoStats {

    private static final String TAG = "VideoStats";
    private static final long REPORT_INTERVAL_US = 5_000_000L; // 5秒ごとにログ出力
    private static final long GAP_THRESHOLD_US = 100_000L;     // 100ms以上の空白を「途切れ」とみなす

    private long windowStartUs = -1;
    private int frames;
    private int keyFrames;
    private int gaps;
    private long bytes;
    private long lastPtsUs = -1;
    private long intervalSumUs;
    private int intervalCount;
    private long maxIntervalUs;
    private long maxLagUs;

    /**
     * エンコーダーから映像フレームが1つ出力されるたびに呼ぶ。
     *
     * @param ptsUs  フレームのタイムスタンプ(マイクロ秒)
     * @param size   エンコード後のサイズ(バイト)
     * @param isKey  キーフレームかどうか
     */
    void onFrame(long ptsUs, int size, boolean isKey) {
        long nowUs = System.nanoTime() / 1000;
        if (windowStartUs < 0) {
            windowStartUs = nowUs;
        }

        frames++;
        bytes += size;
        if (isKey) keyFrames++;

        // フレーム間隔(タイムスタンプ同士の差)。画面が止まっていた時間は大きな間隔として現れる
        if (lastPtsUs >= 0) {
            long interval = ptsUs - lastPtsUs;
            if (interval >= 0) {
                intervalSumUs += interval;
                intervalCount++;
                if (interval > maxIntervalUs) maxIntervalUs = interval;
                if (interval >= GAP_THRESHOLD_US) gaps++;
            }
        }
        lastPtsUs = ptsUs;

        // 出力遅延 = 「いま」と「フレームのタイムスタンプ」の差。
        // コールバックが詰まっていると、この値が大きく跳ね上がる。
        // (タイムスタンプが同じ時計(単調時計)である前提の参考値)
        long lagUs = nowUs - ptsUs;
        if (lagUs > maxLagUs) maxLagUs = lagUs;

        long elapsedUs = nowUs - windowStartUs;
        if (elapsedUs >= REPORT_INTERVAL_US) {
            report(elapsedUs);
            reset(nowUs);
        }
    }

    private void report(long elapsedUs) {
        double sec = elapsedUs / 1_000_000.0;
        double fps = frames / sec;
        double mbps = (bytes * 8.0) / sec / 1_000_000.0;
        double avgIntervalMs = intervalCount > 0
                ? (intervalSumUs / (double) intervalCount) / 1000.0 : 0;

        AppLogger.i(TAG, String.format(Locale.US,
                "映像統計(%.1f秒): %.1ffps(%dフレーム, うちキーフレーム%d), 実ビットレート=%.1fMbps, "
                        + "フレーム間隔 平均=%.1fms/最大=%.0fms/100ms以上の空白=%d回, "
                        + "出力遅延(参考値) 最大=%.0fms",
                sec, fps, frames, keyFrames, mbps,
                avgIntervalMs, maxIntervalUs / 1000.0, gaps,
                maxLagUs / 1000.0));
    }

    private void reset(long nowUs) {
        windowStartUs = nowUs;
        frames = 0;
        keyFrames = 0;
        gaps = 0;
        bytes = 0;
        intervalSumUs = 0;
        intervalCount = 0;
        maxIntervalUs = 0;
        maxLagUs = 0;
        // lastPtsUs は引き継ぐ(区間をまたぐ間隔も正しく測るため)
    }
}
