package com.example.replayrecorder;

import android.Manifest;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.view.View;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import java.io.File;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

public class MainActivity extends ComponentActivity {

    private TextView statusText;
    private TextView folderText;
    private MediaProjectionManager projectionManager;

    private Button startButton;
    private Button stopButton;
    private Switch micSwitch;
    private boolean updatingMicSwitch = false; // プログラムからの切り替えで、リスナーが反応しないようにする

    private Spinner bufferDurationSpinner;
    private Spinner qualitySpinner;

    private int[] bufferDurationValues;

    private final ActivityResultLauncher<Intent> screenCaptureLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    startRecordingService(result.getResultCode(), result.getData());
                } else {
                    Toast.makeText(this, "画面収録の許可が得られませんでした", Toast.LENGTH_SHORT).show();
                }
            });

    private final ActivityResultLauncher<String[]> requestPermissionsLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), granted -> {
                boolean allGranted = true;
                for (Boolean value : granted.values()) {
                    if (value == null || !value) {
                        allGranted = false;
                        break;
                    }
                }
                if (allGranted) {
                    launchScreenCapturePrompt();
                } else {
                    Toast.makeText(this, "必要な権限が許可されていません", Toast.LENGTH_SHORT).show();
                }
            });

    // 保存先フォルダをユーザーに選んでもらうためのSAFピッカー
    private final ActivityResultLauncher<Uri> folderPickerLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), uri -> {
                if (uri != null) {
                    // 端末再起動後も書き込めるよう、永続的な権限を取得する
                    getContentResolver().takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    );
                    getSharedPreferences(Prefs.NAME, MODE_PRIVATE).edit()
                            .putString(Prefs.KEY_SAVE_TREE_URI, uri.toString())
                            .apply();
                    updateFolderText(uri);
                    Toast.makeText(this, "保存先フォルダを設定しました", Toast.LENGTH_SHORT).show();
                }
            });

    // サービスからの状態変化(録画の開始/停止、マイクの強制OFFなど)を受け取る
    private final RecordingState.Listener recordingListener = new RecordingState.Listener() {
        @Override
        public void onRecordingStateChanged(boolean recording) {
            updateRecordingUi();
        }

        @Override
        public void onMicStateChanged(boolean enabled) {
            setMicSwitchChecked(enabled);
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLogger.init(getApplicationContext());
        logPreviousExitReasons();
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.statusText);
        folderText = findViewById(R.id.folderText);
        projectionManager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);

        bufferDurationSpinner = findViewById(R.id.bufferDurationSpinner);
        qualitySpinner = findViewById(R.id.qualitySpinner);

        bufferDurationValues = getResources().getIntArray(R.array.buffer_duration_values);

        restoreFolderText();
        setupSettingsSpinners();

        findViewById(R.id.selectFolderButton).setOnClickListener(v -> folderPickerLauncher.launch(null));
        startButton = findViewById(R.id.startButton);
        stopButton = findViewById(R.id.stopButton);
        micSwitch = findViewById(R.id.micSwitch);

        startButton.setOnClickListener(v -> requestPermissionsThenStart());
        findViewById(R.id.saveButton).setOnClickListener(v -> {
            sendServiceAction(ScreenRecordService.ACTION_SAVE_REPLAY);
            Toast.makeText(this, "直近の映像を保存します", Toast.LENGTH_SHORT).show();
        });
        stopButton.setOnClickListener(v -> sendServiceAction(ScreenRecordService.ACTION_STOP));
        setupMicSwitch();
        findViewById(R.id.shareLogButton).setOnClickListener(v -> shareLogFile());
        findViewById(R.id.clearLogButton).setOnClickListener(v -> {
            AppLogger.clear();
            Toast.makeText(this, "ログをクリアしました", Toast.LENGTH_SHORT).show();
        });
    }

    // ---------------------------------------------------------------------
    // ログファイルの共有
    // ---------------------------------------------------------------------

    private void shareLogFile() {
        File logFile = AppLogger.getLogFile();
        if (logFile == null || !logFile.exists() || logFile.length() == 0) {
            Toast.makeText(this, "ログファイルがまだありません", Toast.LENGTH_SHORT).show();
            return;
        }

        Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", logFile);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_STREAM, uri);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(intent, "ログを共有"));
    }

    @Override
    protected void onStart() {
        super.onStart();
        RecordingState.addListener(recordingListener);
        // 画面が見えていない間に録画が止まった/始まった場合にも、表示を合わせる
        updateRecordingUi();
        setMicSwitchChecked(getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                .getBoolean(Prefs.KEY_MIC_ENABLED, false));
    }

    @Override
    protected void onStop() {
        super.onStop();
        RecordingState.removeListener(recordingListener);
    }

    // ---------------------------------------------------------------------
    // 録画中かどうかに応じた表示(録画開始ボタンと停止ボタンの入れ替え)
    // ---------------------------------------------------------------------

    private void updateRecordingUi() {
        boolean recording = RecordingState.isRecording();
        startButton.setVisibility(recording ? View.GONE : View.VISIBLE);
        stopButton.setVisibility(recording ? View.VISIBLE : View.GONE);
        statusText.setText(recording
                ? "リプレイバッファ録画中…(直近" + RecordingState.getBufferSeconds() + "秒を常時保持)"
                : "録画停止中");
    }

    // ---------------------------------------------------------------------
    // マイク音声のON/OFF
    // ---------------------------------------------------------------------

    private void setupMicSwitch() {
        SharedPreferences prefs = getSharedPreferences(Prefs.NAME, MODE_PRIVATE);
        setMicSwitchChecked(prefs.getBoolean(Prefs.KEY_MIC_ENABLED, false));

        micSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (updatingMicSwitch) return;
            prefs.edit().putBoolean(Prefs.KEY_MIC_ENABLED, checked).apply();

            // 録画中なら、その場で反映するようサービスに伝える(停止中は次の録画開始時に反映される)
            if (RecordingState.isRecording()) {
                Intent intent = new Intent(this, ScreenRecordService.class);
                intent.setAction(ScreenRecordService.ACTION_SET_MIC);
                intent.putExtra(ScreenRecordService.EXTRA_MIC_ENABLED, checked);
                startService(intent);
            }
        });
    }

    private void setMicSwitchChecked(boolean checked) {
        if (micSwitch == null || micSwitch.isChecked() == checked) return;
        updatingMicSwitch = true;
        micSwitch.setChecked(checked);
        updatingMicSwitch = false;
    }

    // ---------------------------------------------------------------------
    // 録画設定(録画時間・画質)
    // ---------------------------------------------------------------------

    private void setupSettingsSpinners() {
        SharedPreferences prefs = getSharedPreferences(Prefs.NAME, MODE_PRIVATE);

        int savedBufferSeconds = prefs.getInt(Prefs.KEY_BUFFER_SECONDS, Prefs.DEFAULT_BUFFER_SECONDS);
        int savedQualityLevel = prefs.getInt(Prefs.KEY_QUALITY_LEVEL, Prefs.DEFAULT_QUALITY_LEVEL);

        bufferDurationSpinner.setSelection(Math.max(0, indexOf(bufferDurationValues, savedBufferSeconds)));
        qualitySpinner.setSelection(Math.min(2, Math.max(0, savedQualityLevel)));

        bufferDurationSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                prefs.edit().putInt(Prefs.KEY_BUFFER_SECONDS, bufferDurationValues[position]).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });


        qualitySpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                prefs.edit().putInt(Prefs.KEY_QUALITY_LEVEL, position).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private static int indexOf(int[] array, int value) {
        for (int i = 0; i < array.length; i++) {
            if (array[i] == value) return i;
        }
        return -1;
    }

    // ---------------------------------------------------------------------
    // 保存先フォルダ表示
    // ---------------------------------------------------------------------

    private void restoreFolderText() {
        String uriString = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                .getString(Prefs.KEY_SAVE_TREE_URI, null);
        if (uriString != null) {
            updateFolderText(Uri.parse(uriString));
        }
    }

    private void updateFolderText(Uri uri) {
        String docId;
        try {
            docId = DocumentsContract.getTreeDocumentId(uri);
        } catch (Exception e) {
            docId = uri.toString();
        }
        folderText.setText("保存先: " + docId);
    }

    // ---------------------------------------------------------------------
    // 権限・録画制御
    // ---------------------------------------------------------------------

    private void requestPermissionsThenStart() {
        List<String> needed = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!needed.isEmpty()) {
            requestPermissionsLauncher.launch(needed.toArray(new String[0]));
        } else {
            launchScreenCapturePrompt();
        }
    }

    private void launchScreenCapturePrompt() {
        screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent());
    }

    private void startRecordingService(int resultCode, Intent data) {
        Intent intent = new Intent(this, ScreenRecordService.class);
        intent.setAction(ScreenRecordService.ACTION_START);
        intent.putExtra(ScreenRecordService.EXTRA_RESULT_CODE, resultCode);
        intent.putExtra(ScreenRecordService.EXTRA_RESULT_DATA, data);
        ContextCompat.startForegroundService(this, intent);
        // ボタンや状態表示は、サービスが録画を始めた時点で RecordingState 経由で切り替わる
    }

    private void sendServiceAction(String action) {
        Intent intent = new Intent(this, ScreenRecordService.class);
        intent.setAction(action);
        // 保存・停止は録画中のサービスへの指示なので startService で十分。
        // startForegroundService を使うと、録画していない時に押すと
        // 「5秒以内に startForeground が呼ばれなかった」としてアプリが強制終了される。
        startService(intent);
    }
    // ---------------------------------------------------------------------
    // 前回のプロセス終了理由(システムに止められた原因の調査用)
    // ---------------------------------------------------------------------

    /**
     * Android 11以降、OSが「なぜアプリのプロセスを終了させたか」を記録している。
     * まだログに出していない分だけをログファイルに書き出す。
     */
    private void logPreviousExitReasons() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            List<ApplicationExitInfo> infos = am.getHistoricalProcessExitReasons(getPackageName(), 0, 5);
            SharedPreferences prefs = getSharedPreferences(Prefs.NAME, MODE_PRIVATE);
            long lastLogged = prefs.getLong(Prefs.KEY_LAST_EXIT_LOGGED_TS, 0L);
            long newest = lastLogged;
            for (ApplicationExitInfo info : infos) {
                if (info.getTimestamp() <= lastLogged) continue;
                AppLogger.i("ExitInfo", "前回のプロセス終了: reason=" + exitReasonName(info.getReason())
                        + ", time=" + new Date(info.getTimestamp())
                        + ", rss=" + (info.getRss() / 1024) + "MB"
                        + ", desc=" + info.getDescription());
                newest = Math.max(newest, info.getTimestamp());
            }
            if (newest > lastLogged) {
                prefs.edit().putLong(Prefs.KEY_LAST_EXIT_LOGGED_TS, newest).apply();
            }
        } catch (Exception e) {
            AppLogger.e("ExitInfo", "終了理由の取得に失敗しました", e);
        }
    }

    private static String exitReasonName(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF(アプリ自身が終了)";
            case ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED(シグナルで終了)";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY(メモリ不足でOSが終了)";
            case ApplicationExitInfo.REASON_CRASH: return "CRASH(例外でクラッシュ)";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE(ネイティブクラッシュ)";
            case ApplicationExitInfo.REASON_ANR: return "ANR(応答なし)";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "INITIALIZATION_FAILURE";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "PERMISSION_CHANGE";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE_USAGE(リソース使いすぎ)";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED(ユーザー操作)";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "USER_STOPPED";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCY_DIED";
            case ApplicationExitInfo.REASON_OTHER: return "OTHER(OSの判断による終了)";
            default: return "reason=" + reason;
        }
    }
}
