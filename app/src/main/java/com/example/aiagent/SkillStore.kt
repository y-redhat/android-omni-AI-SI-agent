package com.example.aiagent

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object SkillStore {
    data class Step(val tool: String, val args: JSONObject)

    data class Skill(
        val name: String,
        val description: String,
        val params: List<String>,
        val steps: List<Step>,
        var uses: Int = 0,
        var fails: Int = 0
    )

    private const val MAX_SKILLS = 100
    private const val MAX_SKILL_FILE_BYTES = 512 * 1024
    private val lock = Any()

    private fun file(ctx: Context) = File(ctx.filesDir, "skills.json")
    private fun atomicFile(ctx: Context) = AtomicFile(file(ctx))

    fun all(ctx: Context): List<Skill> = synchronized(lock) {
        val target = file(ctx)
        if (!target.exists() && !File("${target.path}.bak").exists()) return@synchronized emptyList()
        try {
            require(target.length() <= MAX_SKILL_FILE_BYTES) { "skill file exceeds size limit" }
            val array = atomicFile(ctx).openRead().bufferedReader(Charsets.UTF_8).use { reader ->
                JSONArray(reader.readText())
            }
            require(array.length() <= MAX_SKILLS) { "too many stored skills" }
            (0 until array.length()).map { index ->
                val json = array.getJSONObject(index)
                val paramsJson = json.getJSONArray("params")
                val stepsJson = json.getJSONArray("steps")
                val name = json.getString("name")
                val description = json.getString("description")
                val params = (0 until paramsJson.length()).map { paramsJson.getString(it) }
                val steps = (0 until stepsJson.length()).map { stepIndex ->
                    val step = stepsJson.getJSONObject(stepIndex)
                    Step(step.getString("tool"), JSONObject(step.getJSONObject("args").toString()))
                }
                require(isValidName(name)) { "invalid skill name" }
                require(description.isNotBlank() && description.length <= 300)
                require(params.size <= 20 && params.all(::isValidParam) && params.distinct().size == params.size)
                require(steps.isNotEmpty() && steps.size <= 12)
                Skill(name, description, params, steps, json.optInt("uses"), json.optInt("fails"))
            }
        } catch (e: Exception) {
            AppLogger.log("SkillStore: skills.json読込失敗 ${e.javaClass.simpleName}: ${e.message}")
            emptyList()
        }
    }

    fun save(ctx: Context, skill: Skill) = synchronized(lock) {
        validate(skill)
        val existing = all(ctx)
        val updated = existing.filterNot { it.name == skill.name } + skill
        require(updated.size <= MAX_SKILLS) { "スキルの登録数が上限です" }
        val json = JSONArray().apply {
            updated.forEach { item ->
                put(JSONObject()
                    .put("name", item.name)
                    .put("description", item.description)
                    .put("params", JSONArray(item.params))
                    .put("uses", item.uses.coerceAtLeast(0))
                    .put("fails", item.fails.coerceAtLeast(0))
                    .put("steps", JSONArray().apply {
                        item.steps.forEach { step ->
                            put(JSONObject().put("tool", step.tool).put("args", step.args))
                        }
                    }))
            }
        }.toString()
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_SKILL_FILE_BYTES) {
            "スキル保存データが大きすぎます"
        }

        val atomic = atomicFile(ctx)
        var stream: java.io.FileOutputStream? = null
        try {
            stream = atomic.startWrite()
            stream.write(json.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (e: Exception) {
            if (stream != null) atomic.failWrite(stream)
            AppLogger.log("SkillStore: スキル保存失敗 ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    fun promptBlock(ctx: Context, userText: String): String {
        val normalized = userText.replace(Regex("[\\s　]"), "")
        if (normalized.isBlank()) return ""
        val hits = all(ctx).filter { skill ->
            if (skill.fails >= 3 && skill.uses - skill.fails <= 0) {
                false
            } else {
                val searchable = skill.name + skill.description
                searchable.windowed(2).any { normalized.contains(it, ignoreCase = true) } ||
                    (searchable.length == 1 && normalized.contains(searchable, ignoreCase = true))
            }
        }.sortedByDescending { it.uses - it.fails }.take(5)
        if (hits.isEmpty()) return ""
        return "【登録済みスキル（run_skill で実行可）】\n" + hits.joinToString("\n") {
            "- ${it.name}(${it.params.joinToString()}): ${it.description} [成功${it.uses - it.fails}/失敗${it.fails}]"
        }
    }

    fun isValidName(name: String): Boolean =
        name.matches(Regex("^[A-Za-z0-9_]{2,40}$"))

    fun isValidParam(name: String): Boolean =
        name.matches(Regex("^[A-Za-z][A-Za-z0-9_]{0,39}$"))

    private fun validate(skill: Skill) {
        require(isValidName(skill.name)) { "スキル名は英数字とアンダースコアの2〜40文字にしてください" }
        require(skill.description.isNotBlank() && skill.description.length <= 300) {
            "説明は1〜300文字で指定してください"
        }
        require(skill.params.size <= 20 && skill.params.all(::isValidParam)) { "引数名が不正です" }
        require(skill.params.distinct().size == skill.params.size) { "引数名が重複しています" }
        require(skill.steps.isNotEmpty() && skill.steps.size <= 12) { "手順数は1〜12にしてください" }
        require(skill.steps.all { it.tool.matches(Regex("^[A-Za-z][A-Za-z0-9_]{0,63}$")) }) {
            "手順に不正なツール名があります"
        }
    }
}
