package com.example.aiagent

import com.example.aiagent.SkillStore.Skill
import com.example.aiagent.agent.Risk
import com.example.aiagent.agent.Tool
import com.example.aiagent.agent.ToolEnv
import com.example.aiagent.agent.ToolRegistry
import com.example.aiagent.agent.ToolResult
import com.example.aiagent.agent.params
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

object SkillTools {
    private const val MAX_STEPS = 12
    private val placeholder = Regex("\\{\\{([A-Za-z][A-Za-z0-9_]*)\\}\\}")
    private val skillAllowed = setOf(
        "open_app", "open_chat", "read_screen", "ui_click_text", "input_text", "scroll",
        "press_back", "press_home", "wait", "open_url", "youtube_search", "line_context", "translate"
    )

    fun registerAll() {
        ToolRegistry.register(object : Tool {
            override val name = "ask_user"
            override val description = "不足している情報や判断をユーザーに質問する"
            override val risk = Risk.READ
            override val schema = params(Triple("question", "ユーザーに聞く質問", true))

            override suspend fun run(args: JSONObject, env: ToolEnv): ToolResult {
                val question = args.optString("question").trim()
                if (question.isBlank()) return ToolResult.fail("質問が空です")
                val answer = env.ask(question)
                    ?: return ToolResult.fail("ユーザー入力がキャンセルまたはタイムアウトしました")
                return ToolResult.ok("ユーザー回答: $answer")
            }
        })

        ToolRegistry.register(object : Tool {
            override val name = "create_skill"
            override val description =
                "成功した操作手順を確認後に再利用スキルとして登録する。stepsはJSON配列文字列で、引数値に{{param}}を使える"
            override val schema = params(
                Triple("name", "スキル名(英数字とアンダースコア)", true),
                Triple("description", "何をするか", true),
                Triple("params", "引数名のカンマ区切り(なければ空)", false),
                Triple("steps", "手順のJSON配列文字列", true)
            )

            override suspend fun run(args: JSONObject, env: ToolEnv): ToolResult {
                val parsedSteps = try {
                    val array = JSONArray(args.getString("steps"))
                    if (array.length() !in 1..MAX_STEPS) {
                        return ToolResult.fail("手順数は1〜${MAX_STEPS}にしてください")
                    }
                    (0 until array.length()).map { index ->
                        val step = array.getJSONObject(index)
                        SkillStore.Step(
                            step.getString("tool"),
                            JSONObject(step.optJSONObject("args")?.toString() ?: "{}")
                        )
                    }
                } catch (e: Exception) {
                    return ToolResult.fail("stepsのJSONが不正: ${e.message}")
                }

                val params = args.optString("params").split(",")
                    .map(String::trim).filter(String::isNotBlank)
                val skill = SkillStore.Skill(
                    args.optString("name"),
                    args.optString("description"),
                    params,
                    parsedSteps
                )
                val validation = validateSteps(skill)
                if (validation != null) return ToolResult.fail(validation)
                val steps = skill.steps.mapIndexed { index, step ->
                    "${index + 1}. ${step.tool} ${step.args}"
                }.joinToString("\n").take(1500)
                val prompt = "スキル「${skill.name}」を登録します。\n${skill.description}\n登録する手順:\n$steps"
                if (!env.confirm(prompt)) return ToolResult.fail("ユーザーが登録を拒否しました")
                return try {
                    SkillStore.save(env.context, skill)
                    ToolResult.ok("スキル「${skill.name}」を登録しました")
                } catch (e: Exception) {
                    ToolResult.fail("スキルの保存に失敗しました: ${e.message}")
                }
            }
        })

        ToolRegistry.register(object : Tool {
            override val name = "run_skill"
            override val description =
                "登録済みスキルを実行する。argsは引数名と値のJSON文字列。失敗時はステップ番号を返す"
            override val schema = params(
                Triple("name", "実行するスキル名", true),
                Triple("args", "引数のJSON文字列(任意)", false)
            )

            override suspend fun run(args: JSONObject, env: ToolEnv): ToolResult {
                val skill = SkillStore.all(env.context).firstOrNull { it.name == args.optString("name") }
                    ?: return ToolResult.fail("登録済みスキルが見つかりません")
                val values = try {
                    JSONObject(args.optString("args").ifBlank { "{}" })
                } catch (e: Exception) {
                    return ToolResult.fail("argsのJSONが不正: ${e.message}")
                }
                val missing = skill.params.filter { !values.has(it) || values.isNull(it) || values.optString(it).isBlank() }
                if (missing.isNotEmpty()) return ToolResult.fail("引数不足: ${missing.joinToString()}")
                val unexpected = values.keys().asSequence().filterNot(skill.params::contains).toList()
                if (unexpected.isNotEmpty()) return ToolResult.fail("未定義の引数: ${unexpected.joinToString()}")

                val validation = validateSteps(skill)
                if (validation != null) return ToolResult.fail("保存済みスキルが実行できません: $validation")

                val log = StringBuilder()
                for ((index, step) in skill.steps.withIndex()) {
                    val tool = ToolRegistry.get(step.tool)
                        ?: return recordFailure(env, skill, index, "ツール「${step.tool}」が登録されていません", log)
                    if (tool.risk == Risk.SEND || tool.risk == Risk.DESTRUCTIVE) {
                        return recordFailure(env, skill, index, "禁止されたリスクのツールです", log)
                    }
                    val stepArgs = try {
                        substitute(step.args, skill.params, values)
                    } catch (e: IllegalArgumentException) {
                        return recordFailure(env, skill, index, e.message ?: "引数置換に失敗しました", log)
                    }
                    val missingStepArgs = tool.schema.optJSONArray("required")?.let { required ->
                        (0 until required.length()).map { required.getString(it) }
                            .filter { stepArgs.optString(it).isBlank() }
                    }.orEmpty()
                    if (missingStepArgs.isNotEmpty()) {
                        return recordFailure(
                            env, skill, index,
                            "ツール引数が不足しています: ${missingStepArgs.joinToString()}", log
                        )
                    }

                    val result = try {
                        tool.run(stepArgs, env)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ToolResult.fail("実行例外 ${e.javaClass.simpleName}: ${e.message}")
                    }
                    log.appendLine("${index + 1}. ${step.tool}: ${result.forLlm().take(250)}")
                    if (!result.ok) {
                        return recordFailure(env, skill, index, result.error ?: "ツールが失敗しました", log)
                    }
                    if (index < skill.steps.lastIndex) delay(300)
                }
                skill.uses++
                return try {
                    SkillStore.save(env.context, skill)
                    ToolResult.ok(log.toString().trim())
                } catch (e: Exception) {
                    ToolResult.fail("スキル実行は完了しましたが使用回数を保存できません: ${e.message}")
                }
            }
        })
    }

    private fun validateSteps(skill: Skill): String? {
        if (!SkillStore.isValidName(skill.name)) return "スキル名が不正です"
        if (skill.description.isBlank() || skill.description.length > 300) return "説明は1〜300文字です"
        if (skill.params.size > 20 || skill.params.any { !SkillStore.isValidParam(it) } ||
            skill.params.distinct().size != skill.params.size) return "引数名が不正または重複しています"
        if (skill.steps.isEmpty() || skill.steps.size > MAX_STEPS) return "手順数は1〜${MAX_STEPS}です"
        for (step in skill.steps) {
            if (step.tool == "ui_click") {
                return "ui_click(id)はスキルに保存できません。ui_click_text(text)を使ってください"
            }
            if (step.tool !in skillAllowed) {
                return "${step.tool} はスキルに使えません。許可: ${skillAllowed.joinToString()}"
            }
            val tool = ToolRegistry.get(step.tool) ?: return "未知のツール ${step.tool}"
            if (tool.risk == Risk.SEND || tool.risk == Risk.DESTRUCTIVE) {
                return "${step.tool} はスキルに含められません(送信/破壊的)"
            }
            if (step.tool == "create_skill" || step.tool == "run_skill") return "入れ子スキルは使えません"
            val names = placeholder.findAll(step.args.toString()).map { it.groupValues[1] }.toSet()
            val unknown = names - skill.params.toSet()
            if (unknown.isNotEmpty()) return "未定義のプレースホルダー: ${unknown.joinToString()}"
        }
        return null
    }

    private fun substitute(source: JSONObject, params: List<String>, values: JSONObject): JSONObject {
        val known = params.toSet()
        fun replace(value: String): String = placeholder.replace(value) { match ->
            val key = match.groupValues[1]
            require(key in known) { "未定義のプレースホルダー: $key" }
            require(values.has(key) && !values.isNull(key)) { "引数「$key」がありません" }
            values.optString(key)
        }.also { expanded ->
            require(!placeholder.containsMatchIn(expanded)) { "置換後にも未解決のプレースホルダーがあります" }
        }

        fun transform(value: Any?): Any? = when (value) {
            is String -> replace(value)
            is JSONObject -> JSONObject().apply {
                value.keys().forEach { key -> put(key, transform(value.opt(key))) }
            }
            is JSONArray -> JSONArray().apply {
                for (index in 0 until value.length()) put(transform(value.opt(index)))
            }
            JSONObject.NULL, null -> JSONObject.NULL
            else -> value
        }

        return transform(JSONObject(source.toString())) as JSONObject
    }

    private fun recordFailure(
        env: ToolEnv,
        skill: SkillStore.Skill,
        index: Int,
        reason: String,
        log: StringBuilder
    ): ToolResult {
        skill.uses++
        skill.fails++
        return try {
            SkillStore.save(env.context, skill)
            ToolResult.fail(
                "ステップ${index + 1}で失敗: $reason\n$log",
                "手順を修正して create_skill で同名上書きするか、手動で続行してください"
            )
        } catch (e: Exception) {
            ToolResult.fail("ステップ${index + 1}で失敗: $reason。失敗回数の保存にも失敗: ${e.message}\n$log")
        }
    }
}
