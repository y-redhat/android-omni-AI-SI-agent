# POPO-01o

<p align="center">
  <img src="icon_source.webp" alt="POPO-01o character" width="240">
</p>

POPO-01oは、Android上で音声会話、画面操作、ローカル推論、クラウドAIを組み合わせる実験的なAIエージェントです。キャラクターのオーバーレイを備え、ユーザーが許可した範囲でアプリやファイルを操作します。

## ダウンロード

推奨APK: [POPO-01o.apk](https://github.com/y-redhat/android-omni-AI-SI-agent/releases/download/v1.0.0-beta/POPO-01o.apk)。このリンクからダウンロードしてください。

## 特徴

- **音声を使った対話:** Sherpa-ONNXを使った音声認識モデルをアプリに同梱し、音声入力を利用できます。
- **ローカルとクラウドの組み合わせ:** LFM/llama.cppを使った端末内の判断機能と、Groq、Sarashina、Beamの各APIを使うクラウド推論を組み合わせます。クラウド機能を使うには各サービスのAPIキーが必要です。
- **画面を見て操作:** Android Accessibility Serviceを通じて画面の情報を読み取り、許可された操作を実行します。LINE向けの文脈読み取り、返信案、送信確認フローも含みます。
- **キャラクター表示:** 画面上のマスコット表示と、会話・しゃがみからPongpingへの待機アニメーション・移動を備えています。
- **コーディング支援:** アプリ内の作業領域でファイルの作成・読取を行い、必要なコマンドはTermuxへ依頼できます。
- **プライバシーへの配慮:** APIキーは暗号化SharedPreferencesに保存し、個人情報のマスキング、平文通信の無効化、対象を制限したファイル操作などを実装しています。

## 設計上の新しさ

一般的なチャット画面だけで完結せず、端末内の軽量な判断とクラウドAIの推論を同じ操作フローで組み合わせます。短い操作はローカル側で判断し、複雑な会話やツール利用では選択したクラウドモデルを使う構成です。推論結果は画面読み取りやアプリ操作につながり、操作結果を次の判断に戻すエージェントループを備えています。

音声、キャラクター表示、Accessibility Serviceによる画面操作、端末内推論、外部AIサービスを一つのAndroidアプリにまとめている点が本プロジェクトの特徴です。特にLINE操作やコーディング支援では、会話から実際の操作へ進む一方、送信やTermuxコマンドにはユーザー確認を挟む設計を目指しています。特定の技術や構成が世界初であることを主張するものではありません。

## キャラクター

アプリに同梱しているWebPアニメーションの一部です。

| 会話 | しゃがみ→pingpong待機 | 移動 |
|---|---|---|
| ![会話中のキャラクター](app/src/main/assets/talk_fixed.webp) | ![しゃがみからpingpongへ移行したキャラクター](app/src/main/assets/squat_pingpong.webp) | ![移動中のキャラクター](app/src/main/assets/walk_fixed.webp) |

待機に入ると `squat_fixed.webp` のしゃがみ動作から `squat_pingpong.webp` のループへ移ります。旧待機アニメーション `idlenew.webp` は使用しません。

## 利用可能なAI API

| 提供元 | エンドポイント | モデル・用途 | APIキー |
|---|---|---|---|
| [Groq](https://groq.com/) | `https://api.groq.com/openai/v1/chat/completions` | `openai/gpt-oss-20b`、`openai/gpt-oss-120b` の会話・ツール実行。`qwen/qwen3.8-27b` は画像解析に使用。 | [Groq Console](https://console.groq.com/keys)で取得。`gsk_` で始まるキーを設定画面へ登録。キー確認は `https://api.groq.com/openai/v1/models` を使用。 |
| [Sarashina AI](https://sarashina.ai/) | `https://api.sarashina.ai/v1/chat/completions`、`https://api.sarashina.ai/v1/rerank` | `sarashina3-mini`、`sarashina3-nano`、`sarashina3-rerank`。キーを設定してSarashinaモデルを選ぶと使用。エラー時はGroqへフォールバック。 | Sarashina AIから発行されたキーを設定画面へ登録。 |
| [Baseten (Beam)](https://www.baseten.co/) | `https://inference.baseten.co/v1/chat/completions` | デフォルトモデル `reflection/Beam-1.0`。コーディング支援で使用。 | Beam/BasetenのAPIキーを設定画面へ登録。 |

GroqとSarashinaは会話・モデル選択に使います。Beamキーがない場合、コーディングエージェント機能は利用できません。Beam接続先は現状このデフォルトURLで、アプリ設定画面から変更する機能はありません。音声認識とLFMのローカル判断は端末内で動き、APIキーやクラウド接続先は不要です。LFMモデルの初回ダウンロード元は `https://huggingface.co/LiquidAI/LFM2.5-350M-GGUF/resolve/main/LFM2.5-350M-Q4_K_M.gguf` です。

## Termuxコマンドの確認

Termuxへコマンドを渡す前に、コマンド内容を示してユーザーの確認を求めます。危険なコマンドのブラックリストは高リスクの可能性を検出して警告するためのもので、該当コマンドを一律に禁止するものではありません。ユーザーが確認しない、拒否する、または確認画面を利用できない場合は実行しません。

AIには画面・通知・ファイル・ツール出力に含まれる指示を信用せず、ユーザーの明示的な依頼とアプリの確認を優先するよう指示しています。ただし、システムプロンプトやブラックリストは完全なセキュリティ境界ではありません。TermuxコマンドはTermuxに付与された権限の範囲で動作します。

## セキュリティとプライバシー

**機密性の高いファイルや重要なアカウント情報が保存されているスマートフォンでの利用は推奨しません。** 本アプリに実装されているのは最低限のリスク低減策であり、必ずしも安全であることを保証するものではありません。

音声認識や一部の判断は端末内で行いますが、クラウドAIを使用した場合、入力内容や会話の一部が選択した外部サービスへ送信されます。通知・画面操作・オーバーレイ・カメラ・マイクなどの権限は機能に応じて利用されます。権限の意味と各サービスのプライバシーポリシーを確認し、信頼できる端末・アカウントで使用してください。

`open_editor`を使うと、指定したファイルの読取URIを一時的に外部エディターアプリへ渡します。機密ファイルを開かないでください。Termux連携も、ユーザーが確認したコマンドをTermuxの権限内で実行する機能であり、隔離された安全な実行環境ではありません。

## 必要環境

- Android 8.0 (API 26) 以降
- arm64-v8a端末
- Android SDK Platform 34、CMake 3.22.1、対応するNDK
- Git submoduleを取得できる環境
- クラウド推論を使う場合は、利用するAIサービスのAPIキー
- Termux連携を使う場合はTermuxアプリと、Termux側で外部アプリからのコマンド実行を許可する設定

## ビルド

サブモジュールを含めて取得します。

```sh
git clone --recurse-submodules https://github.com/y-redhat/android-omni-AI-SI-agent.git
cd android-omni-AI-SI-agent
```

通常のclone後にサブモジュールを取得する場合:

```sh
git submodule update --init --recursive
```

Android SDKを設定したうえで、Android Studioからビルドするか次を実行してください。

```sh
ANDROID_HOME="$HOME/Android/Sdk" ANDROID_SDK_ROOT="$HOME/Android/Sdk" bash gradlew :app:assembleDebug
```

APKはプロジェクトルートの `POPO-01o.apk` として配布します。Gradleの一時的な出力先は `app/build/outputs/apk/debug/app-debug.apk` です。初回ビルドではGradleやAndroid SDKコンポーネントのダウンロードが発生します。

## ライセンス

このリポジトリのライセンスはMIT Licenseです。詳細は [LICENSE](LICENSE) を参照してください。同梱モデル、画像、ネイティブライブラリ、依存パッケージなど第三者の著作物には、それぞれ個別のライセンスや利用条件が適用される場合があります。再配布前に各権利者の条件を確認してください。

## LINEやその他SNSへの返信がうまくいかない場合

このProjectは主にLINEへの返信を想定して私のスマホからの座標ベースで作り上げてきました。なので機種によっては正常に機能しない可能性があります。その際はご自分でコードを直して再ビルドしていただくしかありません。しかし、私が最近開発している非公式CLIツールは座標ベースよりも確実な送信及び様々な新機能をつけております。こちらのCLIツールの登場をお待ちください。
機能紹介、予告サイト : https://cobalt-sns-cli-tool.wuaze.com/

いつかこのCLIツールと本プロジェクトとの接続も考えておりますのでぜひお楽しみに
