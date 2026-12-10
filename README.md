# ReplayRecorder

Android向け「リプレイバッファ」機能付き画面収録アプリのサンプル実装です。
常時バックグラウンドで直近60秒(変更可)を録画し続け、ボタン一つでその区間だけをmp4として保存します。
内部音声(端末が再生している音)も一緒に録音します。このアプリはclaudeを使用して制作しています。

## セットアップ手順

1. Android Studio で **File > New > New Project > Empty Views Activity** を選択
   - Name: `ReplayRecorder`
   - Package name: `com.example.replayrecorder`
   - Language: **Java**
   - Minimum SDK: **API 29 (Android 10)** 以上
2. 「ReplayRecorder.apk」をダウンロードし、「Google Files」なとのファイル管理アプリからインストールしてください。その際、ウイルスチェックを求められる場合があります。

## 使い方

1. アプリを起動し「リプレイバッファ録画開始」をタップ
2. 画面収録の許可ダイアログ、マイク権限・通知権限ダイアログが出るので許可
3. バックグラウンドで直近60秒が常に保持され続けます
4. 「直近60秒を保存」をタップすると、その時点までの直近60秒が
   `/Android/data/com.example.replayrecorder/files/Movies/ReplayRecorder/` にmp4として保存されます
5. 「停止」で録画を終了します

## 実装のポイント

- **リプレイバッファの仕組み**: `MediaCodec` の出力(エンコード済みH.264/AACフレーム)を
  `FrameRingBuffer` にコピーして保持し、古いフレームは自動的に破棄します。
  保存時は直近の映像キーフレームまで遡ってから `MediaMuxer` で1本のmp4に書き出します。
  (H.264はキーフレームからしかデコードを開始できないため)
- **画面キャプチャ**: `MediaProjection` + `VirtualDisplay` + `MediaCodec` のSurface入力
- **内部音声キャプチャ**: `AudioPlaybackCaptureConfiguration`(API 29+)。DRM保護されたコンテンツ(一部の動画配信アプリなど)は仕様上キャプチャできません
- **Foreground Service**: Android 10+で`MediaProjection`利用に必須。Android 14以降は`foregroundServiceType="mediaProjection"`の指定と`FOREGROUND_SERVICE_MEDIA_PROJECTION`権限が必須
- 最大のメモリ使用量は約1GB(1GiB)です。端末によっては正常に録画できない場合やアプリがクラッシュすることがあります。
- 正常に録画ができない場合は録画時間を短くしてみたり録画画質を下げてみてみたりしてください。

## アプリ画面から設定できる項目

アプリ起動画面のスピナーから、**次回の録画開始時に反映される**設定を変更できます(設定はSharedPreferencesに保存され、アプリを閉じても保持されます)。

| 設定 | 選択肢 |
|---|---|
| 録画時間(リプレイバッファの長さ) | 30秒 / 60秒 / 90秒 / 120秒 / 150秒 / 180秒 / 210秒 / 240秒 / 270秒 / 300秒 |
| フレームレート | 端末の描画速度に合わせて可変します |
| 画質 | 低画質(854px/4Mbps) / 標準画質(1280px/8Mbps) / 高画質(1920px/16Mbps) |
| 保存先 | 画面上部のボタンから動画の保存先を変更できます。 |

※ 録画中に設定を変えても即座には反映されません。一度「停止」してから設定を変更し、再度「録画開始」してください。
