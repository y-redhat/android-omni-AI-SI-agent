package com.example.aiagent

import kotlinx.coroutines.*
import kotlin.random.Random

enum class MascotMachineState { IDLE, WALKING, SQUATTING }

class MascotStateMachine(
    private val scope: CoroutineScope,
    private val overlayService: MascotOverlayService
) {
    private var currentState = MascotMachineState.IDLE
    private var stateJob: Job? = null

    companion object {
        private const val ACTION_INTERVAL_MS       = 20_000L
        private const val WALK_DURATION_MS         = 3_800L
        private const val SQUAT_DURATION_MS        = 20_000L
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

            var elapsedActionTime = 0L

            while (isActive && currentState == MascotMachineState.IDLE) {
                delay(1_000L)

                elapsedActionTime += 1_000L

                if (elapsedActionTime >= ACTION_INTERVAL_MS) {
                    elapsedActionTime = 0L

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
        overlayService.showSquatSequence()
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
            delay(SQUAT_DURATION_MS)
            if (isActive) {
                currentState = MascotMachineState.IDLE
                startIdleLoop()
            }
        }
    }
}
