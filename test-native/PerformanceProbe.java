import com.jarvis.assistant.router.FastCommandRouter;
import com.jarvis.assistant.voice.VoiceInput;
import java.lang.management.ManagementFactory;
import java.util.Arrays;

/** Host JDK 21 microbenchmark. No microphone, Android actions or network. */
final class PerformanceProbe {
    private static volatile Object sink;
    private static final String[] INPUTS = {
        "Джарвис, включи фонарик", "Громкость на 40%", "Открой Телеграм", "Пауза",
        "Будильник на 07:30", "Следующий трек", "На главный экран", "Который час?"
    };

    public static void main(String[] args) {
        var voice = VoiceInput.Companion;
        int hits = 0;
        for (String phrase : new String[]{"Стоп!", "Джарвис, стоп", "стоп пожалуйста", "пожалуйста стоп",
                "стоп стоп", "джар вис стоп", "замолчи", "отмена"}) {
            if (voice.isStopCommand(phrase)) hits++;
        }
        System.out.println("Stop transcripts: " + hits + "/8");
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        final int count = 16000;
        for (int mode = 0; mode < 2; mode++) {
            long[] times = new long[7];
            long bytes = 0;
            for (int round = -3; round < times.length; round++) {
                long before = bean.getCurrentThreadAllocatedBytes();
                long start = System.nanoTime();
                for (int i = 0; i < count; i++) {
                    String s = INPUTS[i % INPUTS.length];
                    sink = mode == 0 ? FastCommandRouter.INSTANCE.parse(s) : voice.clean(s, "");
                }
                if (round >= 0) {
                    times[round] = (System.nanoTime() - start) / count;
                    bytes += bean.getCurrentThreadAllocatedBytes() - before;
                }
            }
            Arrays.sort(times);
            System.out.printf("%s median %d ns/op, mean %d B/op%n",
                    mode == 0 ? "parse" : "clean", times[3], bytes / (count * times.length));
        }
    }
}
