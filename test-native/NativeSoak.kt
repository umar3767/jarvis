import com.jarvis.assistant.voice.RussianVoice
import com.k2fsa.sherpa.onnx.*
import java.io.File
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Linux JNI differential probe. Synthetic input only. No microphone or audio files. */
private class Erased<T> : (T) -> Int {
    override fun invoke(value: T) = 1
}

fun main(args: Array<String>) {
    val root = File(args.first())
    val ru = File(root, RussianVoice.ASR)
    val tts = OfflineTts(config = OfflineTtsConfig(model = RussianVoice.piper(File(root, RussianVoice.TTS), 2)))
    val paired = args[1] == "paired"
    val run = AtomicBoolean(true)
    val failure = AtomicReference<Throwable>()
    val start = System.nanoTime()
    val times = mutableListOf<Long>()
    var streams = 0
    fun elapsed() = (System.nanoTime() - start) / 1_000_000
    fun rss() = File("/proc/self/status").useLines { it.first { l -> l.startsWith("VmRSS:") } }
    val worker = if (paired) thread {
        try {
            val asr = OnlineRecognizer(config = OnlineRecognizerConfig(modelConfig = RussianVoice.transducer(ru, 1)))
            try {
                while (run.get()) {
                    val stream = asr.createStream("")
                    try {
                        stream.acceptWaveform(FloatArray(16000), 16000)
                        while (asr.isReady(stream)) asr.decode(stream)
                        check(asr.getResult(stream).text.isBlank())
                    } finally { stream.release(); streams++ }
                    Thread.sleep(750)
                }
            } finally { asr.release() }
        } catch (e: Throwable) { failure.set(e) }
    } else null
    try {
        if (args[1] == "erased") {
            tts.generateWithCallback("Проверка связи.", 0, 1f, Erased<FloatArray>())
            error("Missing method unexpectedly accepted")
        }
        val ctor = Class.forName("com.jarvis.assistant.voice.Kokoro\$ChunkCallback")
            .declaredConstructors.single().apply { isAccessible = true }
        val short = "Проверка."
        val long = "Проверка синтеза речи. Встреча в 15:30. Номер 42. Завершаю проверку."
        var calls = 0
        fun speak(text: String, cancel: Boolean) {
            var blocks = 0
            val sink: (FloatArray) -> Boolean = { pcm ->
                check(pcm.isNotEmpty() && pcm.all { it.isFinite() })
                blocks++
                !cancel
            }
            @Suppress("UNCHECKED_CAST")
            val callback = ctor.newInstance(sink) as (FloatArray) -> Int
            val t = elapsed()
            tts.generateWithCallback(text, 0, 1f, callback)
            check(blocks > 0)
            if (cancel) check(blocks == 1)
            if (!cancel && text == short) times += elapsed() - t
            calls++
            failure.get()?.let { throw it }
            if (calls % 10 == 0) println("calls=$calls streams=$streams ms=${elapsed()} ${rss()}")
        }
        repeat(50) { speak(short, false) }
        repeat(20) { speak(long, false) }
        repeat(50) { speak(short, true); speak(short, false) }
        while (elapsed() < args[2].toLong() * 1000L) { speak(short, false); Thread.sleep(1500) }
        times.sort()
        println("OK calls=$calls paired=$paired ms=${elapsed()} n=${times.size} median=${times[times.size/2]} p95=${times[(times.size*95-1)/100]} ${rss()}")
    } finally {
        run.set(false)
        worker?.join()
        tts.release()
        failure.get()?.let { throw it }
        println("closed streams=$streams")
    }
}
