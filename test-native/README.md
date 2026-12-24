Optional files for the real-engine tests (`RealEngineTest`). Not committed.

    curl -LO https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-v1.13.8-linux-x64-jni.tar.bz2 && tar xjf sherpa-onnx-v1.13.8-linux-x64-jni.tar.bz2
    mkdir models && cd models
    curl -L -o kokoro.tar.bz2 https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-en-v0_19.tar.bz2
    curl -L -o kws.tar.bz2 https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2
    curl -L -o asr.tar.bz2 https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06.tar.bz2

## Проверка русского голоса без микрофона

`RussianVoiceSmoke.kt` запускает JNI Sherpa-ONNX с конфигурациями приложения на Linux x86_64. Нужны JDK 21, SDK 35, Kotlin 2.0, `./gradlew compileFullDebugKotlin`, распакованные каталоги из официальных релизов [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx/releases). Проверьте SHA-256 перед распаковкой.

| Тег | Архив | SHA-256 |
|---|---|---|
| v1.13.8 | sherpa-onnx-v1.13.8-linux-x64-jni.tar.bz2 | f18bf581b408d8c28539c1b28899b4d4811faebb74eede08db21fd6e9243e346 |
| asr-models | sherpa-onnx-streaming-zipformer-small-ru-vosk-int8-2025-08-16.tar.bz2 | 6ba68a01ff3c5445aaf2d61e9b97b026f1149dcc9049d11af3f44f55176341d8 |
| tts-models | vits-piper-ru_RU-dmitri-medium.tar.bz2 | c86d0803737de13d441923ff3b3f309482fab8d7af3ec85949942809eb9a3660 |

В корне проекта задайте `MODELS` как абсолютный путь к каталогу с тремя распакованными папками. Для компиляции можно использовать Kotlin из Gradle Wrapper.

```bash
lib=$(echo "${GRADLE_USER_HOME:-$HOME/.gradle}"/wrapper/dists/gradle-8.11.1-bin/*/gradle-8.11.1/lib)
export LD_LIBRARY_PATH="$MODELS/sherpa-onnx-v1.13.8-linux-x64-jni/lib"
unzip -p app/libs/sherpa-onnx-1.13.8.aar classes.jar > "$MODELS/sherpa.jar"
cp="$MODELS/sherpa.jar:$ANDROID_HOME/platforms/android-35/android.jar:$lib/kotlin-stdlib-2.0.20.jar:app/build/tmp/kotlin-classes/fullDebug"
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$cp" -d "$MODELS/ru.jar" test-native/RussianVoiceSmoke.kt
java -cp "$MODELS/ru.jar:$cp" RussianVoiceSmokeKt "$MODELS"
```

Голос Piper «Дмитрий» произносит фразы, распознаватель обрабатывает звук независимо от срабатывания ключевого слова. Синтез стохастический. Проверка выявляет поломку движка, ложные вызовы на контрольных фразах и отсутствие срабатываний. Время CPU относится только к потоку детектора при обработке тишины на компьютере. Расход батареи, реальное эхо и работу с выключенным экраном проверяйте на телефоне.

## Локальные замеры PERFORMANCE

После `./gradlew compileFullDebugKotlin` используйте JDK 21 и те же параметры JVM для обоих коммитов. Запускайте из корня репозитория.

```bash
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
stdlib=$(echo "$cache"/org.jetbrains.kotlin/kotlin-stdlib/2.0.21/*/*.jar)
java -Xms128m -Xmx128m -cp "app/build/tmp/kotlin-classes/fullDebug:$ANDROID_HOME/platforms/android-35/android.jar:$stdlib" test-native/PerformanceProbe.java
```

Три раунда прогрева, семь раундов по 16 000 вызовов. Показатели относятся к разбору готовых строк на JVM. Для замеров на устройстве используйте метки JarvisLatency, Android Studio Profiler, Frame Timeline и отчёт batterystats при одинаковых условиях экрана, сети и микрофона. Отдельно проверяйте ложные срабатывания, шум, собственное эхо и команды разных людей. В нативной проверке выше счётчик stop hits включает «Отмена». Для оценки именно «Стоп» проверяйте строку отдельной фразы.

### JNI 1.13.8 и длительная проверка

Используйте проверенные модели из предыдущего раздела и его переменные окружения. В отдельном JVM-процессе с Linux JNI и CheckJNI выполните

```bash
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$cp" -d "$MODELS/probe.jar" test-native/NativeSoak.kt
for mode in solo paired; do
  java -Xcheck:jni -cp "$MODELS/probe.jar:$cp" NativeSoakKt "$MODELS" "$mode" 1800
done
```

Первые 170 вызовов включают 50 коротких фраз, 20 длинных и 50 пар отмены и повторного запуска. Далее повторяется короткая фраза. В paired дополнительный поток подаёт цифровую тишину на ASR. Проверяются непустые конечные PCM, результат отмены, освобождение потоков и завершение обоих исполнителей. Это синтез без Android AudioTrack. Тест не проверяет микрофон, динамик и ARM64.

Режим `erased` предназначен только для воспроизведения нарушения JNI-контракта в изолированном процессе разработки. На 1.13.8 ожидается ошибка поиска метода. Для готовых APK отдельно выполните `python3 scripts/check-tts-jni.py --dexdump "$ANDROID_HOME/build-tools/35.0.0/dexdump" JARVIS-*.apk`.
