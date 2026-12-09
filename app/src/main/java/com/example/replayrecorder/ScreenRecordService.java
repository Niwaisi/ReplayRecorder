package com.example.replayrecorder;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Debug;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.util.DisplayMetrics;
import android.util.Pair;
import android.util.Range;
import android.view.Display;
import android.view.Surface;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ScreenRecordService extends Service {

    private static final String TAG = "ScreenRecordService";

    public static final String ACTION_START = "com.example.replayrecorder.START";
    public static final String ACTION_SAVE_REPLAY = "com.example.replayrecorder.SAVE_REPLAY";
    public static final String ACTION_STOP = "com.example.replayrecorder.STOP";
    public static final String EXTRA_RESULT_CODE = "extra_result_code";
    public static final String EXTRA_RESULT_DATA = "extra_result_data";

    private static final String NOTIFICATION_CHANNEL_ID = "replay_recorder_channel";
    private static final int NOTIFICATION_ID = 1;

    private static final String VIDEO_MIME = "video/avc";
    private static final int VIDEO_I_FRAME_INTERVAL = 2; // 2秒ごとにキーフレームを挿入

    // 音声設定(内部音声)
    private static final String AUDIO_MIME = "audio/mp4a-latm";
    private static final int AUDIO_SAMPLE_RATE = 44100;
    private static final int AUDIO_BITRATE = 128_000;
    private static final int AUDIO_CHANNEL_COUNT = 2;

    // リプレイバッファはメモリに保持する。Javaヒープの上限(端末ごとに決まっていて、
    // 512MBの端末が多い)に縛られないよう、ヒープの外(SharedMemory)に置く。
    // これはその保持上限(1GiB)。確保できない場合は、小さくして再試行する。
    // 確保できた実際の上限は、録画開始時のログ(`設定:` の行の bufferCap)で確認できる。
    // 実際に使う物理メモリ(RAM)は最大でこの値の分だけ増える点に注意。
    private static final long MAX_BUFFER_BYTES = 1024L * 1024 * 1024; // 1GiB

    // 映像のフレームレートは固定しない(可変フレームレート)。
    // 画面が更新されたときだけフレームが届き、そのタイムスタンプのまま保存する。
    // KEY_FRAME_RATE はエンコーダーのビットレート配分の目安として必須なので、
    // 画面のリフレッシュレートとして想定される上限値を渡しているだけで、出力を固定するものではない。
    private static final int VIDEO_FRAME_RATE_HINT = 60;

    /** 画質レベル(0=低 1=標準 2=高) -> (長辺の上限px, ビットレート) */
    private static Pair<Integer, Integer> qualityPreset(int level) {
        switch (level) {
            case 0:
                return new Pair<>(854, 4_000_000);
            case 2:
                return new Pair<>(1920, 16_000_000);
            default:
                return new Pair<>(1280, 8_000_000);
        }
    }

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;

    private MediaCodec videoEncoder;
    private MediaCodec audioEncoder;
    private AudioRecord audioRecord;

    private volatile MediaFormat videoFormat;
    private volatile MediaFormat audioFormat;
    private volatile boolean isRecording = false;

    // 映像と音声のエンコーダーのコールバックは、別々のスレッドで処理する。
    // 音声の読み出し(AudioRecord.read)はデータが溜まるまで待つ呼び出しなので、
    // 同じスレッドで映像の出力処理も行うと、その待ち時間のあいだ映像の処理が止まり、
    // エンコーダーの出力が詰まってフレームが間引かれる原因になる。
    private HandlerThread videoThread;
    private Handler videoHandler;
    private HandlerThread audioThread;
    private Handler audioHandler;

    // 映像の出力フレームレート等を診断ログに出す(映像スレッドからのみ使う)
    private VideoStats videoStats;

    private OffHeapRingBuffer ringBuffer;

    // 保存処理(ストレージ読み出し+mp4書き出し)は時間がかかるため、
    // エンコーダーのコールバックを止めないよう専用スレッドで実行する
    private final ExecutorService saveExecutor = Executors.newSingleThreadExecutor();

    // 録画設定(handleStart時にSharedPreferencesから読み込む)
    private int maxDimension = 1280;
    private int videoBitrate = 8_000_000;

    private int screenWidth;
    private int screenHeight;
    private int screenDensity;

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            AppLogger.i(TAG, "MediaProjection stopped by system");
            stopSelfCleanly();
        }
    };

    private void showToast(String message) {
        new Handler(Looper.getMainLooper()).post(
                () -> Toast.makeText(getApplicationContext(), message, Toast.LENGTH_LONG).show());
    }

    /** システムからメモリ解放を求められたことをログに残す(強制終了の原因調査用) */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        logMemoryState("onTrimMemory level=" + level);
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        logMemoryState("onLowMemory");
    }

    private void logMemoryState(String event) {
        Runtime rt = Runtime.getRuntime();
        long javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        long javaMaxMb = rt.maxMemory() / (1024 * 1024);
        long nativeMb = Debug.getNativeHeapAllocatedSize() / (1024 * 1024);
        long bufferMb = (ringBuffer != null) ? ringBuffer.totalBytes() / (1024 * 1024) : 0;
        AppLogger.w(TAG, event + " / javaHeap=" + javaUsedMb + "MB(上限" + javaMaxMb
                + "MB), nativeHeap=" + nativeMb + "MB, buffer=" + bufferMb
                + "MB, isRecording=" + isRecording);
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        AppLogger.init(getApplicationContext());
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_START:
                    handleStart(intent);
                    break;
                case ACTION_SAVE_REPLAY:
                    handleSaveReplay();
                    break;
                case ACTION_STOP:
                    stopSelfCleanly();
                    break;
                default:
                    break;
            }
        }
        return START_NOT_STICKY;
    }

    // ---------------------------------------------------------------------
    // 開始処理
    // ---------------------------------------------------------------------

    @SuppressWarnings("deprecation")
    private void handleStart(Intent intent) {
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
        Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        if (resultData == null || resultCode != Activity.RESULT_OK) {
            AppLogger.e(TAG, "MediaProjectionの許可データがありません");
            stopSelf();
            return;
        }

        // 録画中にもう一度「開始」されても何もしない。
        // 新しいMediaProjectionを作ると、OSが古い方を停止させ、その停止通知(onStop)で
        // 新しく始めた録画まで一緒に止まってしまうため、ここで先に弾く。
        if (isRecording) {
            AppLogger.w(TAG, "すでに録画中のため、開始要求を無視しました(設定を変えるには一度停止してください)");
            showToast("すでに録画中です。設定を変える場合は一度「停止」してから開始してください");
            return;
        }

        // startForegroundService で起動されているので、まずフォアグラウンド化する
        startForegroundCompat(buildNotification("リプレイバッファ録画中"));

        if (!loadSettings()) {
            showToast("録画バッファ用のメモリを確保できなかったため、録画を開始できません");
            stopSelfCleanly();
            return;
        }

        MediaProjectionManager projectionManager =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        mediaProjection = projectionManager.getMediaProjection(resultCode, resultData);
        mediaProjection.registerCallback(projectionCallback, null);

        readScreenMetrics();

        logDisplayInfo();

        videoThread = new HandlerThread("VideoEncoderThread",
                android.os.Process.THREAD_PRIORITY_VIDEO);
        videoThread.start();
        videoHandler = new Handler(videoThread.getLooper());

        audioThread = new HandlerThread("AudioEncoderThread",
                android.os.Process.THREAD_PRIORITY_AUDIO);
        audioThread.start();
        audioHandler = new Handler(audioThread.getLooper());

        videoStats = new VideoStats();

        isRecording = true;
        setupVideoEncoder();
        setupAudioEncoder();
        setupVirtualDisplayAndStart();
    }

    /** ユーザーが設定画面(スピナー)で選んだ、録画時間・画質を読み込む */
    private boolean loadSettings() {
        SharedPreferences prefs = getSharedPreferences(Prefs.NAME, MODE_PRIVATE);
        int bufferSeconds = prefs.getInt(Prefs.KEY_BUFFER_SECONDS, Prefs.DEFAULT_BUFFER_SECONDS);
        int qualityLevel = prefs.getInt(Prefs.KEY_QUALITY_LEVEL, Prefs.DEFAULT_QUALITY_LEVEL);

        Pair<Integer, Integer> preset = qualityPreset(qualityLevel);
        maxDimension = preset.first;
        videoBitrate = preset.second;

        try {
            ringBuffer = OffHeapRingBuffer.create(bufferSeconds * 1_000_000L, MAX_BUFFER_BYTES);
        } catch (IOException e) {
            AppLogger.e(TAG, "録画バッファを確保できませんでした", e);
            return false;
        }

        AppLogger.i(TAG, "設定: buffer=" + bufferSeconds + "s, fps=可変(画面更新のまま)"
                + ", maxDimension=" + maxDimension + ", bitrate=" + videoBitrate
                + ", bufferCap=" + (ringBuffer.capacityBytes() / (1024 * 1024))
                + "MiB(ヒープ外, 要求=" + (MAX_BUFFER_BYTES / (1024 * 1024)) + "MiB)");
        return true;
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void readScreenMetrics() {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        int rawWidth = metrics.widthPixels;
        int rawHeight = metrics.heightPixels;
        screenDensity = metrics.densityDpi;

        int longSide = Math.max(rawWidth, rawHeight);
        float scale = (longSide > maxDimension) ? (float) maxDimension / longSide : 1f;

        // エンコーダーは偶数解像度を要求するため2の倍数に丸める
        screenWidth = ((int) (rawWidth * scale) / 2) * 2;
        screenHeight = ((int) (rawHeight * scale) / 2) * 2;
    }

    // ---------------------------------------------------------------------
    // 映像エンコーダー
    // ---------------------------------------------------------------------

    private void setupVideoEncoder() {
        MediaFormat format = MediaFormat.createVideoFormat(VIDEO_MIME, screenWidth, screenHeight);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FRAME_RATE_HINT);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, VIDEO_I_FRAME_INTERVAL);

        try {
            videoEncoder = MediaCodec.createEncoderByType(VIDEO_MIME);
        } catch (IOException e) {
            AppLogger.e(TAG, "映像エンコーダーの作成に失敗しました", e);
            return;
        }

        videoEncoder.setCallback(new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec codec, int index) {
                // Surface入力のためここは使わない
            }

            @Override
            public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                try {
                    ByteBuffer buffer = codec.getOutputBuffer(index);
                    if (buffer != null && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        ringBuffer.add(TrackType.VIDEO, buffer, info.offset, info.size,
                                info.presentationTimeUs, info.flags);
                        VideoStats stats = videoStats;
                        if (stats != null) {
                            stats.onFrame(info.presentationTimeUs, info.size,
                                    (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
                        }
                    }
                    codec.releaseOutputBuffer(index, false);
                } catch (IllegalStateException e) {
                    // 停止処理中にエンコーダーが解放された場合など
                    if (isRecording) AppLogger.w(TAG, "映像の出力処理に失敗しました: " + e);
                }
            }

            @Override
            public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                AppLogger.e(TAG, "video encoder error", e);
            }

            @Override
            public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                videoFormat = format;
            }
        }, videoHandler);

        videoEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        logEncoderInfo();
    }

    /** 選ばれた映像エンコーダーの種類と性能をログに残す(フレームレート低下の原因調査用) */
    private void logEncoderInfo() {
        try {
            MediaCodecInfo info = videoEncoder.getCodecInfo();
            AppLogger.i(TAG, "映像エンコーダー: " + info.getName()
                    + " (ハードウェア=" + info.isHardwareAccelerated()
                    + ", ソフトウェアのみ=" + info.isSoftwareOnly() + ")");

            MediaCodecInfo.VideoCapabilities vc =
                    info.getCapabilitiesForType(VIDEO_MIME).getVideoCapabilities();
            if (vc == null) return;

            boolean sizeOk = vc.isSizeSupported(screenWidth, screenHeight);
            StringBuilder sb = new StringBuilder();
            sb.append("エンコーダー性能(").append(screenWidth).append("x").append(screenHeight)
                    .append("): サイズ対応=").append(sizeOk);
            if (sizeOk) {
                sb.append(", 対応fps=").append(vc.getSupportedFrameRatesFor(screenWidth, screenHeight));
                Range<Double> achievable = vc.getAchievableFrameRatesFor(screenWidth, screenHeight);
                sb.append(", 実現可能fps(目安)=").append(achievable != null ? achievable : "不明");
            }
            sb.append(", ビットレート範囲=").append(vc.getBitrateRange());
            AppLogger.i(TAG, sb.toString());
        } catch (Exception e) {
            AppLogger.w(TAG, "エンコーダー情報の取得に失敗しました: " + e);
        }
    }

    /** 画面のリフレッシュレートと対応モードをログに残す */
    private void logDisplayInfo() {
        try {
            DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null) return;

            Display.Mode mode = display.getMode();
            StringBuilder sb = new StringBuilder();
            sb.append("画面: 現在=").append(mode.getPhysicalWidth()).append("x")
                    .append(mode.getPhysicalHeight()).append("@")
                    .append(String.format(Locale.US, "%.1f", mode.getRefreshRate())).append("Hz")
                    .append(", 対応モード=");
            for (Display.Mode m : display.getSupportedModes()) {
                sb.append(m.getPhysicalWidth()).append("x").append(m.getPhysicalHeight())
                        .append("@").append(String.format(Locale.US, "%.0f", m.getRefreshRate()))
                        .append("Hz ");
            }
            sb.append("(リフレッシュレートは省電力機能などで動的に変わることがあります)");
            AppLogger.i(TAG, sb.toString());
        } catch (Exception e) {
            AppLogger.w(TAG, "画面情報の取得に失敗しました: " + e);
        }
    }

    // ---------------------------------------------------------------------
    // 音声エンコーダー + 内部音声キャプチャ
    // ---------------------------------------------------------------------

    private void setupAudioEncoder() {
        MediaFormat format = MediaFormat.createAudioFormat(AUDIO_MIME, AUDIO_SAMPLE_RATE, AUDIO_CHANNEL_COUNT);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE);

        try {
            audioEncoder = MediaCodec.createEncoderByType(AUDIO_MIME);
        } catch (IOException e) {
            AppLogger.e(TAG, "音声エンコーダーの作成に失敗しました", e);
            return;
        }

        audioEncoder.setCallback(new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec codec, int index) {
                AudioRecord record = audioRecord;
                if (!isRecording || record == null) return;
                try {
                    ByteBuffer inputBuffer = codec.getInputBuffer(index);
                    if (inputBuffer == null) return;

                    // データが溜まるまで待つ呼び出し。専用スレッドなので映像側には影響しない
                    int readBytes;
                    try {
                        readBytes = record.read(inputBuffer, inputBuffer.capacity());
                    } catch (Exception e) {
                        readBytes = -1;
                    }

                    long ptsUs = System.nanoTime() / 1000;
                    if (readBytes > 0) {
                        codec.queueInputBuffer(index, 0, readBytes, ptsUs, 0);
                    } else {
                        codec.queueInputBuffer(index, 0, 0, ptsUs, 0);
                    }
                } catch (IllegalStateException e) {
                    // 読み出しの待機中に停止処理が走り、エンコーダーが解放された場合など
                    if (isRecording) AppLogger.w(TAG, "音声の入力処理に失敗しました: " + e);
                }
            }

            @Override
            public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                try {
                    ByteBuffer buffer = codec.getOutputBuffer(index);
                    if (buffer != null && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        ringBuffer.add(TrackType.AUDIO, buffer, info.offset, info.size,
                                info.presentationTimeUs, info.flags);
                    }
                    codec.releaseOutputBuffer(index, false);
                } catch (IllegalStateException e) {
                    if (isRecording) AppLogger.w(TAG, "音声の出力処理に失敗しました: " + e);
                }
            }

            @Override
            public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                AppLogger.e(TAG, "audio encoder error", e);
            }

            @Override
            public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                audioFormat = format;
            }
        }, audioHandler);

        audioEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    }

    private void setupAudioCapture(MediaProjection projection) {
        AudioPlaybackCaptureConfiguration playbackConfig =
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();

        AudioFormat audioFormatSpec = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AUDIO_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();

        int minBufferSize = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);

        audioRecord = new AudioRecord.Builder()
                .setAudioFormat(audioFormatSpec)
                .setBufferSizeInBytes(minBufferSize * 2)
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .build();

        audioRecord.startRecording();
    }

    // ---------------------------------------------------------------------
    // VirtualDisplay(画面キャプチャ本体)
    // ---------------------------------------------------------------------

    private void setupVirtualDisplayAndStart() {
        if (mediaProjection == null || videoEncoder == null) return;

        // createInputSurface() は configure() の後、start() の前に呼ぶ必要がある
        Surface inputSurface = videoEncoder.createInputSurface();
        videoEncoder.start();

        setupAudioCapture(mediaProjection);
        if (audioEncoder != null) {
            audioEncoder.start();
        }

        virtualDisplay = mediaProjection.createVirtualDisplay(
                "ReplayRecorderDisplay",
                screenWidth, screenHeight, screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface, null, videoHandler);
    }

    // ---------------------------------------------------------------------
    // 保存処理(リプレイバッファ -> mp4)
    // ---------------------------------------------------------------------

    private void handleSaveReplay() {
        if (ringBuffer == null || !isRecording) {
            AppLogger.w(TAG, "録画が開始されていません");
            showToast("録画が開始されていないため保存できません");
            stopSelf(); // 録画していないのにサービスだけ残らないようにする
            return;
        }
        saveExecutor.execute(() -> {
            try {
                writeReplayToFile();
            } catch (Exception e) {
                AppLogger.e(TAG, "リプレイの保存に失敗しました", e);
            }
        });
    }

    private void writeReplayToFile() throws IOException {
        MediaFormat vFormat = videoFormat;
        if (vFormat == null) {
            AppLogger.w(TAG, "映像フォーマットが未確定のため保存できません(数秒待ってから再試行してください)");
            return;
        }

        // 保存中にバッファが更新されても影響を受けないよう、ある時点の内容を固定して読み出す
        try (OffHeapRingBuffer.Snapshot snapshot = ringBuffer.snapshot()) {
            writeSnapshotToFile(snapshot, vFormat);
        }
    }

    private void writeSnapshotToFile(OffHeapRingBuffer.Snapshot snapshot, MediaFormat vFormat)
            throws IOException {
        if (snapshot.frames.isEmpty()) {
            AppLogger.w(TAG, "バッファが空です");
            return;
        }

        // 直近の映像キーフレームを探し、それより前は捨てる
        // (H.264はキーフレームからしかデコードを開始できないため)
        int firstKeyFrameIndex = -1;
        for (int i = 0; i < snapshot.frames.size(); i++) {
            OffHeapRingBuffer.FrameRef f = snapshot.frames.get(i);
            if (f.trackType == TrackType.VIDEO && f.isKeyFrame()) {
                firstKeyFrameIndex = i;
                break;
            }
        }
        if (firstKeyFrameIndex == -1) {
            AppLogger.w(TAG, "キーフレームが見つかりません");
            return;
        }

        long startTimeUs = snapshot.frames.get(firstKeyFrameIndex).presentationTimeUs;
        String fileName = generateFileName();

        // ユーザーが保存先フォルダを選択済みなら、そこ(SAF)に書き込む。
        // 未選択、または書き込み失敗時はアプリ専用フォルダにフォールバックする。
        ParcelFileDescriptor pfd = null;
        MediaMuxer muxer;
        String savedLocationDescription;

        String treeUriString = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                .getString(Prefs.KEY_SAVE_TREE_URI, null);

        if (treeUriString != null) {
            try {
                Uri treeUri = Uri.parse(treeUriString);
                String docId = DocumentsContract.getTreeDocumentId(treeUri);
                Uri dirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                Uri newFileUri = DocumentsContract.createDocument(
                        getContentResolver(), dirUri, "video/mp4", fileName);
                if (newFileUri == null) {
                    throw new IOException("ファイルの作成に失敗しました");
                }

                pfd = getContentResolver().openFileDescriptor(newFileUri, "rw");
                if (pfd == null) {
                    throw new IOException("ファイルディスクリプタの取得に失敗しました");
                }

                muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                savedLocationDescription = fileName;
            } catch (Exception e) {
                AppLogger.e(TAG, "指定フォルダへの保存に失敗したため、アプリ専用フォルダに保存します", e);
                if (pfd != null) {
                    pfd.close();
                    pfd = null;
                }
                File fallbackFile = createOutputFile(fileName);
                muxer = new MediaMuxer(fallbackFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                savedLocationDescription = fallbackFile.getAbsolutePath();
            }
        } else {
            File file = createOutputFile(fileName);
            muxer = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            savedLocationDescription = file.getAbsolutePath();
        }

        int videoTrackIndex = muxer.addTrack(vFormat);
        MediaFormat aFormat = audioFormat;
        int audioTrackIndex = (aFormat != null) ? muxer.addTrack(aFormat) : -1;

        muxer.start();

        boolean completed = false;
        try {
            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            for (OffHeapRingBuffer.FrameRef frame : snapshot.frames) {
                if (frame.presentationTimeUs < startTimeUs) continue;

                int trackIndex;
                if (frame.trackType == TrackType.VIDEO) {
                    trackIndex = videoTrackIndex;
                } else {
                    if (audioTrackIndex < 0) continue;
                    trackIndex = audioTrackIndex;
                }

                // バッファが上書き/解放されていた場合は、ここで IOException になる
                ByteBuffer byteBuffer = ByteBuffer.wrap(snapshot.read(frame));
                bufferInfo.set(0, frame.size, frame.presentationTimeUs - startTimeUs, frame.flags);
                muxer.writeSampleData(trackIndex, byteBuffer, bufferInfo);
            }
            muxer.stop();
            completed = true;
        } finally {
            // 途中で失敗しても、muxerとファイルを必ず閉じる
            try {
                muxer.release();
            } catch (RuntimeException e) {
                AppLogger.w(TAG, "muxerの解放に失敗しました: " + e);
            }
            if (pfd != null) {
                pfd.close();
            }
            if (!completed) {
                AppLogger.w(TAG, "保存に失敗したため、途中までのファイルが残っている可能性があります: "
                        + savedLocationDescription);
            }
        }

        AppLogger.i(TAG, "リプレイを保存しました: " + savedLocationDescription);
        notifySaved(savedLocationDescription);
    }

    private String generateFileName() {
        return "replay_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.JAPAN).format(new Date()) + ".mp4";
    }

    private File createOutputFile(String fileName) {
        File dir = new File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "ReplayRecorder");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, fileName);
    }

    private void notifySaved(String location) {
        Notification notification = buildNotification("保存しました: " + location);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(NOTIFICATION_ID, notification);
    }

    // ---------------------------------------------------------------------
    // 停止処理
    // ---------------------------------------------------------------------

    private void stopSelfCleanly() {
        isRecording = false;
        try {
            if (virtualDisplay != null) virtualDisplay.release();
            // 音声スレッドが AudioRecord.read で待っていると、エンコーダーの停止後に
            // 入力処理へ進んで例外になるため、先に読み出しを止める
            if (audioRecord != null) {
                audioRecord.stop();
                audioRecord.release();
            }
            if (videoEncoder != null) {
                videoEncoder.stop();
                videoEncoder.release();
            }
            if (audioEncoder != null) {
                audioEncoder.stop();
                audioEncoder.release();
            }
            if (mediaProjection != null) {
                mediaProjection.unregisterCallback(projectionCallback);
                mediaProjection.stop();
            }
            if (videoThread != null) {
                videoThread.quitSafely();
            }
            if (audioThread != null) {
                audioThread.quitSafely();
            }
        } catch (Exception e) {
            AppLogger.e(TAG, "停止処理でエラー", e);
        } finally {
            virtualDisplay = null;
            videoEncoder = null;
            audioEncoder = null;
            audioRecord = null;
            mediaProjection = null;
            videoFormat = null;
            audioFormat = null;
            videoStats = null;
            if (ringBuffer != null) {
                ringBuffer.release(); // ヒープ外の領域を解放する
                ringBuffer = null;
            }
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (isRecording) {
            stopSelfCleanly();
        }
        // 実行中の保存処理は最後まで続け、新しい処理は受け付けない
        saveExecutor.shutdown();
    }

    // ---------------------------------------------------------------------
    // 通知
    // ---------------------------------------------------------------------

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    NOTIFICATION_CHANNEL_ID, "画面収録", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(channel);
        }
    }

    /** 通知のボタンから、このサービスに保存/停止の指示を送るためのPendingIntent */
    private PendingIntent buildServiceActionIntent(String action, int requestCode) {
        Intent intent = new Intent(this, ScreenRecordService.class);
        intent.setAction(action);
        // サービスは既にフォアグラウンドで動作中なので getService で十分
        return PendingIntent.getService(
                this, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification(String text) {
        // 通知本体をタップしたらアプリ画面を開く
        Intent openAppIntent = new Intent(this, MainActivity.class);
        openAppIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openAppPendingIntent = PendingIntent.getActivity(
                this, 0, openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
                .setContentTitle("ReplayRecorder")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentIntent(openAppPendingIntent)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_save, "保存",
                        buildServiceActionIntent(ACTION_SAVE_REPLAY, 1))
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止",
                        buildServiceActionIntent(ACTION_STOP, 2))
                .build();
    }
}
