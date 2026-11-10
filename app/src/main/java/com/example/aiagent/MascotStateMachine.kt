package com.example.aiagent

import kotlinx.coroutines.*
import kotlin.random.Random

enum class MascotMachineState { IDLE, WALKING, SQUATTING }

class MascotStateMachine(
    private val scope: CoroutineScope,
    private val overlayService: MascotOverlayService
) {
    private var currentState = MascotMachineState.IDLE
    private var idleSubMode = 0 // 0: 呼吸, 1: 足どんどん
    private var stateJob: Job? = null

    companion object {
        // ★ 短縮パラメータ
        private const val IDLE_SWITCH_INTERVAL_MS = 15_000L   // 15秒ごとにアイドル切替
        private const val ACTION_INTERVAL_MS       = 20_000L  // 20秒ごとにアクション抽選
        private const val WALK_DURATION_MS         = 3_800L   // 歩行アニメ1周分
        private const val SQUAT_DURATION_MS        = 20_000L  // しゃがみ持続20秒
    }

    fun start() {
        currentState = MascotMachineState.IDLE
        startIdleLoop()
    }

    fun stop() {
        stateJob?.cancel()
    }

    private fun startIdleLoop() {
        stateJob?.cancel()
        stateJob = scope.launch {
            applyIdleMode()

            var elapsedIdleTime = 0L
            var elapsedActionTime = 0L

            while (isActive && currentState == MascotMachineState.IDLE) {
                delay(1_000L)

                elapsedIdleTime += 1_000L
                elapsedActionTime += 1_000L

                // --- アイドルサブモード切替 (呼吸 ⇄ webp) ---
                if (elapsedIdleTime >= IDLE_SWITCH_INTERVAL_MS) {
                    elapsedIdleTime = 0L
                    if (Random.nextInt(100) < 60) {
                        idleSubMode = 1 - idleSubMode
                        applyIdleMode()
                    }
                }

                // --- アクション抽選 (歩く or しゃがむ を50/50) ---
                if (elapsedActionTime >= ACTION_INTERVAL_MS) {
                    elapsedActionTime = 0L
                    // ★ 歩行としゃがみをランダムに選ぶ（歩行先勝ちバグを解消）
                    if (Random.nextBoolean()) {
                        transitionToWalking()
                    } else {
                        transitionToSquatting()
                    }
                    break
                }
            }
        }
    }

    private fun applyIdleMode() {
        if (idleSubMode == 0) {
            overlayService.showBreathingIdle()
        } else {
            overlayService.showSquatSequence()
        }
    }

    private fun transitionToWalking() {
        currentState = MascotMachineState.WALKING
        stateJob?.cancel()
        stateJob = scope.launch {
            overlayService.triggerWalkAction()
            delay(WALK_DURATION_MS)
            currentState = MascotMachineState.IDLE
            startIdleLoop()
        }
    }

    private fun transitionToSquatting() {
        currentState = MascotMachineState.SQUATTING
        stateJob?.cancel()
        stateJob = scope.launch {
            overlayService.showSquatSequence()
            delay(SQUAT_DURATION_MS)          // ★ 3分 → 20秒に短縮
            if (isActive) {
                currentState = MascotMachineState.IDLE
                startIdleLoop()
            }
        }
    }
}
