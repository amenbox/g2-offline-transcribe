# 文字起こしくん

Even Realities G2 用の「文字起こし専用」Android アプリ。

公式 Conversate と違い：

- **オフラインで動く**（日本語専用モデル Haas-ja-v1.5 をスマホの CPU で動かす）
- **Hub を経由しない**（独立アプリ、起動即接続）
- **機能は文字起こしだけ**（AI 連携・写真・メニュー等は無し）

主に聴覚障害者のオフライン環境会話補助用途を想定。

> **個人の趣味プロジェクトです。** 本業エンジニアではない作者が AI 支援（Claude Code）で書いた、いわゆる「バイブコーディング」の産物です。バグ・予期しない挙動・端末によっては動かない等が十分あり得ます。無保証・自己責任で使ってください。

## 動作環境

- Android 12（API 31）以上
- G2 グラス本体
- i8mm 命令に対応した CPU の端末（Pixel 10 で確認済み）。未対応の端末では音声認識が動きません
- 音声認識モデル用の空き容量 約 634MB

## インストール

ビルド済みの APK を [Releases](../../releases) からダウンロードしてください。

スマホ単体で入れる場合：

1. スマホのブラウザで Releases ページを開いて `mojiokoshi-kun-v○.○.apk` をダウンロード
2. Android の設定でブラウザ（またはファイルマネージャ）に「不明なアプリのインストール」を許可
3. ダウンロードした APK をタップしてインストール

PC 経由なら `adb install mojiokoshi-kun-v○.○.apk` でも入ります。

> debug 署名でビルドされた APK です。Google Play 公開や正式配布用ではありません。個人用途で使う範囲ならこのまま動きます。

## 使い方

1. アプリを起動。権限（Bluetooth / マイク / 通知）を許可。
2. 初回だけ、設定画面から音声認識モデル（約 634MB）をダウンロードして再起動。続けて「速度を測って最適化」を押しておくと、その端末で一番速い設定になります。
   以後は自動で G2 に接続し、字幕表示が始まります。
3. G2 のテンプルをシングルタップで現在のセッションをクリア。
   ダブルタップで一時停止 / 再開。一時停止中は認識とマイクを止めて電池を節約する（G2 との接続は保つ）。外部マイクだけは、閉じると Jabra がミュートに戻るため開いたままにし、届いた音は捨てる。通知、クイック設定の「文字起こしくん」、アプリ画面のボタンでも切り替えられる。
4. 画面下部の「終了」で完全終了。
5. 万一「音声エンジン使用不可」と表示された場合は、画面上部に出る赤い「アプリを再起動」ボタンをタップ。

## 公式アプリとの併用に関する注意

G2 の BLE 接続は同時に 1 つのアプリしか保持できません。Even Realities 公式 Hub や MentraOS が G2 に繋がっている状態だと、本アプリは G2 に接続できません（逆も同様）。

両方を入れて状況に応じて使い分けたい場合、切り替えのたびに手動で次の操作が必要です：

1. 使うのをやめる側のアプリを Android 設定 → アプリ → **強制停止**
2. Bluetooth を一度 **OFF → ON**
3. 使う側のアプリを起動

これで後から起動したアプリが BLE を握れる状態になります。
筆者の運用例：オフラインは本アプリ、オンラインや精度が必要な場面は公式 Hub、という使い分けです。

## 自分でビルドする場合

```bash
git clone <repo>
cd g2dev
# Android Studio で開く、または
./gradlew assembleDebug
```

`local.properties` には `sdk.dir` のみあれば足ります。
出来上がる APK は `app/build/outputs/apk/debug/app-debug.apk`。

先に、音声認識を動かす `haas-gguf` の Android 用バイナリを作る必要があります（Android NDK、CMake、Ninja を使用）。無いままビルドすると音声認識が動きません：

```bash
ANDROID_NDK_HOME=/path/to/ndk tools/build-haas-gguf.sh
```

`./gradlew assembleDebug -Ptrial` でビルドすると、通常版とは別のアプリ（ID の末尾が `.trial`）としてビルドされ、並べて入れられます。G2 に同時接続できるのは片方だけです。GitHub Actions の「Trial APK」でも同じものを作れます。

## 音声認識エンジン

Third Intelligence の日本語専用モデル [Haas-ja-v1.5](https://huggingface.co/third-intelligence/Haas-ja-v1.5)（GGUF・q8_0）を、公式の `haas-gguf` で動かします。モデルを初回にダウンロードしたあとは、完全オフラインで動作します。

設定画面の「字幕の出し方」で、確定の早さを優先するか、長めに区切るかを選べます。

## マイク音源

設定画面から切り替え：

| 選択 | 動作 |
|---|---|
| G2 グラス内蔵マイク | 既定。BLE 経由で G2 の DSP 処理済み音声を受け取る |
| スマホ本体マイク | Pixel 側のマイク（`VOICE_RECOGNITION` ソース）で拾う。G2 は表示専用として使う |
| 外部マイク | Bluetooth / USB でスマホにつないだ Jabra などで拾う。見つからない間は本体マイクに切り替わる。Bluetooth の場合、使用中は通話と同じ接続になる |

## 設計メモ

- 文字起こし以外の機能は持たない方針
- 本体マイク・外部マイクの値がまったく変化しない状態が約 3 秒続くか、音が届かなくなると、「マイクの音が入っていません。マイクを確認してください」と出す（Jabra のミュートなど）。G2 には 1 回だけ 2 秒ほど、スマホには音が戻るまで表示する
- 既定は G2 内蔵マイクの LC3 音声を BLE 経由で受け取り、デコード後に STT へ流す（スマホマイクへの切替も可能）
- BLE 層は [Mentra Bluetooth SDK](https://github.com/Mentra-Community/MentraOS) を利用

## ライセンス

MIT License — [LICENSE](LICENSE) を参照。

### 利用しているサードパーティ

- [Mentra Bluetooth SDK](https://github.com/Mentra-Community/MentraOS)（MIT License, © Mentra Community）
- [Haas-ASR / Haas-ja-v1.5](https://github.com/third-intelligence/Haas-ASR)（Apache-2.0, Third Intelligence）と [ggml](https://github.com/ggml-org/ggml)（MIT License）。`haas-gguf` は、字幕の更新間隔をアプリから変えられるように一部変更しています（変更箇所は [tools/build-haas-gguf.sh](tools/build-haas-gguf.sh)）。モデルは変更していません
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0。Mentra SDK が参照するクラスのみ）
- AndroidX / Kotlin / OkHttp / Gson 他、各々のオープンソースライセンス
