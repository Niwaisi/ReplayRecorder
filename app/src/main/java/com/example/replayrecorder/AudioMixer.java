package com.example.replayrecorder;

/** 内部音声(ステレオ)に、マイク音声(モノラル)を混ぜるための関数。 */
final class AudioMixer {

    private AudioMixer() {
    }

    /**
     * ステレオPCM(L,R,L,R,...)の左右両方に、モノラルPCMを加算する。
     * 加算した結果が16bitの範囲を超える場合は、範囲内に収める(音割れの代わりにクリップ)。
     *
     * @param stereo     ステレオPCM。結果もここに書き戻す
     * @param frames     ステレオのフレーム数(1フレーム=左右の2サンプル)
     * @param mono       モノラルPCM
     * @param monoFrames mono に実際に入っているサンプル数。frames より少ない分は無音として扱う
     */
    static void mixMonoIntoStereo(short[] stereo, int frames, short[] mono, int monoFrames) {
        int n = Math.min(frames, monoFrames);
        for (int f = 0; f < n; f++) {
            int m = mono[f];
            stereo[2 * f] = clip(stereo[2 * f] + m);
            stereo[2 * f + 1] = clip(stereo[2 * f + 1] + m);
        }
    }

    static short clip(int v) {
        if (v > Short.MAX_VALUE) return Short.MAX_VALUE;
        if (v < Short.MIN_VALUE) return Short.MIN_VALUE;
        return (short) v;
    }
}
