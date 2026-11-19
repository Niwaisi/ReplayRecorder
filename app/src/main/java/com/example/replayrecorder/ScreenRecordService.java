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
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.util.DisplayMetrics;
import android.util.Pair;
import android.view.Surface;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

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

    // リングバッファが実際に使うメモリの安全上限。
    // 端末のヒープ上限を超えてOutOfMemoryになるのを防ぐため、
    // 「録画時間×ビットレート」がどんなに大きい設定でもこれ以上は保持しない。
    private static final long MAX_BUFFER_BYTES = 1024L * 1024 * 1024; // 1GiB ≒ 1.074GB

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

    private FrameRingBuffer ringBuffer;

    // 録画設定(handleStart時にSharedPreferencesから読み込む)
    private int maxDimension = 1280;
    private int videoBitrate = 8_000_000;
    private int videoFrameRate = 30;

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
        return START_STICKY;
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

    /** ユーザーが設定画面(スピナー)で選んだ、録画時間・フレームレート・画質を読み込む */
    private void loadSettings() {
        SharedPreferences prefs = getSharedPreferences(Prefs.NAME, MODE_PRIVATE);
        int bufferSeconds = prefs.getInt(Prefs.KEY_BUFFER_SECONDS, Prefs.DEFAULT_BUFFER_SECONDS);
        videoFrameRate = prefs.getInt(Prefs.KEY_FRAME_RATE, Prefs.DEFAULT_FRAME_RATE);
        int qualityLevel = prefs.getInt(Prefs.KEY_QUALITY_LEVEL, Prefs.DEFAULT_QUALITY_LEVEL);

        Pair<Integer, Integer> preset = qualityPreset(qualityLevel);
        maxDimension = preset.first;
        videoBitrate = preset.second;

        ringBuffer = new FrameRingBuffer(bufferSeconds * 1_000_000L, MAX_BUFFER_BYTES);

        AppLogger.i(TAG, "設定: buffer=" + bufferSeconds + "s, fps=" + videoFrameRate
                + ", maxDimension=" + maxDimension + ", bitrate=" + videoBitrate);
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
        format.setInteger(MediaFormat.KEY_FRAME_RATE, videoFrameRate);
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
                    ringBuffer.add(new EncodedFrame(
                            TrackType.VIDEO, buffer, info.size, info.presentationTimeUs, info.flags));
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
                    ringBuffer.add(new EncodedFrame(
                            TrackType.AUDIO, buffer, info.size, info.presentationTimeUs, info.flags));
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
        if (encoderHandler == null) {
            AppLogger.w(TAG, "録画が開始されていません");
            return;
        }
        encoderHandler.post(() -> {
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

        List<EncodedFrame> snapshot = ringBuffer.snapshot();
        if (snapshot.isEmpty()) {
            AppLogger.w(TAG, "バッファが空です");
            return;
        }

        // 直近の映像キーフレームを探し、それより前は捨てる
        // (H.264はキーフレームからしかデコードを開始できないため)
        int firstKeyFrameIndex = -1;
        for (int i = 0; i < snapshot.size(); i++) {
            EncodedFrame f = snapshot.get(i);
            if (f.trackType == TrackType.VIDEO && f.isKeyFrame()) {
                firstKeyFrameIndex = i;
                break;
            }
        }
        if (firstKeyFrameIndex == -1) {
            AppLogger.w(TAG, "キーフレームが見つかりません");
            return;
        }

        long startTimeUs = snapshot.get(firstKeyFrameIndex).presentationTimeUs;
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
        for (EncodedFrame frame : snapshot) {
            if (frame.presentationTimeUs < startTimeUs) continue;

            int trackIndex;
            if (frame.trackType == TrackType.VIDEO) {
                trackIndex = videoTrackIndex;
            } else {
                if (audioTrackIndex < 0) continue;
                trackIndex = audioTrackIndex;
            }

            ByteBuffer byteBuffer = ByteBuffer.wrap(frame.data);
            bufferInfo.set(0, frame.data.length, frame.presentationTimeUs - startTimeUs, frame.flags);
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
