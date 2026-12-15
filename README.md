# Arrows Capture Tools

[English](README.en.md)

FCNT arrows Alpha（M08、日本向け Android 16 / API 36、arm64-v8a）の標準画面録画用 Vector モジュールです。アプリのパッケージ名は `net.ryuya_dev.arrowscapture` です。

## できること

| 設定 | 初期値 | 動作 |
| --- | --- | --- |
| 拡張機能を有効にする | オン | オフにすると個別設定を保存したまま拡張機能を停止します。 |
| 回転時の黒帯を補正 | オン | 録画開始時の解像度を保ち、映像を回転させて出力に収めます。 |
| 180度の反転を無視 | オフ | 黒帯補正中、縦と横でそれぞれ最初の向きを保ちます。 |
| ウィンドウを固定 | オフ | アプリ録画で最初の Activity のメインウィンドウを映します。別の Activity には移りません。 |
| 対象アプリの音声のみを録音 | オン | アプリ録画時の内部音声の初期範囲を決めます。 |

アプリ録画の開始画面で「内部音声」または「マイクと内部音声」を選ぶと、「内部音声の範囲」から「対象アプリのみ」と「端末全体」を選べます。この選択はその録画にだけ使います。マイクのみ・音声なしでは変更できず、全画面録画では行を表示しません。

## 導入

1. libxposed API 102 対応の Vector が使える M08 に、署名済み APK をインストールします。
2. Vector で Arrows Capture Tools を有効にします。対象はシステムフレームワーク（`system`）と `com.android.systemui` です。初回は端末を再起動します。
3. アプリで「状態を更新」を押し、system_server と SystemUI の PID、クラッシュ保護、DexKit の状態を確認します。初回解析が終わったら、標準のクイック設定から画面録画を開始します。

更新時は録画を終了し、開始ダイアログも閉じてください。Vector の自動ホットリロードと、接続時の旧バージョン検出を利用します。更新待ちが続く場合は「状態を更新」で再試行できます。起動直後の異常終了が3回続くと、そのホストで次回からフックを停止します。原因を解消後に「クラッシュ保護をリセット」を押してください。

## 設計

GalaxyCaptureTools から、標準録画で利用できる回転補正、ウィンドウ固定、内部音声の範囲選択を移植しました。M08 は SystemUI 内で録画を処理するため、Samsung 固有の録画アプリや独自ピッカーへの依存を省きました。

- system_server では SystemUI 所有の録画に限定し、純正の SurfaceControl トランザクションでミラーを調整します。通常はオーバーレイも同じ座標に変換します。固定中は対象ウィンドウだけを合成し、再レイアウトでフレームが空になる間は映像を隠します。映像の再エンコードや CPU へのフレームコピーは行いません。
- SystemUI ではタスク ID と起動用トークンを組にし、音声の選択を最長60秒間、1回分だけ保持します。対象アプリに限定するときは、権限付きの問い合わせで録画セッションの所有者と対象 UID を照合し、内部音声の構築時だけ UID フィルターを追加します。
- 設定は RemotePreferences の `arrows_capture_tools` で共有します。DexKit は services.jar と SystemUI.apk を各ホストでバックグラウンド解析します。解決結果と CrashGuard の状態は端末のロック解除前にも読めるホスト別領域に保存します。キャッシュが有効なら再解析を省略します。解析できない場合は既知のシグネチャを試します。

## 制限事項

- R8 最適化済みの署名済み Release APK は M08 実機でのインストール・設定画面起動、および M08 実機由来の `services.jar` / `SystemUI.apk` に対する DexKit 全12バインディングの一意解決とキャッシュ復元を確認済みです。Vector 有効化後の実録画・設定反映・ホットリロードは未検証です。OS 更新で非公開 API が変わると利用できなくなる場合があります。
- 出力と映像の縦横比が一致しない場合、映像全体を残すため余白が生じます。固定した Activity が終了した場合、映像が非表示のままになることがあります。固定中に固定設定または全体設定をオフにすると、意図せず録画対象が広がるのを防ぐため録画を終了します。
- 音声の範囲は録画開始時に確定します。UID を確認できない場合は、アプリ限定の録画を開始できません。同じ UID の音声は区別できません。
- 保護画面のスクリーンショット・録画、通話・VoIP 音声、アプリ側の音声キャプチャ制限には端末標準の設定が適用されます。

## ビルド

JDK 21、Android SDK Platform 37、Android SDK Build Tools、同梱の Gradle 9.6 ラッパーを使います。SDK の場所は `ANDROID_HOME` に設定します。

```sh
./gradlew testReleaseUnitTest assembleDebug assembleRelease
```

APK は `app/build/outputs/apk/{debug,release}/` に生成されます。Release は R8 とリソース縮小を有効にしています。署名設定は環境変数 `ARROWS_CAPTURE_SIGNING_PROPS` のパス、未指定時は `~/.android/keystores/arrows-m08-capture-tools-signing.properties` から読みます。ファイルがなければ Release は未署名です。設定項目は `storeFile`（絶対パス）、`storePassword`、`keyAlias`、`keyPassword` です。keytool で生成した PKCS12 ではストアと鍵で共通のパスワードを使用します。鍵と署名設定はリポジトリの外に保管してください。

## ライセンス

[MIT](LICENSE)。arrows-m08-fjhome-tweaks と GalaxyCaptureTools の実装を一部利用しています。
