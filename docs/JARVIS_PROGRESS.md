# JARVIS — состояние разработки

**01 FOUNDATION — сборка проверена, приёмка открыта.** База master `b3228a3f79098b45ebe74ca4968ff7f0942dd206`. Проверенный код и CI — `83ec6763f088daf580d5d77ccea2087a354c1389`. Этап 02 не начат. Постоянные инструкции в [AGENTS.md](../AGENTS.md), карта архитектуры, риски и проверки HyperOS в [аудите](JARVIS_FOUNDATION.md).

## Что изменено

- Сохранены архитектура, UI и персона исходного приложения. Удалена выдача тел HTTP-ошибок чата, списка моделей Gemini и облачной озвучки. Добавлен тест для обычного и потокового чата в RateLimitTest. Он скомпилирован, выполнение ожидает Robolectric.
- Проверен SHA-256 wrapper JAR по services.gradle.org, добавлен официальный SHA-256 дистрибутива Gradle. Sherpa-ONNX проверяется также после восстановления кэша. Ограничение версии Commons Lang устраняет использование 3.16.0 с CVE-2025-48924.
- Существующий CI на push в master/main, PR и ручной запуск дополнен установкой SDK, фиксацией Actions на SHA, проверкой подписи и SHA256SUMS. Артефакт jarvis-debug-apk передаётся до тестов. Ошибки тестов и Lint по-прежнему делают запуск неуспешным. GitHub Actions удалённо не запускался.
- Ponytail full. Из [android/skills](https://github.com/android/skills/tree/8e780adf75c24cefcd8d0f239c4b9cd0a4227724) скопированы только adaptive, jetpack-compose-performance и testing-setup с references и Apache-2.0. Содержимое сверено с upstream, сохранены пробелы оригинала в двух Markdown-файлах. RTK 1.4.0 x86_64 Linux установлен в ~/.local/bin, SHA-256 архива сверена с GitHub Releases. Выполнены `rtk --version`, `rtk git status -sb`, `rtk gain` без хуков. Playwright отложен по JARVIS_TOOLCHAIN.md до работы с исходным HTML.

## Локальная проверка

Temurin 21, SDK 35, Build Tools 34.0.0 и 35.0.0, Gradle Wrapper 8.11.1. В облачной машине JAVA_HOME=/workspace/temurin21, ANDROID_HOME=/workspace/android-sdk, ANDROID_USER_HOME=/workspace/.android, GRADLE_USER_HOME=/workspace/.gradle. Для сетевых загрузок Java использован системный прокси и хранилище доверенных сертификатов.

| Команда или проверка | Фактический результат |
|---|---|
| `./gradlew --max-workers=4 assembleDebug testDebugUnitTest lintDebug --continue` на базе | Сборка доступна. testDebugUnitTest, generateDebugUnitTestLintModel и lintAnalyzeDebugUnitTest заблокированы загрузкой зависимости до запуска тестов |
| `./gradlew :app:fetchSherpaOnnx` с заведомо неверным локальным AAR | Отказ Invalid SHA-256, затем исходный файл восстановлен и принят сборкой |
| `./gradlew --max-workers=4 clean assembleDebug compileDebugUnitTestKotlin lintAnalyzeDebug --continue` | BUILD SUCCESSFUL, 46 выполненных задач. В lint-definite.xml основного кода 25 предупреждений, включая отступы, доступность, выделения при отрисовке и StaticFieldLeak. Полный lintDebug не подтверждён |
| `./gradlew :app:dependencies --configuration debugRuntimeClasspath` и `./gradlew :app:dependencyInsight --dependency commons-lang3 --configuration debugRuntimeClasspath` | Дерево получено, выбрана 3.18.0 |
| `python3 scripts/check-apk-abis.py debug`, `apksigner verify` для каждого APK и `sha256sum -c SHA256SUMS` | ARMv7, ARM64, x86_64 и universal прошли. Без опционального llama-server. ARM64 SHA-256 `3e8f6c16ad4dee4acd11c056020e79992f74acc9cd3ffaa91be2b7c28ce02ce6`, universal `c4a88f64862a596df12390d575d021cd2d1a258578c8021fbf3cf904ea90c7dd` |
| `actionlint .github/workflows/ci.yml .github/workflows/release.yml` | 1.7.12, без ошибок |
| Gitleaks 8.30.1, история HEAD, staged diff, строки DEX universal | Подтверждённых секретов нет. Совпадение в DEX сверено с константой датированных флагов WorkloadIdentityCredentials из Anthropic SDK |
| `HOME=/workspace /workspace/android-sdk/platform-tools/adb devices` | Устройств нет. HyperOS, установка, реальная речь, фон и разрешения не проверены. Опциональный -Preal не выполнялся |

### Отдельный запуск JUnit

31 класс, **191 тест прошёл, 0 ошибок**. Первоначальный ручной запуск подхватил Commons IO 2.13.0 из инструментов сборки и не видел android.jar. Исправлен classpath запуска без изменения тестов. Для повторения в Bash после компиляции из корня проекта:

```bash
cache=/workspace/.gradle/caches/modules-2/files-2.1
CP=$(printf '%s:' "$cache"/{junit/junit/4.13.2,org.hamcrest/hamcrest-core/1.3,org.jetbrains.kotlin/kotlin-stdlib/2.0.21,commons-io/commons-io/2.16.1,org.apache.commons/commons-compress/1.27.1,org.apache.commons/commons-lang3/3.18.0,commons-codec/commons-codec/1.17.1,com.squareup.okhttp3/okhttp/4.12.0,com.squareup.okio/okio-jvm/3.6.0}/*/*.jar)
classes=$(grep -L -E 'Robolectric|RealEngine' $(find app/src/test -name '*Test.kt') | sed 's@^app/src/test/java/@@;s@/@.@g;s@.kt$@@')
/workspace/temurin21/bin/java -cp "app/build/tmp/kotlin-classes/debug:app/build/tmp/kotlin-classes/debugUnitTest:$CP:/workspace/android-sdk/platforms/android-35/android.jar" org.junit.runner.JUnitCore $classes
```

### Продолжить с этапа 01

Maven Central перенаправляет загрузку org.robolectric:nativeruntime-dist-compat:1.0.16 на gcp.mirrors.maven.org. Прокси возвращает HTTP 403, домена нет в активных правилах среды. После применения правила запустить `./gradlew testDebugUnitTest lintDebug --continue`, проверить XML, отчёты Lint и регрессионный тест ошибок провайдера. Сверить удалённый CI после отправки коммитов. Не считать частичный прогон полным. До миграции в Keystore не использовать реальные ключи в этом debug APK. Следующий этап по плану — PORCELAIN только после приёмки и отдельного задания. Для него потребуется оригинал JARVIS_Light_Collection.html.
