package com.example.replayrecorder;

import android.media.MediaCodec;

import java.nio.ByteBuffer;

/**
 * MediaCodecの出力バッファ1個分を、後で再利用できる形でコピー保持するクラス。
 * MediaCodecから渡されるByteBufferは releaseOutputBuffer() 後に無効になるため、
 * リングバッファに入れる前に中身を必ずコピーする必要がある。
 */
public class EncodedFrame {

    public final TrackType trackType;
    public final byte[] data;
    public final long presentationTimeUs;
    public final int flags;

    public EncodedFrame(TrackType trackType, ByteBuffer buffer, int size,
                         long presentationTimeUs, int flags) {
        this.trackType = trackType;
        this.presentationTimeUs = presentationTimeUs;
        this.flags = flags;

        this.data = new byte[size];
        int oldPosition = buffer.position();
        buffer.get(this.data, 0, size);
        buffer.position(oldPosition);
    }

    public boolean isKeyFrame() {
        return (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
    }
}
