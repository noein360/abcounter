# abcounter

腹筋ローラー・腕立て・スクワットの回数を、スマホの加速度センサーで数えてバイブで知らせる Web アプリ。

- スマホを太ももの前ポケットに入れて使う。太ももの傾きの変化で、伸びて戻ったら1回と数える
- 曜日ごとに種目を決めておくと「今日は◯◯の日」と出る。回数・休み・判定の角度・記録は種目ごと
- 1回ごとに短いバイブ、目標回数で長いバイブ。セット間の休みもタイマーで知らせる
- 記録はスマホの中（localStorage）にだけ保存する
- 依存パッケージなし。HTML 1枚で動く。センサーを使うので https で開く必要がある

## うまく動かないとき

- バイブが鳴らない：Android の設定で「タッチフィードバック」のバイブを有効にする（これがオフだと、ブラウザのバイブも鳴らなかった）

## Android アプリ（android/）

Web アプリの画面をそのまま WebView で使い、Android でしかできないことを足したもの。

- ホーム画面のウィジェット（今週の達成・連続の週・今日やったか）
- 毎日20時の通知。その日もうやっていた日と、休息の日は鳴らさない
- 終わるたびに、ヘルスコネクト経由で Google Health に筋トレの記録を残す（連携を許可したとき）
- バイブと画面の点灯はアプリ側で行う

ビルド（JDK 21 と Android SDK を `C:\Users\noein\Android` に置いている）：

```
cd android
set JAVA_HOME=C:\Users\noein\Android\jdk
set ANDROID_HOME=C:\Users\noein\Android\sdk
C:\Users\noein\Android\gradle-9.9.4\bin\gradle assembleDebug
```

ビルドのたびに、リポジトリ直下の index.html がアプリの中にコピーされる。
デバッグ用の署名鍵（`%USERPROFILE%\.android\debug.keystore`）が変わると上書き更新できなくなるので、消さない。
