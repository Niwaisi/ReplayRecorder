package com.example.replayrecorder;

import android.media.MediaCodec;

import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * エンコード済みフレームをメモリではなくストレージ(キャッシュ領域)に保持するリングバッファ。
 *
 * メモリ上に保持する方式だと、高画質・長時間の組み合わせでアプリのメモリ使用量が増え、
 * Androidに強制終了(Low Memory Killer)されたりOutOfMemoryになったりする。
 * この方式ならメモリ上にはフレームの「索引」(数十バイト/フレーム)しか持たないため、
 * メモリ使用量は録画時間や画質にほぼ依存しない。
 *
 * 仕組み:
 *  - フレームを約10秒ごとのセグメントファイルに追記していく
 *  - セグメントの切り替えは映像キーフレームの位置で行う
 *    (どのセグメントも必ずキーフレームから始まるので、古いものを丸ごと削除しても再生可能)
 *  - 指定時間を保持するのに不要になった最古のセグメントをファイルごと削除する
 *  - 保存中に削除されないよう、保存処理(Snapshot)は参照カウントでセグメントを保護する
 */
public class DiskRingBuffer {

    private static final String TAG = "DiskRingBuffer";
    private static final long SEGMENT_US = 10_000_000L; // 約10秒ごとにセグメントを切り替え

    /** 1フレーム分の索引。実データはセグメントファイルの offset 位置にある */
    public static class FrameRef {
        public final TrackType trackType;
        public final long presentationTimeUs;
        public final int flags;
        public final int size;
        private final Segment segment;
        private final long offset;

        FrameRef(TrackType trackType, long presentationTimeUs, int flags,
                 int size, Segment segment, long offset) {
            this.trackType = trackType;
            this.presentationTimeUs = presentationTimeUs;
            this.flags = flags;
            this.size = size;
            this.segment = segment;
            this.offset = offset;
        }

        public boolean isKeyFrame() {
            return (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        }
    }

    private static class Segment {
        final File file;
        final FileChannel channel;
        final List<FrameRef> frames = new ArrayList<>();
        long writePos = 0;
        long startVideoPtsUs = -1;
        int refCount = 1; // 1 = バッファ自身が所有している分

        Segment(File file) throws IOException {
            this.file = file;
            this.channel = new RandomAccessFile(file, "rw").getChannel();
        }

        /** 参照を1つ手放す。誰も使っていなければファイルを閉じて削除する */
        void release() {
            refCount--;
            if (refCount <= 0) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                }
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    /** 保存処理用に固定した、ある時点のバッファの内容。使い終わったら close() すること */
    public class Snapshot implements Closeable {
        private final List<Segment> segments;
        public final List<FrameRef> frames;

        Snapshot(List<Segment> segments, List<FrameRef> frames) {
            this.segments = segments;
            this.frames = frames;
        }

        /** フレームの実データをストレージから読み出す */
        public byte[] read(FrameRef ref) throws IOException {
            ByteBuffer bb = ByteBuffer.allocate(ref.size);
            long pos = ref.offset;
            while (bb.hasRemaining()) {
                int n = ref.segment.channel.read(bb, pos);
                if (n < 0) throw new EOFException("セグメントファイルの読み出し中にEOFに達しました");
                pos += n;
            }
            return bb.array();
        }

        @Override
        public void close() {
            synchronized (lock) {
                for (Segment s : segments) {
                    s.release();
                }
            }
        }
    }

    private final File dir;
    private final long durationUs;
    private final long maxBytes;
    private final Object lock = new Object();

    private final List<Segment> segments = new ArrayList<>();
    private Segment current;
    private long totalBytes = 0;
    private long newestVideoPtsUs = -1;
    private int segmentCounter = 0;
    private boolean diskCapWarningLogged = false;

    public DiskRingBuffer(File dir, long durationUs, long maxBytes) {
        this.dir = dir;
        this.durationUs = durationUs;
        this.maxBytes = maxBytes;

        // 前回の録画が異常終了した場合に残った古いファイルを掃除する
        if (dir.exists()) {
            File[] leftovers = dir.listFiles();
            if (leftovers != null) {
                for (File f : leftovers) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } else {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
    }

    /**
     * MediaCodecの出力バッファの中身を、そのままストレージに追記する。
     * (メモリ上に byte[] としてコピーを持たない)
     */
    public void add(TrackType type, ByteBuffer buffer, int offset, int size,
                    long presentationTimeUs, int flags) {
        synchronized (lock) {
            try {
                boolean isVideo = (type == TrackType.VIDEO);
                boolean isKey = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;

                // 約10秒経過後の最初の映像キーフレームでセグメントを切り替える
                if (current == null) {
                    startNewSegment();
                } else if (isVideo && isKey && current.startVideoPtsUs >= 0
                        && presentationTimeUs - current.startVideoPtsUs >= SEGMENT_US) {
                    startNewSegment();
                }

                if (isVideo) {
                    if (current.startVideoPtsUs < 0) {
                        current.startVideoPtsUs = presentationTimeUs;
                    }
                    newestVideoPtsUs = presentationTimeUs;
                }

                ByteBuffer src = buffer.duplicate();
                src.position(offset);
                src.limit(offset + size);

                long pos = current.writePos;
                while (src.hasRemaining()) {
                    pos += current.channel.write(src, pos);
                }

                current.frames.add(new FrameRef(
                        type, presentationTimeUs, flags, size, current, current.writePos));
                current.writePos += size;
                totalBytes += size;

                trim();
            } catch (IOException e) {
                AppLogger.e(TAG, "バッファのストレージ書き込みに失敗しました", e);
            }
        }
    }

    private void startNewSegment() throws IOException {
        File f = new File(dir, "seg_" + (segmentCounter++) + ".bin");
        current = new Segment(f);
        segments.add(current);
    }

    private void trim() {
        // 先頭のセグメントを削除しても、指定時間分が残るなら削除する。
        // 最後のセグメント(書き込み中)は絶対に消さない。
        while (segments.size() > 1) {
            Segment second = segments.get(1);
            boolean overTime = second.startVideoPtsUs >= 0
                    && newestVideoPtsUs - second.startVideoPtsUs >= durationUs;
            boolean overSize = totalBytes > maxBytes;

            if (!overTime && !overSize) break;

            if (overSize && !overTime && !diskCapWarningLogged) {
                AppLogger.w(TAG, "バッファの合計サイズが上限(" + (maxBytes / 1_000_000)
                        + "MB)を超えたため、指定時間より短く間引いています");
                diskCapWarningLogged = true;
            }

            Segment oldest = segments.remove(0);
            totalBytes -= oldest.writePos;
            oldest.release();
        }
    }

    /** 保存用に、現在バッファされている全フレームの索引を固定して返す */
    public Snapshot snapshot() {
        synchronized (lock) {
            List<Segment> segs = new ArrayList<>(segments);
            List<FrameRef> all = new ArrayList<>();
            for (Segment s : segs) {
                all.addAll(s.frames);
                s.refCount++; // 保存中に削除されないよう保護
            }
            return new Snapshot(segs, all);
        }
    }

    public void clear() {
        synchronized (lock) {
            for (Segment s : segments) {
                s.release();
            }
            segments.clear();
            current = null;
            totalBytes = 0;
            newestVideoPtsUs = -1;
        }
    }
}
