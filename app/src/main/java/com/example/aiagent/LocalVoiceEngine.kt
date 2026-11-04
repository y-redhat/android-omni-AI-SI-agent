package com.example.aiagent

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.log10
import kotlin.math.sqrt

class LocalVoiceEngine(
    private val context: Context,
    private val onText: (String) -> Unit
) {

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val CHUNK_SAMPLES = 1600
        private const val MIN_RMS_DBFS = -38.0f

        private const val ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
        private const val DECODER = "decoder-epoch-99-avg-1.int8.onnx"
        private const val JOINER  = "joiner-epoch-99-avg-1.int8.onnx"
        private const val TOKENS  = "tokens.txt"
        private const val VAD     = "silero_vad.onnx"
    }

    private val modelDir: File get() = ModelSetupManager.sttDir(context)

    private var recognizer: OfflineRecognizer? = null
    private var vad: Vad? = null

    private var audioRecord: AudioRecord? = null
    private var isRunning = false
    private var recordingJob: Job? = null

    /** TTS発話中は true になり、マイク入力を VAD に渡さない */
    @Volatile var isPausedForTts: Boolean = false

    val isReady: Boolean get() = recognizer != null && vad != null

    private fun initModelsIfPossible() {
        val enc = File(modelDir, ENCODER)
        val dec = File(modelDir, DECODER)
        val joi = File(modelDir, JOINER)
        val tok = File(modelDir, TOKENS)
        val vf  = File(modelDir, VAD)

        AppLogger.log(
            "STT確認: enc=${enc.exists()}/${enc.length()} " +
                    "dec=${dec.exists()}/${dec.length()} " +
                    "joi=${joi.exists()}/${joi.length()} " +
                    "tok=${tok.exists()} vad=${vf.exists()}"
        )

        if (!enc.exists() || !dec.exists() || !joi.exists() || !tok.exists() || !vf.exists()) {
            AppLogger.log("LocalVoiceEngine: モデル不足")
            return
        }

        try {
            initModels()
            AppLogger.log("LocalVoiceEngine: 初期化成功（Zipformer-ja int8）")
        } catch (e: Throwable) {
            // ★ UnsatisfiedLinkError等の Error 系を確実に捕まえる
            AppLogger.log("LocalVoiceEngine初期化例外: ${e.stackTraceToString().take(500)}")
        }
    }

    fun reload() {
        release()
        initModelsIfPossible()
    }

    private fun initModels() {
        if (recognizer != null && vad != null) return

        AppLogger.log("initModels: OfflineRecognizer作成開始")
        try {
            val modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = File(modelDir, ENCODER).absolutePath,
                    decoder = File(modelDir, DECODER).absolutePath,
                    joiner  = File(modelDir, JOINER).absolutePath
                ),
                tokens = File(modelDir, TOKENS).absolutePath,
                numThreads = 2,
                provider = "cpu"
            )

            recognizer = OfflineRecognizer(
                null,
                OfflineRecognizerConfig(
                    modelConfig = modelConfig,
                    decodingMethod = "greedy_search"
                )
            )
            AppLogger.log("initModels: OfflineRecognizer OK")
        } catch (e: Throwable) {
            AppLogger.log("OfflineRecognizer失敗: ${e.stackTraceToString().take(500)}")
            throw e
        }

        AppLogger.log("initModels: VAD作成開始")
        try {
            vad = createVad()
            AppLogger.log("initModels: VAD OK")
        } catch (e: Throwable) {
            AppLogger.log("VAD失敗: ${e.stackTraceToString().take(500)}")
            throw e
        }
    }

    private fun createVad(): Vad {
        return Vad(
            null,
            VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = File(modelDir, VAD).absolutePath,
                    threshold = 0.5f,
                    minSilenceDuration = 0.8f,
                    minSpeechDuration = 0.25f,
                    windowSize = 512,
                    maxSpeechDuration = 8.0f
                ),
                sampleRate = SAMPLE_RATE,
                numThreads = 1,
                provider = "cpu"
            )
        )
    }

    /** TTS終了直後にVAD内部バッファを破棄（残留音声の誤検知防止） */
    @Synchronized
    fun resetVad() {
        try {
            vad?.release()
            vad = createVad()
            AppLogger.log("VADリセット完了")
        } catch (e: Throwable) {
            AppLogger.log("VADリセット失敗: ${e.stackTraceToString().take(300)}")
        }
    }

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope) {
        if (isRunning) return
        if (!isReady) {
            initModelsIfPossible()
            if (!isReady) {
                AppLogger.log("LocalVoiceEngine: 開始不可（モデル未ロード）")
                return
            }
        }

        isRunning = true
        recordingJob = scope.launch(Dispatchers.IO) {
            // ★ ループ全体を Throwable で保護
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val bufSize = minBuf.coerceAtLeast(CHUNK_SAMPLES * 2)

                try {
                    audioRecord = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )
                    audioRecord?.startRecording()
                    AppLogger.log("LocalVoiceEngine: 録音開始")
                } catch (e: Throwable) {
                    AppLogger.log("録音開始例外: ${e.stackTraceToString().take(400)}")
                    isRunning = false
                    return@launch
                }

                val pcm = ShortArray(CHUNK_SAMPLES)
                while (isRunning && isActive) {
                    val read = audioRecord?.read(pcm, 0, CHUNK_SAMPLES) ?: 0
                    if (read <= 0) continue

                    if (isPausedForTts) continue

                    val samples = FloatArray(read) { pcm[it] / 32768.0f }
                    vad?.acceptWaveform(samples)

                    while (vad?.empty() == false) {
                        val seg = vad?.front() ?: break
                        vad?.pop()

                        if (isPausedForTts) continue

                        val rms = rmsDbfs(seg.samples)
                        if (rms < MIN_RMS_DBFS) {
                            AppLogger.log("小音量破棄: RMS=${"%.1f".format(rms)}dBFS")
                            continue
                        }
                        AppLogger.log("発話検出: RMS=${"%.1f".format(rms)}dBFS → デコード")
                        recognize(seg.samples)
                    }
                }
            } catch (e: Throwable) {
                AppLogger.log("録音ループ例外: ${e.stackTraceToString().take(500)}")
                isRunning = false
            }
        }
    }

    private fun recognize(samples: FloatArray) {
        val stream = recognizer?.createStream() ?: return
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer?.decode(stream)
            val text = recognizer?.getResult(stream)?.text?.trim().orEmpty()
            if (text.isNotBlank()) {
                AppLogger.log("STT結果: 「$text」")
                onText(text)
            } else {
                AppLogger.log("STT結果: (空)")
            }
        } catch (e: Throwable) {
            AppLogger.log("デコード例外: ${e.stackTraceToString().take(300)}")
        } finally {
            try { stream.release() } catch (_: Throwable) {}
        }
    }

    private fun rmsDbfs(s: FloatArray): Float {
        if (s.isEmpty()) return -100f
        var sum = 0.0
        for (x in s) sum += x.toDouble() * x
        val rms = sqrt(sum / s.size)
        return (20.0 * log10(rms.coerceAtLeast(1e-9))).toFloat()
    }

    fun stop() {
        isRunning = false
        recordingJob?.cancel(); recordingJob = null
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
        AppLogger.log("LocalVoiceEngine: 録音停止")
    }

    fun release() {
        stop()
        try { recognizer?.release() } catch (_: Throwable) {}
        try { vad?.release() } catch (_: Throwable) {}
        recognizer = null
        vad = null
        AppLogger.log("LocalVoiceEngine: リソース解放")
    }
}