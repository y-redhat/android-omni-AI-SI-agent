package com.example.aiagent

import com.example.aiagent.agent.LegacyTool
import com.example.aiagent.agent.Risk
import com.example.aiagent.agent.ToolRegistry
import com.example.aiagent.agent.params
import org.json.JSONArray
import org.json.JSONObject

object LegacyToolBridge {
    private data class Spec(
        val name: String,
        val description: String,
        val risk: Risk,
        val fields: List<Triple<String, String, Boolean>>
    )

    fun registerAll(execute: suspend (JSONObject, Boolean) -> String) {
        val specs = listOf(
            Spec("wait", "指定時間待つ", Risk.READ, listOf(Triple("ms", "待機時間(ミリ秒)", false))),
            Spec("read_screen", "現在の画面を読み取る", Risk.READ, listOf(Triple("target", "読み取り対象", false))),
            Spec("open_chat", "LINEで指定したトークを開く", Risk.ACT, listOf(Triple("name", "相手の表示名", true))),
            Spec("tap_text", "画面上の文字をタップする。送信ボタンには使わない", Risk.ACT, listOf(Triple("text", "タップする文字", true))),
            Spec("send_message", "LINEのメッセージを送信する", Risk.SEND, listOf(Triple("text", "送信本文", true))),
            Spec("ui_click_text", "画面上の文字で要素をタップする。スキルではid指定よりこちらを使う", Risk.ACT, listOf(Triple("text", "タップする要素の文字", true))),
            Spec("input_text", "現在の入力欄に文章を入力する。送信はしない", Risk.ACT, listOf(
                Triple("target", "入力先(通常は空)", false), Triple("value", "入力する文章", true)
            )),
            Spec("scroll", "画面をスクロールする", Risk.ACT, listOf(Triple("direction", "upまたはdown", false))),
            Spec("press_back", "戻る操作をする", Risk.ACT, emptyList()),
            Spec("press_home", "ホーム画面へ移動する", Risk.ACT, emptyList()),
            Spec("open_app", "インストール済みアプリを開く", Risk.ACT, listOf(
                Triple("app", "アプリ表示名", true), Triple("package", "パッケージ名(任意)", false)
            )),
            Spec("open_coding_space", "コーディング画面を開く", Risk.ACT, listOf(Triple("task", "実装したい内容", false))),
            Spec("sequence", "複数の既存操作を順番に実行する", Risk.DESTRUCTIVE, listOf(
                Triple("steps", "toolとargsを含むJSON配列文字列", true)
            )),
            Spec("vision_task", "許可済み画面をVision AIで操作する", Risk.DESTRUCTIVE, listOf(Triple("goal", "達成する状態", true))),
            Spec("web_search", "ウェブ検索して要点を返す", Risk.READ, listOf(Triple("query", "検索語", true), Triple("browser", "ブラウザー(任意)", false))),
            Spec("youtube_search", "YouTubeで検索する", Risk.ACT, listOf(Triple("query", "検索語", true))),
            Spec("play_video", "YouTubeの動画を再生する", Risk.ACT, listOf(Triple("query", "動画名", true))),
            Spec("open_url", "URLをブラウザーで開く", Risk.ACT, listOf(
                Triple("url", "開くURL", true), Triple("browser", "ブラウザー(任意)", false),
                Triple("package", "ブラウザーパッケージ(任意)", false)
            )),
            Spec("memo_save", "メモを保存する", Risk.ACT, listOf(Triple("content", "保存する内容", true))),
            Spec("memo_read", "保存済みメモを読む", Risk.READ, emptyList()),
            Spec("memo_delete", "該当するメモを削除する", Risk.DESTRUCTIVE, listOf(Triple("query", "削除対象の文字列", true))),
            Spec("file_operation", "許可された領域でファイル操作を行う", Risk.DESTRUCTIVE, listOf(
                Triple("action", "list/create_txt/change_ext/rename/copy/move/delete", true),
                Triple("path", "対象パス", true), Triple("value", "内容または変更先", false),
                Triple("target", "コピー/移動先", false)
            )),
            Spec("open_editor", "ファイルをエディターで開く", Risk.ACT, listOf(Triple("path", "ファイルパス", true))),
            Spec("termux", "Termuxコマンドを実行する", Risk.DESTRUCTIVE, listOf(Triple("command", "実行コマンド", true)))
        )
        specs.forEach { spec ->
            ToolRegistry.register(LegacyTool(
                name = spec.name,
                description = spec.description,
                risk = spec.risk,
                schema = params(*spec.fields.toTypedArray())
            ) { args, allowSend ->
                val request = JSONObject(args.toString()).put(
                    "tool",
                    if (spec.name == "ui_click_text") "tap_text" else spec.name
                )
                if (spec.name == "sequence") {
                    val steps = request.opt("steps")
                    if (steps is String) request.put("steps", JSONArray(steps))
                }
                execute(request, allowSend)
            })
        }
    }
}
