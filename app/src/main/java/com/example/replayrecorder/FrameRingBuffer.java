package com.example.replayrecorder;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 直近 durationUs 分のエンコード済みフレーム(映像・音声混在)を時系列で保持する。
 * 新しいフレームが追加されるたびに、バッファ長を超えた古いフレームを間引く。
 *
 * 保存時は、保持している範囲の中から直近の映像キーフレームを探し、
 * そこから現在までを1本のmp4として書き出す設計にしている
 * (H.264はキーフレームからしかデコードを開始できないため)。
 */
public class FrameRingBuffer {

    private final long durationUs;
    private final Deque<EncodedFrame> frames = new ArrayDeque<>();
    private final Object lock = new Object();

    public FrameRingBuffer(long durationUs) {
        this.durationUs = durationUs;
    }

    public void add(EncodedFrame frame) {
        synchronized (lock) {
            frames.addLast(frame);
            trim();
        }
    }

    private void trim() {
        EncodedFrame newest = frames.peekLast();
        if (newest == null) return;
        long cutoff = newest.presentationTimeUs - durationUs;
        while (!frames.isEmpty() && frames.peekFirst().presentationTimeUs < cutoff) {
            frames.removeFirst();
        }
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
        }
    }
}
