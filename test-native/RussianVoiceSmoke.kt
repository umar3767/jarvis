import com.jarvis.assistant.voice.RussianVoice
import com.jarvis.assistant.voice.VoiceInput
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.lang.management.ManagementFactory

private class Capture : (FloatArray) -> Int {
    var audio = FloatArray(0)
    override fun invoke(samples: FloatArray): Int { audio += samples; return 1 }
}

/** CPU-only test of the actual models. Run with extracted release directories, never with a live mic. */
fun main(args: Array<String>) {
    val root = File(args.single())
    val ru = File(root, RussianVoice.ASR)
    val tts = OfflineTts(config = OfflineTtsConfig(model = RussianVoice.piper(File(root, RussianVoice.TTS), 2)))
    val asr = OnlineRecognizer(config = OnlineRecognizerConfig(modelConfig = RussianVoice.transducer(ru, 2)))
    val keywords = File.createTempFile("wake", ".txt").apply { writeText(RussianVoice.WAKE) }
    val kws = KeywordSpotter(config = RussianVoice.spotter(ru, keywords))
    keywords.delete()
    fun spot(samples: FloatArray, keyword: String = ""): String {
        val stream = kws.createStream(keyword)
        try {
            for (i in samples.indices step 1600) {
                stream.acceptWaveform(samples.copyOfRange(i, minOf(i + 1600, samples.size)), 16000)
                while (kws.isReady(stream)) {
                    kws.decode(stream)
                    val hit = kws.getResult(stream).keyword
                    if (hit.isNotEmpty()) return hit
                }
            }
            return ""
        } finally { stream.release() }
    }
    var hits = 0
    var commands = 0
    var cancellations = 0
    val phrases = listOf("Джарвис.", "Джарвис!", "Эй, Джарвис!", "Джарвис, который час?",
        "Джарвис, включи фонарик.", "Джарвис, выключи фонарик.", "Джарвис, сколько заряда?",
        "Сколько сейчас времени?", "Заряд батареи.", "Проверка связи.", "К вашим услугам, сэр.",
        "Стоп.", "Отмена.", "Остановись.", "Что такое сервис?")
    for (phrase in phrases) {
        val capture = Capture()
        tts.generateWithCallback(phrase, 0, 1f / .95f, capture)
        check(capture.audio.any { it != 0f })
        val ratio = 22050 * .95 / 16000
        val samples = FloatArray(6400) + FloatArray((capture.audio.size / ratio).toInt()) {
            capture.audio[(it * ratio).toInt()]
        } + FloatArray(32000)
        val hit = spot(samples)
        val stop = spot(samples, RussianVoice.STOP)
        if (stop == "STOP") cancellations++
        val stream = asr.createStream("")
        stream.acceptWaveform(samples, 16000)
        while (asr.isReady(stream)) asr.decode(stream)
        val heard = VoiceInput.clean(asr.getResult(stream).text)
        stream.release()
        println("$phrase KWS=$hit stop=$stop ASR=$heard")
        if ("Джарвис" in phrase) {
            if (hit == "JARVIS") hits++
        } else check(hit.isEmpty())
        if (heard.lowercase() in listOf("который час", "включи фонарик", "выключи фонарик",
                "сколько сейчас времени", "заряд батареи", "сколько заряда")) commands++
    }
    val clock = ManagementFactory.getThreadMXBean()
    val start = clock.currentThreadCpuTime
    check(spot(FloatArray(16000 * 60)).isEmpty())
    println("KWS hits=$hits/7, stop hits=$cancellations, exact commands=$commands/6, 60s silence thread CPU=${(clock.currentThreadCpuTime - start) / 1000000} ms")
    kws.release()
    asr.release()
    tts.release()
    check(hits > 0 && commands > 0 && cancellations > 0)
}
