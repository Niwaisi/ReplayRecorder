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

    // リプレイバッファはメモリ(Javaヒープ)に保持する。
    // これはその合計サイズの上限。実際には、アプリが使えるヒープ上限の約6割も上限になる
    // (ヒープを使い切ってOutOfMemoryや強制終了になるのを防ぐため)。
    private static final long MAX_BUFFER_BYTES = 1024L * 1024 * 1024; // 1GiB ≒ 1.074GB
    private static final double MAX_HEAP_RATIO = 0.8; // ヒープ上限の80%までしか使わない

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

    private HandlerThread encoderThread;
    private Handler encoderHandler;

    private MemoryRingBuffer ringBuffer;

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

        loadSettings();

        startForegroundCompat(buildNotification("リプレイバッファ録画中"));

        MediaProjectionManager projectionManager =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        mediaProjection = projectionManager.getMediaProjection(resultCode, resultData);
        mediaProjection.registerCallback(projectionCallback, null);

        readScreenMetrics();

        encoderThread = new HandlerThread("EncoderThread");
        encoderThread.start();
        encoderHandler = new Handler(encoderThread.getLooper());

        isRecording = true;
        setupVideoEncoder();
        setupAudioEncoder();
        setupVirtualDisplayAndStart();
    }

    /** ユーザーが設定画面(スピナー)で選んだ、録画時間・画質を読み込む */
    private void loadSettings() {
        SharedPreferences prefs = getSharedPreferences(Prefs.NAME, MODE_PRIVATE);
        int bufferSeconds = prefs.getInt(Prefs.KEY_BUFFER_SECONDS, Prefs.DEFAULT_BUFFER_SECONDS);
        int qualityLevel = prefs.getInt(Prefs.KEY_QUALITY_LEVEL, Prefs.DEFAULT_QUALITY_LEVEL);

        Pair<Integer, Integer> preset = qualityPreset(qualityLevel);
        maxDimension = preset.first;
        videoBitrate = preset.second;

        // Javaヒープの上限に対する割合でも制限する(OutOfMemory対策)
        long heapLimit = (long) (Runtime.getRuntime().maxMemory() * MAX_HEAP_RATIO);
        long cap = Math.min(MAX_BUFFER_BYTES, heapLimit);
        ringBuffer = new MemoryRingBuffer(bufferSeconds * 1_000_000L, cap);

        AppLogger.i(TAG, "設定: buffer=" + bufferSeconds + "s, fps=可変(画面更新のまま)"
                + ", maxDimension=" + maxDimension + ", bitrate=" + videoBitrate
                + ", bufferCap=" + (cap / (1024 * 1024)) + "MB(heap上限="
                + (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + "MB)");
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
                ByteBuffer buffer = codec.getOutputBuffer(index);
                if (buffer != null && info.size > 0
                        && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ringBuffer.add(TrackType.VIDEO, buffer, info.offset, info.size,
                            info.presentationTimeUs, info.flags);
                }
                codec.releaseOutputBuffer(index, false);
            }

            @Override
            public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                AppLogger.e(TAG, "video encoder error", e);
            }

            @Override
            public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                videoFormat = format;
            }
        }, encoderHandler);

        videoEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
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
                if (!isRecording || audioRecord == null) return;
                ByteBuffer inputBuffer = codec.getInputBuffer(index);
                if (inputBuffer == null) return;

                int readBytes;
                try {
                    readBytes = audioRecord.read(inputBuffer, inputBuffer.capacity());
                } catch (Exception e) {
                    readBytes = -1;
                }

                if (readBytes > 0) {
                    codec.queueInputBuffer(index, 0, readBytes, System.nanoTime() / 1000, 0);
                } else {
                    codec.queueInputBuffer(index, 0, 0, System.nanoTime() / 1000, 0);
                }
            }

            @Override
            public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                ByteBuffer buffer = codec.getOutputBuffer(index);
                if (buffer != null && info.size > 0
                        && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ringBuffer.add(TrackType.AUDIO, buffer, info.offset, info.size,
                            info.presentationTimeUs, info.flags);
                }
                codec.releaseOutputBuffer(index, false);
            }

            @Override
            public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                AppLogger.e(TAG, "audio encoder error", e);
            }

            @Override
            public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                audioFormat = format;
            }
        }, encoderHandler);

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
                inputSurface, null, encoderHandler);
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
        try (MemoryRingBuffer.Snapshot snapshot = ringBuffer.snapshot()) {
            writeSnapshotToFile(snapshot, vFormat);
        }
    }

    private void writeSnapshotToFile(MemoryRingBuffer.Snapshot snapshot, MediaFormat vFormat)
            throws IOException {
        if (snapshot.frames.isEmpty()) {
            AppLogger.w(TAG, "バッファが空です");
            return;
        }

        // 直近の映像キーフレームを探し、それより前は捨てる
        // (H.264はキーフレームからしかデコードを開始できないため)
        int firstKeyFrameIndex = -1;
        for (int i = 0; i < snapshot.frames.size(); i++) {
            MemoryRingBuffer.FrameRef f = snapshot.frames.get(i);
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

        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        for (MemoryRingBuffer.FrameRef frame : snapshot.frames) {
            if (frame.presentationTimeUs < startTimeUs) continue;

            int trackIndex;
            if (frame.trackType == TrackType.VIDEO) {
                trackIndex = videoTrackIndex;
            } else {
                if (audioTrackIndex < 0) continue;
                trackIndex = audioTrackIndex;
            }

            ByteBuffer byteBuffer = ByteBuffer.wrap(snapshot.read(frame));
            bufferInfo.set(0, frame.size, frame.presentationTimeUs - startTimeUs, frame.flags);
            muxer.writeSampleData(trackIndex, byteBuffer, bufferInfo);
        }

        muxer.stop();
        muxer.release();
        if (pfd != null) {
            pfd.close();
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
            if (videoEncoder != null) {
                videoEncoder.stop();
                videoEncoder.release();
            }
            if (audioEncoder != null) {
                audioEncoder.stop();
                audioEncoder.release();
            }
            if (audioRecord != null) {
                audioRecord.stop();
                audioRecord.release();
            }
            if (mediaProjection != null) {
                mediaProjection.unregisterCallback(projectionCallback);
                mediaProjection.stop();
            }
            if (encoderThread != null) {
                encoderThread.quitSafely();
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
            if (ringBuffer != null) {
                ringBuffer.clear();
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
