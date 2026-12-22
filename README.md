# echo-muse

[Echo Muse 開発ノート](https://echo-muse.dev/) · [RSS](https://echo-muse.dev/rss.xml) · [AI 向け更新情報（JSON）](https://echo-muse.dev/updates.json)

Amazon Echo Show 5（第2世代 / `C76N8S` / コードネーム `cronos`、LineageOS 18.1）上で Meta の [muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk) プロトコルおよび「Hey Muse」ウェイクワードエンジンをネイティブ動作させ、Alexa のようにハンズフリー音声対話とリアルタイム字幕・公式アバター表示を行う Android スマートディスプレイ実装です。

## 構成

| パス | 役割 |
| --- | --- |
| `native/wakeword/muse_wakeword_jni.c` | `muse-gadget-sdk` の ExecuTorch + ESP-NN + TFLite Microfrontend 製「Hey Muse」推論器（`hey_muse.pte` 内蔵）と 24kHz→16kHz リサンプラーを Android から呼び出す JNI ブリッジ |
| `scripts/build_wakeword.py` | SHA-256 検証済みの ESP Component Registry アーカイブを取得し、Android NDK で `armeabi-v7a` 向け `libmuse_wakeword.so` をビルドするスクリプト |
| `native/opus/muse_opus_jni.c` / `scripts/build_opus.py` | Xiph 公式 `libopus 1.5.2`（SHA-256 検証済み）を Android NDK で `armeabi-v7a` 向け `libmuse_opus.so` としてビルドし、48kHz モノラル 20ms の Opus エンコード／デコードを提供する JNI ブリッジ |
| `app/src/main/java/jp/nuits/echomuse/protocol/` | BLE Community Pairing v5（`p256-hkdf-sha256-aes-gcm-v1`）、`Noise_XX_25519_AESGCM_SHA256` 多重化トランスポート、Muse Device API（VM 選択・起床・3時間ごとのトークンローテーション）、24kHz PCM16LE リアルタイム音声通話、公式アバター同期（`AvatarSync`：`/api/gadget/identity` からの静止画・状態別 MP4 動画取得・キャッシュ） |
| `app/src/main/java/jp/nuits/echomuse/rtc/` | リアルタイム動画通話（Thrift Compact JOIN、自己署名 P-256 DTLS ID、ICE-lite STUN UDP/TCP レース、RFC 3711 SRTP/SRTCP、RTP H.264 FU-A/STAP-A 再構成、Opus 双方向音声） |
| `app/src/main/java/jp/nuits/echomuse/video/` | MediaTek ハードウェア H.264 デコーダー（`MediaCodec` / `OMX.MTK.VIDEO.DECODER.AVC`）を `TextureView` `Surface` へゼロコピー描画するデコーダー |
| `app/src/main/java/jp/nuits/echomuse/ble/` | Android `BluetoothLeAdvertiser` / `BluetoothGattServer` による `MuseGadgetXXXXXX` BLE ペアリング周辺機器実装 |
| `app/src/main/java/jp/nuits/echomuse/audio/` | 24kHz モノラル `AudioRecord` / `AudioTrack` 入出力、24kHz PCM 合成チャイム（検知・接続完了・終了）、本体上部マイク遮断ボタン検知 |
| `app/src/main/java/jp/nuits/echomuse/service/` | 常駐 ForegroundService（`EchoMuseService`）と ADB 制御用 `AdminCommandReceiver`（`android.permission.DUMP` 保護） |
| `app/src/main/java/jp/nuits/echomuse/ui/` | Echo Show 5 の 960×480 横長タッチ画面向け UI（四辺外周シグナルフレーム＋左右2カラム構成、焼き付き防止モーション、夜間減光モード） |
| `scripts/set-sdk-token.ps1` | PC から ADB 経由で SDK トークン（`mgst_...`）の登録と BLE ペアリング受付開始を行う補助スクリプト |
| `scripts/gpio-privacy-button.kl` | 本体上部マイクミュートボタン（`gpio-privacy-button` / `key 116`）が `Generic.kl` で `POWER`（画面消灯・ロック）に割り当てられるのを防ぎ、`WAKEUP` に分離するためのキーレイアウト定義（`/system/usr/keylayout/gpio-privacy-button.kl`） |

## ビルドとテスト

`armeabi-v7a` 向けのネイティブライブラリと公式プロトコル適合テストベクターはリポジトリーに同梱されているため、クローン直後に単体テストと APK ビルドを実行できます。

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

ネイティブライブラリ（`libmuse_wakeword.so` / `libmuse_opus.so`）をソースから再ビルドする場合は、Android NDK を導入したうえで `muse-gadget-sdk` を `.cache/muse-gadget-sdk` に取得してビルドスクリプトを実行します（`ANDROID_NDK_HOME` / `ANDROID_SDK_ROOT` または標準の Android SDK パスを自動検出します）。

```powershell
mise run verify-interop
python scripts/build_wakeword.py
python scripts/build_opus.py
```

## 初回セットアップ（Muse アプリとのペアリング）

1. [gadgets.muse.ai/settings/sdk-tokens](https://gadgets.muse.ai/settings/sdk-tokens) で SDK トークン（`mgst_...`、48文字）を発行します。
2. Echo Show 5 を USB（または同一 LAN のワイヤレス ADB）で接続し、以下を実行してトークン登録と BLE ペアリング受付（10分間）を開始します（本体画面から直接入力することも可能です）。

```powershell
pwsh scripts/set-sdk-token.ps1 mgst_xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx -OpenPairing
```

3. スマートフォンの **Muse** アプリを開き、**Settings > Devices > Developer mode** で **Allow community devices** を有効にします。
4. **Settings > Devices > ＋ (Add Device)** から、Echo Show 5 の画面に表示されている **`MuseGadgetXXXXXX`** を選択し、案内される現在の Wi-Fi 接続を選んで完了します。

ペアリング完了後は待機時計画面に移行し、**「Hey Muse」** と話しかけるか画面の **「タップして話す」** を押すだけでリアルタイム音声対話が始まります。

## 音量・明るさ・音楽アプリの操作

Echo Muse を画面に表示した状態で依頼します。最初の利用時に Android の設定が開いたら、必要な権限を確認して Echo Muse への許可を選び、「戻る」で **2分以内** にアプリへ戻ってください。保留した操作を一度だけ実行し、結果を画面に表示します。許可せずに戻ると操作は取り消されます。

| 依頼の例 | 必要な設定 |
| --- | --- |
| 「音量を30%にして」 | 追加の許可は不要です。 |
| 「画面の明るさを40%にして」 | 「システム設定の変更」を許可します。端末全体の明るさが手動設定になります。 |
| 「音楽を止めて」「次の曲にして」「今の曲は何？」 | 「通知へのアクセス」を許可します。再生セッションのある音楽アプリが必要です。Echo Muse は通知本文を読み取ったり送信したりしません。 |

設定から戻った後の結果は端末に表示されます。詳しくは [権限の確認と Gadget SDK の調査結果](docs/muse-protocol-scope.md#操作に必要な権限と-muse-への応答) を参照してください。

## Muse が休止したとき

「Muse は休止中です」と表示されたら、スマートフォンか PC で [muse.ai](https://muse.ai/) を開き、ペアリングに使ったアカウントでログインしてください。VM が復帰すると Echo Muse が自動で再接続します。

再接続すると案内が消え、そのまま待受画面に戻ります。ガジェット単独で復帰できない現象は [Muse Gadget SDK の Issue #701](https://github.com/meta/muse-gadget-sdk/issues/701) でも報告されています。

## 電波法・運用上の注意

- LineageOS 導入時に `/system/vendor/build.prop` へ `ro.boot.wificountrycode=JP` を設定し、`Wifi Country Code = JP` で動作させています。
- 5GHz 帯の屋外・親機制限を避けるため、端末の Wi-Fi テザリング（SoftAP）機能は使用しないでください。

## ライセンス

本リポジトリーのコードは [MIT License](LICENSE) の下で公開されています。同梱のネイティブライブラリおよびプロトコル適合テストベクターに含まれるサードパーティ製オープンソースソフトウェアの著作権表示・ライセンス条件については [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照してください。

## スマホ在宅ロック・省エネ・夜間モード（ビルド#9）

- 設定画面の「スマホ登録」で、ペアリング済みBluetoothデバイスから自分のスマホを登録できます。登録後は、そのスマホがBluetooth接続中のときだけ「Hey Muse」と画面タップで通話を開始できます。未接続時は時計・日付・曜日だけを薄く表示する省エネ画面になります。通話中に切断されても、その通話は最後まで続きます。
- 設定変更は、登録スマホが接続中のときだけできます（未登録の間は初回設定のため変更できます）。
- 無操作が続くと省エネ画面に入ります（5/10/15/30分から選択）。「Hey Muse」か画面タップで復帰します。
- 夜間モード（初期値23:00〜7:00、30分刻みで変更可）では画面が真っ黒または薄い時計表示になり、音量はミュートされます。「Hey Muse」かタップでは通常対応せず、メモだけをEcho内に録音します。保存後は薄く「メモしました」と表示されます。メモは夜間モード終了後（初期値7:00）に、録音音声を入力とする通話を自動で開始してMuseへ送り、返答が朝の報告として流れます。送信が完了するまで録音ファイルは削除されません。
- スマホを機種変更した場合など、登録を解除したいときはADBで次を実行します。

```powershell
adb shell am broadcast -a jp.nuits.echomuse.ACTION_CLEAR_PHONE_REGISTRATION -n jp.nuits.echomuse/.service.AdminCommandReceiver
```

## ビルド#10の変更

- スマホ接続判定にA2DPシンクとAVRCPのプロファイルを追加しました。登録直後の10分間（または接続を初めて検出するまで）は、判定に失敗しても設定ロックや省エネ画面で操作不能にならない安全策を入れました。
- 無操作省エネ画面の設定に「なし」を追加しました（なし/5/10/15/30分）。
- 省エネ画面と夜間モードの時計・日付・曜日が薄く見える明るさに調整しました（真っ黒設定のときだけ真っ暗）。
- 夜間モードで画面タップすると待機画面に復帰します。メモ録音は「Hey Muse」のときだけです。
- 夜間メモを朝送るとき、返答を音声で流しません。
- 読み上げ速度の診断ログ（DiagPlayback）を追加しました。

## ビルド#12の変更

- 読み上げ速度の診断ログ（DiagPlayback）を追加：入力音量（inRms）、再生位置（head）、書き込み済みサンプル数、出力先（routed）、バッファ枯渇回数（underruns）、ゲイン。1.0倍でも同じログを出す
- 省エネ・夜間画面の時計移動をアニメーションなしの一瞬切り替えに変更（省エネ開始時も含む）
- 待機画面のアバターを動き動画6種類（待機の揺れ、手を振る、考え中、伸びとあくび、飛び跳ねる、しょぼん）に差し替え、状態に合わせて再生。動画は assets 内の base64 テキストから初回起動時に展開する。映像モードのライブ映像は従来どおり

## ビルド#11の変更

- 夜間に画面タップで待機画面へ復帰した後は通常会話もでき、音量ミュートも解除します。メモ録音は夜間画面で「Hey Muse」と話しかけたときだけです。無操作10分後は夜間モード（ミュート）に戻ります。
- 省エネ・夜間画面から待機画面へ戻るとき、画面の明るさを必ず通常に戻します。
- 待機画面のアバターを右に固定し、左右入れ替えをやめました（小さなずれによる焼き付き防止は継続）。
- 省エネ・夜間画面の時計表示は、焼き付き防止で左上→右上→右下→左下→真ん中の順に5分ごとに移動します。
- 日中の無操作省エネ画面は今より明るくしました。夜間モードの明るさは今のままです。
- 読み上げ速度変換を自作WSOLAからSonicライブラリ（`app/src/main/java/sonic/Sonic.java`、Apache-2.0、Bill Cox）に置き換えました。1.0倍以外で無音になる問題への対応です。
- スマホ接続判定を、Bluetoothの接続・切断の合図（ACL）を直接使う形に直しました。
