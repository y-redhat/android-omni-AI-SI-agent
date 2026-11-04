# Jev-Style ローカル決定エンジン導入 — 検証報告

## 1. ビルド
- `./gradlew :app:assembleDebug --offline` → BUILD SUCCESSFUL
- Kotlin / CMake(native-lib.cpp) ともにコンパイル成功

## 2. URL 確認（curl）
| ファイル | HTTP | content-length |
|---|---|---|
| Jev-Style-0.8B-Decision-v3-Q4_K_M.gguf | 200 OK | 529,296,864 (~504MB) |
| Jev-Style-2B-Decision-v4-Q4_K_M.gguf | 200 OK | 1,274,396,128 (~1.2GB) |
| readout_config.json (0.8B/2B) | 200 OK | 取得済み |

URL は有効。DL 時の `.tmp → renameTo` 破損防止も実装済み。

## 3. readout_config.json の実構造
HF 上の実ファイルは `macjev-readout-v1/v2` 形式で、指示書の想定 (`choices` / `token_ids` / `label_token_map`) とは異なる。

- キー: `slot_tokens` → `yes.id` / `no.id` / `verdict_slot.id` / `letters`
- 温度: `temperatures.global` (0.8B) / `temperatures.by_qtype.choice` (2B)
- ラベル文字列（雑談 等）は config に存在しない（モデルは yes/no 判定で readout）

### 対応
`ReadoutConfig` を `yesTokenId / noTokenId / verdictTokenId / temperature` としてパース。
`JevDecisionEngine.inferOne` は各候補行動ごとに
`score = logit[yes] - logit[no]` を計算し softmax で確率化。
ラベルマッピングは `JevResult.toLayaDecision()` で日本語ラベル → `LayaRouter.Action` に変換。
`cfg.choiceTokenIds` は使わないため、全解決失敗による `conf=0.0` は発生しない。

## 4. Worker 完了後の再初期化
`JevModelDownloadWorker.doWork()` 末尾で
```kotlin
if (f08.exists() && r08.exists()) {
    JevDecisionEngine.initialize(applicationContext)
}
```
を実装済み。`ExistingWorkPolicy.KEEP` で二重 enqueue も防止。
初回 DL 完了後に `isReady` が true になる。

## 5. 追加で実施した改善
- `JevDecisionEngine.initialize` に `if (ready) return true` を追加（二重ロードによるネイティブメモリ二重確保を防止）
- `decideWithShuffle` のデフォルト `runs` を `3 → 1` に変更（Jev は決定論的分類器のため、レイテンシ削減 + `lastConfidence` 不整合の構造的解消）
- プロンプトは `State: ... Candidate action: ...` を 1 回だけ組み立て、重複埋め込みなし

## 6. 実機未検証項目（要確認）
- `Jev: logits.size=151936` が出るか（JNI `llama_get_logits_ith(ctx,-1)` の戻り値）
- `Jev: label=... conf=0.78` のように conf が 0.0 以外になるか
- `Laya判定: action=... conf=...` に反映されるか
- 低スペック端末での 2B ロード OOM の有無（2B はオプション扱い、失敗時は 0.8B 単独で継続）

## 7. 既知の注意点
- 2B モデルは 1.2GB。RAM 4GB 級端末では OOM killer にやられる可能性あり。必要なら `JevDecisionEngine` の 2B ロードをフラグで無効化して 0.8B 単独運用を推奨
- `llama_get_logits_ith(ctx, -1)` の挙動は llama.cpp バージョン依存。null 返却時は `llama_get_logits` にフォールバック済み
- `NativeBridge`（旧 LLM）と Jev は別 native handle を持つため、同時ロード時のメモリには注意
" path="G:\androidllm\JEV_IMPLEMENTATION_REPORT.md">
