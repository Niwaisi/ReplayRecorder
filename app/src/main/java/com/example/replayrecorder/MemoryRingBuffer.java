package com.example.replayrecorder;

import android.media.MediaCodec;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * エンコード済みフレーム(映像・音声)を、メモリ上に直近N秒分だけ保持するリングバッファ。
 *
 * 仕組み:
 *  - フレームを「映像キーフレームから次のキーフレーム直前まで」のまとまり(Group)で管理する
 *  - どのGroupも必ず映像キーフレームから始まるので、古いGroupを丸ごと捨てても再生可能
 *  - 指定時間を保持するのに不要になった最古のGroupを、Group単位で破棄する
 *    (そのため実際の保持時間は、指定時間〜指定時間+キーフレーム間隔ぶんになる)
 *  - 各フレームの presentationTimeUs は変更せずそのまま保持する(可変フレームレートのまま保存できる)
 *
 * メモリ使用量が maxBytes を超えた場合は、指定時間より短くなっても古いGroupから破棄する。
 * (Javaヒープを使い切ってOutOfMemoryや強制終了になるのを防ぐための安全弁)
 */
public class MemoryRingBuffer {

    private static final String TAG = "MemoryRingBuffer";

    /** 1フレーム分のデータ。 */
    public static class FrameRef {
        public final TrackType trackType;
        public final long presentationTimeUs;
        public final int flags;
        public final int size;
        private final byte[] data;

        FrameRef(TrackType trackType, long presentationTimeUs, int flags, byte[] data) {
            this.trackType = trackType;
            this.presentationTimeUs = presentationTimeUs;
            this.flags = flags;
            this.size = data.length;
            this.data = data;
        }

        public boolean isKeyFrame() {
            return (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        }
    }

    /** 映像キーフレームから、次のキーフレームの直前までのフレームのまとまり */
    private static class Group {
        final List<FrameRef> frames = new ArrayList<>();
        long startVideoPtsUs = -1;
        long bytes = 0;
    }

    /**
     * 保存処理用に固定した、ある時点のバッファの内容。
     * フレームへの参照を持つだけでコピーはしないので、保存中にバッファから
     * 古いフレームが破棄されても、この中のデータは有効なまま。
     */
    public static class Snapshot implements Closeable {
        public final List<FrameRef> frames;

        Snapshot(List<FrameRef> frames) {
            this.frames = frames;
        }

        public byte[] read(FrameRef ref) {
            return ref.data;
        }

        @Override
        public void close() {
            // メモリ方式なので解放すべきものはない(try-with-resourcesで使えるように Closeable にしている)
        }
    }

    private final long durationUs;
    private final long maxBytes;
    private final Object lock = new Object();

    private final List<Group> groups = new ArrayList<>();
    private Group current;
    private long totalBytes = 0;
    private long newestVideoPtsUs = -1;
    private boolean capWarningLogged = false;

    public MemoryRingBuffer(long durationUs, long maxBytes) {
        this.durationUs = durationUs;
        this.maxBytes = maxBytes;
    }

    /** MediaCodecの出力バッファの中身をコピーして追加する */
    public void add(TrackType type, ByteBuffer buffer, int offset, int size,
                    long presentationTimeUs, int flags) {
        byte[] data;
        try {
            data = new byte[size];
        } catch (OutOfMemoryError e) {
            // 最後の砦: 録画を止めずに済むよう、直近のGroup以外を捨ててメモリを空ける
            AppLogger.e(TAG, "メモリ不足のため、古いバッファを破棄しました", e);
            dropAllButCurrent();
            return;
        }
        ByteBuffer src = buffer.duplicate();
        src.position(offset);
        src.limit(offset + size);
        src.get(data);

        boolean isVideo = (type == TrackType.VIDEO);
        boolean isKey = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        FrameRef ref = new FrameRef(type, presentationTimeUs, flags, data);

        synchronized (lock) {
            if (current == null) {
                startNewGroup();
            } else if (isVideo && isKey && current.startVideoPtsUs >= 0) {
                startNewGroup(); // 2つ目以降の映像キーフレームで新しいGroupを始める
            }

            if (isVideo) {
                if (current.startVideoPtsUs < 0) {
                    current.startVideoPtsUs = presentationTimeUs;
                }
                newestVideoPtsUs = presentationTimeUs;
            }

            current.frames.add(ref);
            current.bytes += size;
            totalBytes += size;

            trim();
        }
    }

    private void startNewGroup() {
        current = new Group();
        groups.add(current);
    }

    private void trim() {
        // 先頭のGroupを捨てても指定時間分が残るなら捨てる。
        // 最後のGroup(書き込み中)は絶対に捨てない。
        while (groups.size() > 1) {
            Group second = groups.get(1);
            boolean overTime = second.startVideoPtsUs >= 0
                    && newestVideoPtsUs - second.startVideoPtsUs >= durationUs;
            boolean overSize = totalBytes > maxBytes;

            if (!overTime && !overSize) break;

            if (overSize && !overTime && !capWarningLogged) {
                AppLogger.w(TAG, "バッファの合計サイズが上限(" + (maxBytes / 1_000_000)
                        + "MB)を超えたため、指定時間より短く間引いています");
                capWarningLogged = true;
            }

            Group oldest = groups.remove(0);
            totalBytes -= oldest.bytes;
        }
    }

    private void dropAllButCurrent() {
        synchronized (lock) {
            while (groups.size() > 1) {
                Group oldest = groups.remove(0);
                totalBytes -= oldest.bytes;
            }
        }
    }

    /** 保存用に、現在バッファされている全フレームを固定して返す */
    public Snapshot snapshot() {
        synchronized (lock) {
            List<FrameRef> all = new ArrayList<>();
            for (Group g : groups) {
                all.addAll(g.frames);
            }
            return new Snapshot(all);
        }
    }

    /** 現在バッファが保持しているデータ量(バイト) */
    public long totalBytes() {
        synchronized (lock) {
            return totalBytes;
        }
    }

    public void clear() {
        synchronized (lock) {
            groups.clear();
            current = null;
            totalBytes = 0;
            newestVideoPtsUs = -1;
        }
    }
}
