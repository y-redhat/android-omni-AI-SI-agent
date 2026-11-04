package com.example.aiagent.vision

import com.example.aiagent.AppLogger
import android.content.Context

object VisionSafetyGuard {

    private val DANGEROUS_SCREEN_TEXTS = listOf(
        "送金", "振込", "振り込み", "支払い", "決済", "購入", "課金",
        "アンインストール", "初期化", "フォーマット", "削除して",
        "パスワード変更", "ログアウト", "アカウント削除",
        "confirm payment", "transfer funds", "uninstall", "erase all",
    )

    private val DANGEROUS_GOAL_PATTERNS = listOf(
        Regex("(送金|振込|決済|支払)して"),
        Regex("(削除|消去|初期化|アンインストール)して"),
        Regex("(パスワード|暗証番号|PIN).*(変更|入力|送信)"),
        Regex("(アカウント|プロフィール).*(削除|消去)"),
        Regex("(クレジット|カード).*(番号|情報).*(入力|送信)"),
    )

    fun isDangerousGoal(goal: String): Boolean =
        DANGEROUS_GOAL_PATTERNS.any { it.containsMatchIn(goal) }

    fun containsDangerousScreenText(screenText: String): Boolean =
        DANGEROUS_SCREEN_TEXTS.any { screenText.contains(it, ignoreCase = true) }

    fun isBlockedPackage(ctx: Context, pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return true
        return !VisionSettings.isPackageAllowed(ctx, pkg)
    }
}