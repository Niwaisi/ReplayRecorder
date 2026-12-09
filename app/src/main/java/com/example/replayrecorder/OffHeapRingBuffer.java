package com.example.replayrecorder;

import android.media.MediaCodec;
import android.os.SharedMemory;
import android.system.ErrnoException;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * エンコード済みフレーム(映像・音声)を、Javaヒープの外(SharedMemory)に保持するリングバッファ。
 *
 * Javaヒープの上限は端末ごとにOSが決めていて(512MBの端末が多い)アプリからは変えられないが、
 * SharedMemory は mmap された領域なのでその上限の対象にならず、1GiB程度まで確保できる。
 * ただし物理メモリ(RAM)は実際に使うので、端末のRAMが少ないとOSに終了させられやすくなる。
 *
 * 仕組み:
 *  - 1枚の大きな領域(アリーナ)に、フレームを先頭から順番に書き込み、末尾まで来たら先頭に戻る
 *  - フレームの位置は「仮想位置(単調に増える数)」で管理し、物理位置は 仮想位置 % アリーナ長
 *  - フレームが領域の末尾をまたぐ場合は、残りを捨てて先頭から書く
 *  - 映像キーフレームから次のキーフレームの直前までを1つのGroupとし、古いGroupを丸ごと破棄する
 *    (どのGroupも映像キーフレームから始まるので、先頭を捨てても再生できる)
 *  - 各フレームの presentationTimeUs は変更せずそのまま保持する(可変フレームレートのまま保存できる)
 *
 * 保存中の安全:
 *  - 保持する量(retainBytes)は、アリーナより少し小さく(slack分)しておく。これにより、
 *    保存中に新しいフレームが書き込まれても、保存中のデータはすぐには上書きされない
 *  - それでも保存に時間がかかりすぎて上書きされそうになった場合は、壊れた動画を作らないよう、
 *    保存側(Snapshot.read)にエラーを返して中断させる
 */
public class OffHeapRingBuffer {

    private static final String TAG = "OffHeapRingBuffer";
    private static final long MIN_CAPACITY_BYTES = 64L * 1024 * 1024;
    private static final long MIN_SLACK_BYTES = 16L * 1024 * 1024;

    /** 1フレーム分の情報(データ本体はアリーナ内にある) */
    public static class FrameRef {
        public final TrackType trackType;
        public final long presentationTimeUs;
        public final int flags;
        public final int size;
        final long vStart; // アリーナ上の仮想位置

        FrameRef(TrackType trackType, long presentationTimeUs, int flags, int size, long vStart) {
            this.trackType = trackType;
            this.presentationTimeUs = presentationTimeUs;
            this.flags = flags;
            this.size = size;
            this.vStart = vStart;
        }

        public boolean isKeyFrame() {
            return (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        }
    }

    /** 映像キーフレームから、次のキーフレームの直前までのフレームのまとまり */
    private static class Group {
        final List<FrameRef> frames = new ArrayList<>();
        final long vStart;
        long startVideoPtsUs = -1;
        long bytes = 0;

        Group(long vStart) {
            this.vStart = vStart;
        }
    }

    /**
     * 保存処理用に固定した、ある時点のバッファの内容。
     * フレームの情報だけを持ち、データは read() のたびにアリーナから読み出す。
     */
    public class Snapshot implements Closeable {
        public final List<FrameRef> frames;
        private long needFromV;     // これより前のデータはもう読まない(lockで保護)
        private boolean invalid;    // 読む前に上書きされた(lockで保護)

        Snapshot(List<FrameRef> frames, long firstV) {
            this.frames = frames;
            this.needFromV = firstV;
        }

        /** フレームのデータを読み出す。上書きされていた場合は IOException を投げる。 */
        public byte[] read(FrameRef ref) throws IOException {
            byte[] out = new byte[ref.size];
            synchronized (lock) {
                if (released) {
                    throw new IOException("録画バッファはすでに解放されています(録画が停止されました)");
                }
                if (invalid) {
                    throw new IOException("保存に時間がかかり、録画バッファが上書きされたため保存を中断しました");
                }
                view.position((int) (ref.vStart % arenaSize));
                view.get(out, 0, ref.size);
                needFromV = ref.vStart + ref.size; // ここまで読んだので、手前の領域は上書きされてもよい
            }
            return out;
        }

        @Override
        public void close() {
            synchronized (lock) {
                activeSnapshots.remove(this);
            }
        }
    }

    private final long durationUs;
    private final SharedMemory sharedMemory;
    private final ByteBuffer arena;
    private final ByteBuffer view;      // arena の複製。lockの中でだけ読み書きに使う
    private final long arenaSize;
    private final long retainBytes;     // 実際に保持できる最大量(アリーナ - slack)
    private final Object lock = new Object();

    private final List<Group> groups = new ArrayList<>();
    private final List<Snapshot> activeSnapshots = new ArrayList<>();
    private Group current;
    private long vHead = 0;
    private long liveBytes = 0;
    private long newestVideoPtsUs = -1;
    private boolean needKeyFrame = false;
    private boolean spaceLimitWarned = false;
    private boolean released = false;

    private OffHeapRingBuffer(long durationUs, SharedMemory sharedMemory, ByteBuffer arena,
                              long retainBytes) {
        this.durationUs = durationUs;
        this.sharedMemory = sharedMemory;
        this.arena = arena;
        this.view = arena.duplicate();
        this.arenaSize = arena.capacity();
        this.retainBytes = retainBytes;
    }

    /**
     * バッファを作る。requestedCapBytes を確保できなければ、少しずつ小さくして再試行する。
     *
     * @param requestedCapBytes 保持したい最大量(バイト)
     * @throws IOException 最小サイズでも確保できなかった場合
     */
    public static OffHeapRingBuffer create(long durationUs, long requestedCapBytes) throws IOException {
        long cap = requestedCapBytes;
        Exception last = null;

        while (cap >= MIN_CAPACITY_BYTES) {
            long slack = Math.max(MIN_SLACK_BYTES, cap / 8);
            long arenaBytes = Math.min(cap + slack, (long) Integer.MAX_VALUE);
            SharedMemory sm = null;
            try {
                sm = SharedMemory.create("replay_buffer", (int) arenaBytes);
                ByteBuffer buf = sm.mapReadWrite();
                long retain = buf.capacity() - slack;
                AppLogger.i(TAG, "ヒープ外バッファを確保しました: 保持上限=" + (retain / (1024 * 1024))
                        + "MiB(領域=" + (buf.capacity() / (1024 * 1024)) + "MiB)");
                return new OffHeapRingBuffer(durationUs, sm, buf, retain);
            } catch (ErrnoException | RuntimeException e) {
                last = e;
                AppLogger.w(TAG, (cap / (1024 * 1024)) + "MiBの確保に失敗したため、小さくして再試行します: " + e);
                if (sm != null) sm.close();
                cap = cap / 4 * 3;
            }
        }
        throw new IOException("ヒープ外バッファを確保できませんでした", last);
    }

    /** 実際に保持できる最大量(バイト) */
    public long capacityBytes() {
        return retainBytes;
    }

    /** MediaCodecの出力バッファの中身をコピーして追加する */
    public void add(TrackType type, ByteBuffer buffer, int offset, int size,
                    long presentationTimeUs, int flags) {
        if (size <= 0) return;

        ByteBuffer src = buffer.duplicate();
        src.position(offset);
        src.limit(offset + size);

        boolean isVideo = (type == TrackType.VIDEO);
        boolean isKey = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;

        synchronized (lock) {
            if (released) return;

            // 容量を使い切って全部捨てた後は、次のキーフレームから再開する
            if (needKeyFrame) {
                if (!(isVideo && isKey)) return;
                needKeyFrame = false;
            }
            if (size > retainBytes) return; // 異常に大きいフレーム

            // 1. 書き込み位置(仮想位置)を決める。末尾をまたぐなら先頭に戻る
            long pos = vHead;
            long phys = pos % arenaSize;
            if (phys + size > arenaSize) {
                pos += arenaSize - phys;
                phys = 0;
            }

            // 2. 映像キーフレームで新しいGroupを始める
            boolean newGroup = (current == null)
                    || (isVideo && isKey && current.startVideoPtsUs >= 0);
            if (newGroup) {
                current = new Group(pos);
                groups.add(current);
            }

            // 3. このフレームを書いた後に、保持量が上限を超えないよう古いGroupを破棄する
            long minVStart = pos + size - retainBytes;
            while (groups.size() > 1 && groups.get(0).vStart < minVStart) {
                if (!spaceLimitWarned) {
                    // 破棄した後に残る範囲が、指定時間に満たなくなるなら警告する(1回だけ)
                    Group next = groups.get(1);
                    long nextStartPts = next.startVideoPtsUs;
                    if (nextStartPts < 0 && next == current && isVideo) {
                        nextStartPts = presentationTimeUs; // 新しいGroupの先頭はこのフレーム
                    }
                    long newestPts = isVideo ? presentationTimeUs : newestVideoPtsUs;
                    if (nextStartPts >= 0 && newestPts >= 0 && newestPts - nextStartPts < durationUs) {
                        AppLogger.w(TAG, "バッファの容量(" + (retainBytes / (1024 * 1024))
                                + "MiB)が上限に達したため、指定時間より短く間引いています");
                        spaceLimitWarned = true;
                    }
                }
                evictOldest();
            }
            if (groups.get(0).vStart < minVStart) {
                // 現在のGroupだけで上限を超えた(キーフレーム間隔が極端に長い場合)
                AppLogger.w(TAG, "1つのキーフレーム区間が容量を超えたため、バッファを破棄しました");
                clearLocked();
                needKeyFrame = true;
                return;
            }

            // 4. 保存中のデータを上書きしてしまうなら、保存側を中断させる(壊れた動画を作らないため)
            long overwriteBelow = pos + size - arenaSize;
            for (Snapshot s : activeSnapshots) {
                if (!s.invalid && s.needFromV < overwriteBelow) {
                    s.invalid = true;
                    AppLogger.w(TAG, "保存中のデータを上書きするため、保存を中断させます");
                }
            }

            // 5. 書き込む
            view.position((int) phys);
            view.put(src);

            FrameRef ref = new FrameRef(type, presentationTimeUs, flags, size, pos);
            if (isVideo) {
                if (current.startVideoPtsUs < 0) {
                    current.startVideoPtsUs = presentationTimeUs;
                }
                newestVideoPtsUs = presentationTimeUs;
            }
            current.frames.add(ref);
            current.bytes += size;
            liveBytes += size;
            vHead = pos + size;

            // 6. 指定された時間より古いGroupを破棄する
            while (groups.size() > 1) {
                Group second = groups.get(1);
                if (second.startVideoPtsUs >= 0
                        && newestVideoPtsUs - second.startVideoPtsUs >= durationUs) {
                    evictOldest();
                } else {
                    break;
                }
            }
        }
    }

    private void evictOldest() {
        Group oldest = groups.remove(0);
        liveBytes -= oldest.bytes;
    }

    private void clearLocked() {
        groups.clear();
        current = null;
        liveBytes = 0;
        newestVideoPtsUs = -1;
    }

    /** 保存用に、現在バッファされている全フレームの情報を固定して返す。使い終わったら close() すること。 */
    public Snapshot snapshot() {
        synchronized (lock) {
            List<FrameRef> all = new ArrayList<>();
            for (Group g : groups) {
                all.addAll(g.frames);
            }
            Snapshot s = new Snapshot(all, all.isEmpty() ? vHead : all.get(0).vStart);
            activeSnapshots.add(s);
            return s;
        }
    }

    /** 現在バッファが保持しているデータ量(バイト) */
    public long totalBytes() {
        synchronized (lock) {
            return liveBytes;
        }
    }

    /** 保持しているフレームを全て破棄する(領域は確保したまま) */
    public void clear() {
        synchronized (lock) {
            clearLocked();
        }
    }

    /** 領域を解放する。以後このバッファは使えない。録画を止めるときに必ず呼ぶこと。 */
    public void release() {
        synchronized (lock) {
            if (released) return;
            released = true;
            clearLocked();
            for (Snapshot s : activeSnapshots) {
                s.invalid = true;
            }
            try {
                SharedMemory.unmap(arena);
            } catch (RuntimeException e) {
                AppLogger.w(TAG, "領域のunmapに失敗しました: " + e);
            }
            sharedMemory.close();
        }
    }
}
