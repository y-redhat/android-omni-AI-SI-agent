package com.example.aiagent

object PiiMasker {

    private data class Rule(val re: Regex, val tag: String, val validate: ((String) -> Boolean)? = null)

    private val RULES = listOf(
        Rule(Regex("""[a-zA-Z0-9._%+\-]+@[a-zA-Z0-9.\-]+\.[a-zA-Z]{2,}"""), "<EMAIL>"),
        Rule(Regex("""(?<!\d)(?:\+?81[ .\-]?|0)(?:\d[ .\-]?){9,10}\d(?!\d)"""), "<PHONE>"),
        Rule(Regex("""(?<!\d)0\d{1,4}-\d{1,4}-\d{3,4}(?!\d)"""), "<PHONE>"),
        Rule(Regex("""(?<!\d)(?:\d[ \-]?){13,19}(?!\d)"""), "<CARD>") { digits ->
            val d = digits.filter(Char::isDigit); d.length in 13..19 && passesLuhn(d)
        },
        Rule(Regex("""(?i)(?:card\s*(?:number|no)?|カード番号)\s*[:：=]?\s*(\d{4}[\s\-]?\d{4}[\s\-]?\d{4}[\s\-]?\d{4})"""), "<CARD>"),
        Rule(Regex("""(?<!\d)(?:\d{4}[ \-]?){3}\d{4}(?!\d)"""), "<MYNUMBER>"),
        Rule(Regex("""(?i)(?:マイナンバー|個人番号|mynumber)\s*[:：=]?\s*\d{4}[\s\-]?\d{4}[\s\-]?\d{4}"""), "<MYNUMBER>"),
        Rule(Regex("""〒?\s?\d{3}[\-]\d{4}"""), "<ZIP>"),
        Rule(Regex("""(?i)(?:免許証|運転免許)\s*(?:番号)?\s*[:：=]?\s*\d{12}"""), "<LICENSE>"),
        Rule(Regex("""(?i)(?:passport|パスポート)\s*(?:番号|number)?\s*[:：=]?\s*[A-Z]{1,2}\d{7,8}"""), "<PASSPORT>"),
        Rule(Regex("""(?i)(?:password|passwd|passcode|パスワード|暗証番号)\s*(?:is|は|[:：=])\s*["']?([^\s,;，；"'`]{3,})"""), "<PASSWORD>"),
        Rule(Regex("""(?i)(?:認証コード|確認コード|ワンタイム(?:パスワード)?|security code|verification code|one[\- ]time password|\bOTP\b)\s*(?:(?:is|は|[:：=])\s*)?(\d{4,8})"""), "<OTP>"),
        Rule(Regex("""(?i)(?:api[_ \-]?key|access[_ \-]?token|refresh[_ \-]?token|bearer|secret[_ \-]?key)\s*(?:は|[:：=])\s*["']?([A-Za-z0-9._~+/=\-]{8,})"""), "<TOKEN>"),
        Rule(Regex("""(?i)-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----[\s\S]*?-----END (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----"""), "<PRIVATE_KEY>"),
        Rule(Regex("""(?i)(?:recovery\s*phrase|seed\s*phrase|シードフレーズ|リカバリーフレーズ|復元フレーズ|ニーモニック)"""), "<SEED_PHRASE>"),
        Rule(Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b"""), "<IP>"),
        Rule(Regex("""(?i)Bearer\s+[A-Za-z0-9._\-]{10,}"""), "Bearer <TOKEN>"),
        Rule(Regex("""([?&](?:token|api_key|access_token|key|auth)=)[^\s&]+""", RegexOption.IGNORE_CASE), "$1<REDACTED>"),
        Rule(Regex("""(?:北海道|東京都|(?:京都|大阪)府|.{2,3}県)(?:.{1,10}?市.{1,10}?区?|.{1,10}?郡.{1,10}?町|.{1,10}?村)(?:.{1,20}?[0-9０-９]{1,4}[丁番地号\-]{0,4}\d*)?(?:.{1,30}?(?:マンション|アパート|ハイツ|コーポ|ビル|荘|棟)\S*)?"""), "<ADDRESS>"),
        Rule(Regex("""(?<=^|[\s、。])[一-龠ぁ-んァ-ヶ]{1,8}(?:さん|様|氏)(?=[、。\s]|$|の|に|へ|から|と)"""), "<NAME>"),
        Rule(Regex("""(?i)(?:生年月日|birthday|DOB)\s*(?:は|[:：=])?\s*\d{4}[年\-/\.]\d{1,2}[月\-/\.]\d{1,2}日?"""), "<DOB>"),
        Rule(Regex("""(?i)(?:銀行|口座|account)\s*(?:番号|number)?\s*[:：=]?\s*\d{7,9}"""), "<BANK_ACCOUNT>"),
        Rule(Regex("""\b[A-Za-z0-9]{32,}\b"""), "<LONG_TOKEN>")
    )

    fun mask(input: String): String {
        if (input.isBlank()) return input
        var out = input
        RULES.forEach { rule ->
            out = rule.re.replace(out) { m ->
                val full = m.value
                val valid = rule.validate?.invoke(full) ?: true
                if (valid) rule.tag else full
            }
        }
        return out
    }

    fun unmask(input: String): String = input

    private fun passesLuhn(digits: String): Boolean {
        var sum = 0; var double = false
        for (ch in digits.reversed()) {
            var n = ch.digitToInt()
            if (double) { n *= 2; if (n > 9) n -= 9 }
            sum += n; double = !double
        }
        return sum % 10 == 0
    }
}
