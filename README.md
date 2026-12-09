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
2. 生成されたプロジェクトに対し、このzip内のファイルで以下を**上書き/追加**してください
   - `app/build.gradle`(または`build.gradle.kts`を使っている場合は、同じ内容を反映)
   - `app/src/main/AndroidManifest.xml`
   - `app/src/main/res/layout/activity_main.xml`
   - `app/src/main/res/values/strings.xml`
   - `app/src/main/res/values/arrays.xml`
   - `app/src/main/java/com/example/replayrecorder/` 以下のJavaファイル一式
   - (`app/src/main/res/mipmap-*/ic_launcher*` はテンプレート生成のものをそのまま使えばOKです)
3. **Kotlinプラグインを使わない場合**: もし元のプロジェクトが`build.gradle.kts`(Kotlin DSL)で、かつ`org.jetbrains.kotlin.android`プラグインが適用されている場合、コードは全てJavaになったので削除して構いません(残しても実害はありません)
4. Gradle Syncを実行してビルド

## Java化にあたっての変更点

- 全てのソースコードを`.kt`から`.java`に書き直しました(`MainActivity`, `ScreenRecordService`, `FrameRingBuffer`, `EncodedFrame`, `Prefs`は同じクラス名・同じ責務のまま)
- Kotlinの`enum class TrackType`は`TrackType.java`として独立したファイルに分離しました
- 依存ライブラリは`-ktx`拡張なしの素のAndroidX成果物(`androidx.core:core`, `androidx.activity:activity`)を使用しています
- 動作・機能面での変更は一切ありません(リプレイバッファ、内部音声キャプチャ、保存先フォルダ選択、録画設定はすべて同じ挙動です)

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

## アプリ画面から設定できる項目

アプリ起動画面のスピナーから、**次回の録画開始時に反映される**設定を変更できます(設定はSharedPreferencesに保存され、アプリを閉じても保持されます)。

| 設定 | 選択肢 |
|---|---|
| 録画時間(リプレイバッファの長さ) | 30秒 / 60秒 / 90秒 / 120秒 / 150秒 / 180秒 / 210秒 / 240秒 / 300秒 |
| フレームレート(設定項目は用意してますが、実際にはデバイスのリアルタイムの描画速度に依存します。) | 15fps / 30fps / 60fps(60fpsは端末により非対応の場合あり) / 120fps |
| 画質 | 低画質(854px/4Mbps) / 標準画質(1280px/8Mbps) / 高画質(1920px/16Mbps) |

※ 録画中に設定を変えても即座には反映されません。一度「停止」してから設定を変更し、再度「録画開始」してください。

選択肢自体を増やしたい場合は `app/src/main/res/values/arrays.xml` の各配列に項目を追加し、画質プリセットの詳細値(長辺px・ビットレート)を変えたい場合は `ScreenRecordService.kt` 内の `qualityPreset()` 関数を編集してください。

## メモリ使用量の安全対策

「画質×フレームレート×録画時間」の組み合わせによっては、リプレイバッファがメモリを使い切ってOutOfMemoryでクラッシュすることがあります(例: 高画質1920px/16Mbps × 60fps × 120秒 ≒ 240MB)。

これを防ぐため、以下の対策を入れています。

- **`FrameRingBuffer`の合計バイト数上限**(`ScreenRecordService.kt`内`MAX_BUFFER_BYTES`、既定150MB): 指定した録画時間よりも、この合計サイズ上限が優先されます。上限に達すると、設定した秒数分より短い範囲しか保持できなくなりますが、クラッシュは防げます(ログに警告が出ます)
- **`android:largeHeap="true"`**: アプリが使えるヒープの上限自体を増やし、余裕を持たせています

高画質・長時間・高フレームレートを組み合わせたい場合は、`MAX_BUFFER_BYTES`の値を増やすこともできますが、端末のメモリに応じてクラッシュしやすくなる点にご注意ください。

## 調整できるパラメータ(`ScreenRecordService.java` 内)

| 定数 | 内容 |
|---|---|
| `MAX_BUFFER_BYTES` | リングバッファが実際に使うメモリの安全上限(既定150MB) |
| `VIDEO_I_FRAME_INTERVAL` | キーフレーム間隔(短くすると保存開始点の精度が上がるがファイルサイズ増) |
| `AUDIO_BITRATE` / `AUDIO_SAMPLE_RATE` | 内部音声のビットレート・サンプルレート |

## 既知の制限・今後の改善余地

- メモリ上にバッファを保持するため、端末のメモリに余裕がない場合は`BUFFER_DURATION_US`やビットレートを下げてください(目安: ビットレート×秒数÷8 = 使用メモリ)
- 音声と映像のタイムスタンプは概算同期です。厳密な同期が必要な場合はタイムスタンプ生成ロジックの調整が必要です
- 通知に「保存」ボタンを追加する(アプリを開かず即保存)、解像度/ビットレートを設定画面から変更可能にする、なども拡張しやすい構成にしています
