package com.example.aiagent.linealpha

object FaceMapper {
    const val AGENT_LABEL = "ポポ(自動返信エージェント):"

    private val FACE_MAP: Map<String, List<String>> = mapOf(
        "smile" to listOf(":^)", "(^ ^)", "(≧▽≦)"),
        "confused" to listOf("(T_T)", "=_=", "(-_-;)"),
        "incomprehensible" to listOf(">.<", "(+_+)", "(*_*)", "*\\0/*"),
        "dumbfounded" to listOf("(・∀・)", "( ╹▽╹ )", "(-_-;)"),
        "shy" to listOf("( ꈍᴗꈍ)", "(´ε｀ )", "(〃ﾟ3ﾟ〃)", "(｡・//ε//・｡)", "(灬º‿º灬)"),
        "self_talk" to listOf("ᕙ(° ~ ° ~)", "୧(＾ 〰 ＾)୨", "ᕙ༼◕ ᴥ ◕༽ᕗ"),
        "surprised" to listOf("(･o･;)", "(・o・)", "w(°ｏ°)w", "＼(°o°)／", "⊙.☉", "(>0<；)"),
        "happy" to listOf("♪～(´ε｀ )", "(＾3＾♪", "┏(＾0＾)┛", "(~‾▿‾)~", "(ノ^_^)ノ", "ヾ(･ω･*)ﾉ"),
        "dissatisfied" to listOf(
            "(╯°□°）╯︵ ┻━┻", "(ﾉ´･ω･)ﾉ ﾐ ┻━┻",
            "(っ˘̩╭╮˘̩)っ", "( ≧Д≦)", "(〒﹏〒)", "(个_个)", "༼;´༎ຶ ۝ ༎ຶ༽"
        ),
        "nervous" to listOf("(๑•﹏•)", "⊙﹏⊙", "(*﹏*;)", "(ꏿ﹏ꏿ;)", "(• ▽ •;)")
    )

    fun pick(faceId: String): String =
        FACE_MAP[faceId]?.random() ?: FACE_MAP["smile"]!!.random()

    fun format(faceId: String, message: String): String =
        "${pick(faceId)} $AGENT_LABEL $message"

    fun isOwnMessage(text: String?): Boolean =
        text?.contains(AGENT_LABEL) == true
}
