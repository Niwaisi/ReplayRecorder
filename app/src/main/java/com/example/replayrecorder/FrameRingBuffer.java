package com.example.replayrecorder;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 直近 durationUs 分のエンコード済みフレーム(映像・音声混在)を時系列で保持する。
 * 新しいフレームが追加されるたびに、バッファ長を超えた古いフレームを間引く。
 *
 * さらに、合計バイト数が maxBytes を超えないようにも制限する。
 * 高画質・長時間・高フレームレートを組み合わせるとメモリ使用量が青天井になり
 * OutOfMemoryでクラッシュしてしまうため、時間ベースの制限より優先して働く
 * 「安全弁」として合計サイズでも間引きを行う。
 *
 * 保存時は、保持している範囲の中から直近の映像キーフレームを探し、
 * そこから現在までを1本のmp4として書き出す設計にしている
 * (H.264はキーフレームからしかデコードを開始できないため)。
 */
public class FrameRingBuffer {

    private static final String TAG = "FrameRingBuffer";

    private final long durationUs;
    private final long maxBytes;
    private final Deque<EncodedFrame> frames = new ArrayDeque<>();
    private final Object lock = new Object();

    private long totalBytes = 0;
    private boolean memoryCapWarningLogged = false;

    public FrameRingBuffer(long durationUs, long maxBytes) {
        this.durationUs = durationUs;
        this.maxBytes = maxBytes;
    }

    public void add(EncodedFrame frame) {
        synchronized (lock) {
            frames.addLast(frame);
            totalBytes += frame.data.length;
            trim();
        }
    }

    private void trim() {
        EncodedFrame newest = frames.peekLast();
        if (newest == null) return;

        // 1. 指定された時間より古いフレームを間引く
        long cutoff = newest.presentationTimeUs - durationUs;
        while (!frames.isEmpty() && frames.peekFirst().presentationTimeUs < cutoff) {
            removeOldest();
        }

        // 2. それでも合計サイズが上限を超えていれば、時間に関係なく間引く
        //    (高画質×長時間×高フレームレートの組み合わせでのOOM対策)
        if (totalBytes > maxBytes) {
            if (!memoryCapWarningLogged) {
                AppLogger.w(TAG, "合計バッファサイズが上限(" + (maxBytes / 1_000_000) +
                        "MB)を超えたため、指定時間より短く間引いています。" +
                        "録画時間・フレームレート・画質の組み合わせを見直すことをおすすめします。");
                memoryCapWarningLogged = true;
            }
            while (!frames.isEmpty() && totalBytes > maxBytes) {
                removeOldest();
            }
        }
    }

    private void removeOldest() {
        EncodedFrame removed = frames.removeFirst();
        totalBytes -= removed.data.length;
    }

    /** 現在バッファされている全フレームのスナップショット(コピー)を返す */
    public List<EncodedFrame> snapshot() {
        synchronized (lock) {
            return new ArrayList<>(frames);
        }
    }

    public void clear() {
        synchronized (lock) {
            frames.clear();
            totalBytes = 0;
        }
    }
}
