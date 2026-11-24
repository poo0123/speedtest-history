# Speedtest履歴

Ookla Speedtest アプリの測定結果を取り込み、キャリア・回線・期間・地名で検索して、一覧・地図・統計で見るための Android アプリ（計測機能はありません）。

## 取り込み方
1. Speedtest（Ookla）アプリ → 右上メニュー →「結果」
2. 右上の共有ボタン → 共有先で「Speedtest履歴」を選ぶ

- 取り込み済みの結果は自動で除外します（Ookla の結果 ID、ID がない行は「日時(分)＋下り＋上り」で判定）。何度共有しても重複しません。
- Ookla の CSV にはキャリア列がないため、外部 IP アドレスからキャリアを判定します（docomo / au(KDDI) / 楽天モバイル / SoftBank。範囲は JPNIC/APNIC の登録情報で確認済み、`CarrierGuess.kt`）。Wi-Fi は「Wi-Fi」にまとめ、回線事業者名（OCN・J:COM など）を残します。
- 住所は座標から端末の Geocoder で自動補完し、地名検索に使います。
- メニューの「CSVファイルを選んで取り込む」「表示中の履歴をCSVに書き出す」も使えます。

## 画面
- 履歴：キーワード（地名・キャリア・メモ）、キャリア・回線・期間・下り下限で絞り込み、並べ替え
- 地図：OpenStreetMap 上に下り／上り／Ping を色分けして表示。キャリア「すべて」のときはマーカーにキャリアのラベルと凡例
- 統計：キャリア別・回線別・時間帯別・よく測る場所・月ごとの推移（検索条件に連動）
- 横幅 600dp 以上（Galaxy Z Fold を開いたとき等）は一覧と地図を横並びで表示。開閉しても検索条件は保持

## ビルド
```
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
単体テスト（実データでの確認は `OOKLA_CSV` に results.csv のパスを渡したときだけ実行）:
```
./gradlew testDebugUnitTest
```
