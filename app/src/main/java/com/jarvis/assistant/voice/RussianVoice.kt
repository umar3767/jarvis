package com.jarvis.assistant.voice

import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/** The same streaming transducer serves Russian keyword spotting and command recognition. */
object RussianVoice {
    const val ASR = "sherpa-onnx-streaming-zipformer-small-ru-vosk-int8-2025-08-16"
    const val TTS = "vits-piper-ru_RU-dmitri-medium"
    const val PIPER = "dmitri"
    const val SPEAKER = -1 // internal selection, Piper itself uses sid 0
    const val WAKE = "▁д жа р ви с :4.0 #0.035 @JARVIS\n▁д жа ви с :3.0 #0.05 @JARVIS\n▁д жа ве с :2.5 #0.06 @JARVIS\n"
    const val STOP = "▁сто п :4.0 #0.045 @STOP/▁от мен а :3.0 #0.045 @STOP/▁с то п :4.0 #0.045 @STOP/▁оста нов и сь :4.0 #0.045 @STOP"
    fun spotter(dir: File, keywords: File) = KeywordSpotterConfig(
        modelConfig = transducer(dir, 1), keywordsFile = keywords.absolutePath,
        maxActivePaths = 8, numTrailingBlanks = 1,
    )

    val speechFiles = setOf("encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt")
    fun speechReady(files: File) = speechFiles.all { File(files, "asr-ru/$it").length() > 0 }
    fun voiceReady(files: File) = listOf("ru_RU-dmitri-medium.onnx", "tokens.txt", "espeak-ng-data/phondata")
        .all { File(files, "piper-ru/$it").length() > 0 }

    fun transducer(dir: File, threads: Int) = OnlineModelConfig(
        transducer = OnlineTransducerModelConfig(
            encoder = File(dir, "encoder.int8.onnx").absolutePath,
            decoder = File(dir, "decoder.onnx").absolutePath,
            joiner = File(dir, "joiner.int8.onnx").absolutePath,
        ), tokens = File(dir, "tokens.txt").absolutePath, numThreads = threads,
    )

    fun piper(dir: File, threads: Int) = OfflineTtsModelConfig(
        vits = OfflineTtsVitsModelConfig(
            model = File(dir, "ru_RU-dmitri-medium.onnx").absolutePath,
            tokens = File(dir, "tokens.txt").absolutePath,
            dataDir = File(dir, "espeak-ng-data").absolutePath,
        ), numThreads = threads,
    )
}
