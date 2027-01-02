package com.example.replayrecorder;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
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
import android.media.MediaRecorder;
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
import java.nio.ByteOrder;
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
    public static final String ACTION_SET_MIC = "com.example.replayrecorder.SET_MIC";
    public static final String EXTRA_MIC_ENABLED = "extra_mic_enabled";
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

    // マイク音声を混ぜるとき、一度に読み出す内部音声の最大バイト数(ステレオ16bit)。
    // 内部音声とマイクを同じ長さずつ読むので、長すぎると待ち時間が増える。
    private static final int AUDIO_MIX_CHUNK_BYTES = 4096;

    // 保存に失敗した場合(一部しか書けなかった場合を含む)の再試行。
    // 最初の1回を含めて、最大 MAX_SAVE_ATTEMPTS 回まで試す。
    private static final int MAX_SAVE_ATTEMPTS = 5;
    private static final long SAVE_RETRY_DELAY_MS = 1000;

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

    // マイク音声(外部マイクを含む端末の標準の入力)。ON/OFFは録画中でも切り替えられる。
    // micRecord の作成・解放・読み出しは、必ず音声スレッドで行う(スレッド間の競合を避けるため)。
    private volatile boolean micEnabled = false;
    private AudioRecord micRecord;
    private short[] playbackShorts; // 音声スレッド専用の作業用配列
    private short[] micShorts;

    private int activeBufferSeconds = 0;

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
                case ACTION_SET_MIC:
                    handleSetMic(intent.getBooleanExtra(EXTRA_MIC_ENABLED, false));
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
        RecordingState.setRecording(true, activeBufferSeconds);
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
        activeBufferSeconds = bufferSeconds;
        micEnabled = prefs.getBoolean(Prefs.KEY_MIC_ENABLED, false);

        try {
            ringBuffer = OffHeapRingBuffer.create(bufferSeconds * 1_000_000L, MAX_BUFFER_BYTES);
        } catch (IOException e) {
            AppLogger.e(TAG, "録画バッファを確保できませんでした", e);
            return false;
        }

        AppLogger.i(TAG, "設定: buffer=" + bufferSeconds + "s, fps=可変(画面更新のまま)"
                + ", maxDimension=" + maxDimension + ", bitrate=" + videoBitrate
                + ", bufferCap=" + (ringBuffer.capacityBytes() / (1024 * 1024))
                + "MiB(ヒープ外, 要求=" + (MAX_BUFFER_BYTES / (1024 * 1024)) + "MiB)"
                + ", マイク=" + (micEnabled ? "ON" : "OFF"));
        return true;
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification);
            return;
        }

        final int projectionType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        int type = projectionType;
        if (canUseMicrophoneForegroundType()) {
            type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }

        try {
            startForeground(NOTIFICATION_ID, notification, type);
        } catch (RuntimeException e) {
            if (type == projectionType) throw e;
            // マイク種別を付けたことが原因で失敗した場合は、画面収録だけで開始する
            AppLogger.e(TAG, "マイク種別を付けたフォアグラウンド化に失敗したため、画面収録のみで開始します", e);
            startForeground(NOTIFICATION_ID, notification, projectionType);
        }
    }

    /**
     * 「マイク」種別をフォアグラウンドサービスに付けてよいかを確認する。
     * 条件を満たさないまま指定すると、startForeground が例外を投げてアプリがクラッシュするため。
     * 付けられない場合でも、マイクは画面が表示されている間なら使える
     * (ゲーム中などバックグラウンドでは、この種別がないとマイクの音が入らない)。
     */
    private boolean canUseMicrophoneForegroundType() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false;

        // 1. マニフェストに宣言されているか(宣言のない種別を指定すると IllegalArgumentException になる)
        try {
            ServiceInfo info = getPackageManager().getServiceInfo(
                    new ComponentName(this, ScreenRecordService.class), 0);
            if ((info.getForegroundServiceType() & ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) == 0) {
                AppLogger.w(TAG, "マニフェストの foregroundServiceType に microphone が宣言されていないため、"
                        + "マイク種別なしで開始します(AndroidManifest.xmlを更新してください)");
                return false;
            }
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }

        // 2. マイクの権限
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            AppLogger.w(TAG, "マイクの権限がないため、マイク種別なしで開始します");
            return false;
        }

        // 3. Android 14以降は、専用の権限も必要
        if (Build.VERSION.SDK_INT >= 34 && checkSelfPermission(
                "android.permission.FOREGROUND_SERVICE_MICROPHONE") != PackageManager.PERMISSION_GRANTED) {
            AppLogger.w(TAG, "マニフェストに FOREGROUND_SERVICE_MICROPHONE 権限がないため、"
                    + "マイク種別なしで開始します(AndroidManifest.xmlを更新してください)");
            return false;
        }
        return true;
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

                    // マイクのON/OFFを反映する(AudioRecordの作成・解放は音声スレッドでだけ行う)
                    updateMicRecorder();

                    // データが溜まるまで待つ呼び出し。専用スレッドなので映像側には影響しない
                    int readBytes;
                    try {
                        if (micRecord != null) {
                            readBytes = readMixedAudio(record, inputBuffer); // 内部音声 + マイク
                        } else {
                            readBytes = record.read(inputBuffer, inputBuffer.capacity()); // 内部音声のみ
                        }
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

    // ---------------------------------------------------------------------
    // マイク音声(ON/OFFの切り替えと、内部音声への合成)
    // ---------------------------------------------------------------------

    /** 画面からの「マイクON/OFF」の指示。実際のAudioRecordの操作は、次の音声処理で音声スレッドが行う */
    private void handleSetMic(boolean enabled) {
        if (!isRecording) {
            stopSelf(); // 録画していないのにサービスだけ残らないようにする
            return;
        }
        micEnabled = enabled;
        RecordingState.setMicEnabled(enabled);
        AppLogger.i(TAG, "マイク音声を" + (enabled ? "ON" : "OFF") + "に切り替えます");
    }

    /** 音声スレッドから呼ぶ。micEnabled に合わせて、マイクのAudioRecordを作成・解放する */
    private void updateMicRecorder() {
        boolean want = micEnabled;
        if (want && micRecord == null) {
            micRecord = createMicRecord();
            if (micRecord == null) {
                forceMicOff("マイクを開始できなかったため、マイクはOFFのままです");
            } else {
                AppLogger.i(TAG, "マイク音声を開始しました");
            }
        } else if (!want && micRecord != null) {
            releaseMicRecord();
            AppLogger.i(TAG, "マイク音声を停止しました");
        }
    }

    /** マイク(モノラル)の AudioRecord を作って録音を始める。失敗したら null */
    private AudioRecord createMicRecord() {
        AudioRecord record = null;
        try {
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AUDIO_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();
            int minBufferSize = AudioRecord.getMinBufferSize(
                    AUDIO_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);

            // MIC: 端末の標準のマイク入力。有線やUSBのマイクが接続されていれば、OSの標準の経路でそちらが使われる
            record = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(minBufferSize * 4)
                    .build();
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                record.release();
                return null;
            }
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                record.release();
                return null;
            }
            return record;
        } catch (Exception e) {
            AppLogger.e(TAG, "マイクの開始に失敗しました", e);
            if (record != null) {
                try {
                    record.release();
                } catch (Exception ignored) {
                }
            }
            return null;
        }
    }

    /** 音声スレッドから呼ぶ(停止時は音声スレッドに依頼して呼ぶ) */
    private void releaseMicRecord() {
        AudioRecord record = micRecord;
        micRecord = null;
        if (record == null) return;
        try {
            record.stop();
        } catch (Exception ignored) {
        }
        try {
            record.release();
        } catch (Exception ignored) {
        }
    }

    /** マイクだけをOFFに戻し、画面のスイッチと保存済みの設定にも反映する(録画は続ける) */
    private void forceMicOff(String message) {
        releaseMicRecord();
        micEnabled = false;
        getSharedPreferences(Prefs.NAME, MODE_PRIVATE).edit()
                .putBoolean(Prefs.KEY_MIC_ENABLED, false).apply();
        RecordingState.setMicEnabled(false);
        AppLogger.w(TAG, message);
        showToast(message);
    }

    /**
     * 内部音声とマイク音声を同じ長さだけ読み出し、足し合わせてエンコーダーの入力バッファに入れる。
     *
     * @return 入力バッファに入れたバイト数。失敗した場合は負の値
     */
    private int readMixedAudio(AudioRecord playback, ByteBuffer inputBuffer) {
        int chunkBytes = Math.min(inputBuffer.capacity(), AUDIO_MIX_CHUNK_BYTES);
        int frames = chunkBytes / 4; // ステレオ16bit: 1フレーム=4バイト
        if (frames <= 0) return -1;
        if (playbackShorts == null || playbackShorts.length < frames * 2) {
            playbackShorts = new short[frames * 2];
        }
        if (micShorts == null || micShorts.length < frames) {
            micShorts = new short[frames];
        }

        // 内部音声(データが溜まるまで待つ)
        int readShorts = playback.read(playbackShorts, 0, frames * 2);
        if (readShorts <= 0) return readShorts;
        int readFrames = readShorts / 2;

        // マイク(モノラル)。同じフレーム数だけ読む
        int micFrames = micRecord.read(micShorts, 0, readFrames);
        if (micFrames < 0) {
            // マイクだけが失敗した場合は、マイクをOFFにして録画は続ける
            forceMicOff("マイクの読み出しでエラーが発生したため、マイクをOFFにしました");
            micFrames = 0;
        }
        AudioMixer.mixMonoIntoStereo(playbackShorts, readFrames, micShorts, micFrames);

        inputBuffer.clear();
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN);
        inputBuffer.asShortBuffer().put(playbackShorts, 0, readFrames * 2);
        return readFrames * 4;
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
        saveExecutor.execute(this::saveWithRetry);
    }

    /**
     * 保存を、最大 MAX_SAVE_ATTEMPTS 回まで試す。
     * 失敗した回は、途中まで書いたファイルを消してから、少し待ってやり直す。
     * 全て失敗した場合は、画面に「保存できませんでした」を表示する。
     */
    private void saveWithRetry() {
        String location = Retry.run(
                MAX_SAVE_ATTEMPTS,
                SAVE_RETRY_DELAY_MS,
                // 録画が止まった(バッファが解放された)ら、残りの試行はしない
                () -> isRecording && ringBuffer != null,
                this::saveOnce,
                (attempt, max, e) -> AppLogger.e(TAG,
                        "保存に失敗しました(" + attempt + "/" + max + "回目)", e));

        if (location != null) {
            AppLogger.i(TAG, "リプレイを保存しました: " + location);
            notifySaved(location);
            return;
        }

        AppLogger.e(TAG, "保存できませんでした(最大" + MAX_SAVE_ATTEMPTS + "回まで試しましたが、保存を完了できませんでした)");
        showToast("保存できませんでした");
        notifySaveFailed();
    }

    /**
     * 1回分の保存。成功したら保存先の説明を返す。
     * 失敗した場合は例外を投げる(その場合、途中まで書いたファイルは削除済み)。
     */
    private String saveOnce() throws IOException {
        MediaFormat vFormat = videoFormat;
        if (vFormat == null) {
            throw new IOException("映像フォーマットが未確定です(録画を始めた直後です)");
        }
        OffHeapRingBuffer buffer = ringBuffer;
        if (buffer == null) {
            throw new IOException("録画バッファがありません");
        }
        // 毎回新しいスナップショットを取る(前回の失敗がバッファの上書きだった場合にも対応できる)
        try (OffHeapRingBuffer.Snapshot snapshot = buffer.snapshot()) {
            return writeSnapshotToFile(snapshot, vFormat);
        }
    }

    /** スナップショットの内容を1本のmp4に書き出し、保存先の説明を返す。失敗時は例外(途中のファイルは削除) */
    private String writeSnapshotToFile(OffHeapRingBuffer.Snapshot snapshot, MediaFormat vFormat)
            throws IOException {
        if (snapshot.frames.isEmpty()) {
            throw new IOException("バッファが空です");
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
            throw new IOException("キーフレームが見つかりません");
        }

        long startTimeUs = snapshot.frames.get(firstKeyFrameIndex).presentationTimeUs;
        String fileName = generateFileName();

        ParcelFileDescriptor pfd = null;
        MediaMuxer muxer = null;
        Uri createdDocUri = null;  // 保存先フォルダ(SAF)に作ったファイル(失敗時の削除用)
        File createdFile = null;   // アプリ専用フォルダに作ったファイル(失敗時の削除用)
        String savedLocationDescription = null;
        boolean completed = false;

        try {
            // ユーザーが保存先フォルダを選択済みなら、そこ(SAF)に書き込む。
            // 未選択、または開けなかった場合はアプリ専用フォルダにフォールバックする。
            String treeUriString = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                    .getString(Prefs.KEY_SAVE_TREE_URI, null);

            if (treeUriString != null) {
                try {
                    Uri treeUri = Uri.parse(treeUriString);
                    String docId = DocumentsContract.getTreeDocumentId(treeUri);
                    Uri dirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                    createdDocUri = DocumentsContract.createDocument(
                            getContentResolver(), dirUri, "video/mp4", fileName);
                    if (createdDocUri == null) {
                        throw new IOException("ファイルの作成に失敗しました");
                    }

                    pfd = getContentResolver().openFileDescriptor(createdDocUri, "rw");
                    if (pfd == null) {
                        throw new IOException("ファイルディスクリプタの取得に失敗しました");
                    }

                    muxer = new MediaMuxer(pfd.getFileDescriptor(),
                            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                    savedLocationDescription = fileName;
                } catch (Exception e) {
                    AppLogger.e(TAG, "指定フォルダへの保存に失敗したため、アプリ専用フォルダに保存します", e);
                    closeQuietly(pfd);
                    pfd = null;
                    deleteDocumentQuietly(createdDocUri);
                    createdDocUri = null;
                    muxer = null;
                }
            }

            if (muxer == null) {
                createdFile = createOutputFile(fileName);
                muxer = new MediaMuxer(createdFile.getAbsolutePath(),
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                savedLocationDescription = createdFile.getAbsolutePath();
            }

            int videoTrackIndex = muxer.addTrack(vFormat);
            MediaFormat aFormat = audioFormat;
            int audioTrackIndex = (aFormat != null) ? muxer.addTrack(aFormat) : -1;

            muxer.start();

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
            return savedLocationDescription;
        } finally {
            // 成功・失敗にかかわらず、muxerとファイルを必ず閉じる
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (RuntimeException e) {
                    AppLogger.w(TAG, "muxerの解放に失敗しました: " + e);
                }
            }
            closeQuietly(pfd);

            // 途中までしか書けていない動画は再生できないので、消してから再試行する
            if (!completed) {
                AppLogger.w(TAG, "途中までのファイルを削除します");
                deleteDocumentQuietly(createdDocUri);
                if (createdFile != null && createdFile.exists() && !createdFile.delete()) {
                    AppLogger.w(TAG, "途中のファイルを削除できませんでした: " + createdFile);
                }
            }
        }
    }

    private void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try {
            pfd.close();
        } catch (IOException e) {
            AppLogger.w(TAG, "ファイルを閉じる際にエラーが発生しました: " + e);
        }
    }

    private void deleteDocumentQuietly(Uri documentUri) {
        if (documentUri == null) return;
        try {
            DocumentsContract.deleteDocument(getContentResolver(), documentUri);
        } catch (Exception e) {
            AppLogger.w(TAG, "途中のファイルを削除できませんでした: " + e);
        }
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
        updateNotification("保存しました: " + location);
    }

    private void notifySaveFailed() {
        updateNotification("保存できませんでした");
    }

    /** 録画中の通知の文面を更新する(録画が止まった後に通知だけ残らないよう、録画中のみ) */
    private void updateNotification(String text) {
        if (!isRecording) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    // ---------------------------------------------------------------------
    // 停止処理
    // ---------------------------------------------------------------------

    private void stopSelfCleanly() {
        isRecording = false;
        RecordingState.setRecording(false, 0);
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
            if (audioHandler != null) {
                // マイクのAudioRecordは音声スレッドが持っているので、そのスレッドに解放を依頼する
                // (quitSafely は、すでに積まれた処理を実行してから終了する)
                audioHandler.post(this::releaseMicRecord);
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
