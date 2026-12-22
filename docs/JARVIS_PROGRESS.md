# JARVIS — состояние разработки

## 04 VOICE — Full и Lite

База `42a823e`. Реализация `0461743`. Этап 05 не начат.

- В настройках выберите русский язык, в «Активации» загрузите общую модель для «Джарвис» и команд (24 МБ). В «Голосе» выберите и загрузите «Дмитрий · офлайн» (67 МБ), проверьте темп и высоту. Для новых установок это значения по умолчанию. Сохранён выбор прежних пользователей. Модели не входят в APK. Прямое скачивание из официальных релизов Sherpa-ONNX, проверка SHA-256 перед распаковкой. [Архивы, источники и проверка движков](../test-native/README.md).
- Для русского используются потоковая модель [Vosk](https://huggingface.co/alphacep/vosk-model-small-streaming-ru) и мужской голос Piper ru_RU-dmitri-medium. В карточке модели указан датасет Nabu Casa CC0. Английские Kroko, KWS и Kokoro сохранены отдельно. Русская активация локальная, английские пользовательские ключевые фразы доступны в прежнем режиме.
- При отсутствии русской модели команд нажмите микрофон. Доступность распознавания Android зависит от устройства и пакета ru-RU. В режиме «Офлайн» допускается только локальный движок. В других режимах системное распознавание может передавать аудио в сеть. Русская резервная озвучка требует установленного локального русского голоса Android. Облачная озвучка требует явного выбора.
- В «Активации» доступен запрос системной роли. Выбор подтверждает пользователь. Вход ACTION_ASSIST ограничен системным разрешением STATUS_BAR_SERVICE, выбранным приложением и разблокированным экраном. Поддержка жеста зависит от прошивки. Голосовые команды используют foreground service с уведомлением и разрешением микрофона. Отменяются устаревшие вызовы распознавания, при выключении экрана прерывается приватная работа. При отключённой активации микрофон закрывается в ожидании. На API 34+ при загрузке ОС микрофон из BootReceiver не запускается.
- Для прерывания используйте «Отмена», «Остановись» или кнопку остановки. Продолжение разговора после ответа и прерывание голосом используют существующие переключатели. Для прерывания голосом нужна локальная модель распознавания. Проверка реального эха ещё требуется.

### Проверки

- Локально прошли `compileFullDebugUnitTestKotlin compileLiteDebugUnitTestKotlin`, 51 целевой тест JUnitCore, `git diff --check` и Gitleaks для изменений. Английский комплект `-Preal` не запускался. Проверен русский тракт отдельным тестом JNI Sherpa-ONNX 1.13.8 на Linux x86_64.
- В итоговом запуске RussianVoiceSmoke синтезированы 15 фраз. На одинаковом наборе аудио активация сработала 5 из 7 раз, ложных вызовов на 8 остальных фразах не было. Отдельный проход распознавания дал 5 точных команд из 6. «Отмена» обнаружена детектором прерывания, «Остановись» распознано текстом, короткое «Стоп» пропущено. Результаты зависят от произношения, одиночное «Джарвис» нестабильно. Обработка 60 с тишины заняла 1865 мс CPU основного потока теста. Это измерение на компьютере, по нему нельзя оценить расход батареи телефона.
- [GitHub Actions 51031170418](https://github.com/umar3767/jarvis/actions/runs/51031170418) на `0461743039b8aa8181eb0542d295b375ac5aef23` завершён успешно. Выполнены `./gradlew assembleDebug`, `python3 scripts/check-apk-abis.py debug`, `apksigner verify`, `./gradlew testFullDebugUnitTest testLiteDebugUnitTest lintFullDebug lintLiteDebug --continue`. По JUnit XML **618 тестов, 0 сбоев, 0 ошибок, 0 пропусков**. [Отчёты](https://github.com/umar3767/jarvis/actions/runs/51031170418/artifacts/17534929813) и [архив APK с SHA256SUMS](https://github.com/umar3767/jarvis/actions/runs/51031170418/artifacts/17533849740). Сборки debug без необязательного llama-server. Для Redmi подходят `full/debug/app-full-arm64-v8a-debug.apk` и `lite/debug/app-lite-arm64-v8a-debug.apk`. Подписи разных запусков CI могут отличаться.
- В ADB нет устройства. На Redmi Note 13 4G с HyperOS проверить живую речь, тембр и разборчивость, системный жест, потерю разрешения во время записи, экран и блокировку, остановку воспроизведения и продолжение диалога. Сравнить фоновый расход с включённой и отключённой активацией при одинаковой нагрузке. Реальные задержки и энергопотребление пока неизвестны.

## 03 INTELLIGENCE — Full и Lite

Синхронизация master до `27c9722` без локальных изменений. Контрольные точки `b2ffcf8` (хранилище) и `44bdf12` (провайдеры, русская персона, локальные запросы).

- Для новых профилей первым предлагается Groq. Сохраняется выбор существующего пользователя. Альтернативы включают OpenRouter с `openrouter/free`, Gemini и локальные серверы. Формат ключа проверяется локально. «Проверить подключение» отправляет пробный запрос выбранной модели по HTTPS. Успешное сохранение профиля само по себе не подтверждает доступ. Пользователь отвечает за тариф своего аккаунта.
- Автоматический резерв из сохранённых профилей ограничен локальными адресами LM Studio и Ollama по HTTPS, по умолчанию выключен. Сохранён встроенный локальный маршрут. Серверный fallback Claude отключён. Для Gemini смена модели при 429 разрешена только при указании FreeTier в идентификаторе квоты. Для 404 нужно вручную выбрать доступную модель.
- Персональные ключи моделей и облачной озвучки защищены AES-256-GCM с ключом Android Keystore и привязкой к провайдеру, адресу и профилю. Миграция удаляет старые поля одной записью после успешного шифрования. При недоступности хранилища старые данные остаются для повторной попытки, новые ключи открытым текстом не записываются. Настройки исключены из резервирования и переноса. Тексты исключений убраны из отчётов о сбоях.
- Общая русская инструкция для чата и телефонного агента. Чат без инструментов. Использованы действующие потоковые ответы совместимых провайдеров, контроль блокировки, отмена и обработка лимитов. Время, дата, заряд и фонарик распознаются локально по русским фразам. Исправлена нормализация «й». Доступна отмена «Джарвис, стоп». Отдельные старые статусы остаются на английском. Распознавание речи и голоса не менялись.

### Проверки

- Инкрементальная компиляция `compileFullDebugUnitTestKotlin`, целевой JUnitCore для IntelligenceTest, TaskRoutingTest, FastCommandRouterTest и TaskBoardTest — 36 успешно после исправления нормализации. Проверены diff и Gitleaks. Полные проверки выполняются в Actions из-за ограничений Maven в облачной машине.
- [GitHub Actions 50983885077](https://github.com/umar3767/jarvis/actions/runs/50983885077) для `44bdf12f3754fc307d934158da08aa54a1f13369` завершён успешно. Выполнены `./gradlew assembleDebug`, `python3 scripts/check-apk-abis.py debug`, `apksigner verify`, `./gradlew testFullDebugUnitTest testLiteDebugUnitTest lintFullDebug lintLiteDebug --continue`. По JUnit XML **606 тестов, 0 сбоев, 0 ошибок, 0 пропусков**. [Отчёты](https://github.com/umar3767/jarvis/actions/runs/50983885077/artifacts/17516116644) и [APK с SHA256SUMS](https://github.com/umar3767/jarvis/actions/runs/50983885077/artifacts/17516365463). Отладочные APK без необязательного llama-server.
- Телефон не подключён. Robolectric использует тестовый ключ с реальным AES-GCM. Нужна проверка на Redmi с HyperOS — миграция тестовых данных, перезапуск, независимость Full/Lite, блокировка и отмена при потоке. Личного ключа провайдера в среде нет. Перед использованием проверить с собственным бесплатным аккаунтом Groq доступность модели, ответы и ошибки. Качество живых ответов, голос и аппаратное хранение не подтверждены.

## 02 PORCELAIN — реализован для Full и Lite

База `91fca69` с [оригиналом](../design/reference.html). Общий интерфейс добавлен в `5fc0bde`, после сравнения скриншотов с эталоном уточнены настройки и фон панели в `e3f4a0d`.

- Главный экран, компактная панель, оглавление настроек, история и память используют Compose Foundation 1.7.8. Мастер настройки объединяет заголовок Compose с действующими шагами Android Views. Сохранены подробные настройки, редактор моделей, системные разрешения и управление сервисом. WebView для интерфейса не используется.
- В меню доступны питание ассистента, модели, история и сценарии. «Голос», «Активация» и «Разрешения» открывают соответствующие разделы подробных настроек. Там же доступны профиль и повторное прохождение мастера. «Сообщения» открывает системное приложение сообщений. Подписи отражают реальную готовность и настройки. Часть исходных подписей и статусов осталась на английском.
- GALLERY перенесён из `art(2)` на Android Canvas. Высоты 39 линий рассчитаны заранее. Пульсация с периодом 2,2 с и масштабом до 1,055 включается при прослушивании и работе с учётом видимости, системных анимаций и энергосбережения. В покое аниматор остановлен. Используются системные шрифты, метрики отличаются от браузерных.
- Ponytail full, RTK, Android Skills для адаптивности и производительности Compose. Для HTML установлен отдельно `@playwright/cli` 0.1.27 со skills. После HTTP 403 при загрузке браузера использован Playwright с системным Chromium. В DOM для сравнения заменена только центральная графика PORCELAIN. На 320 и 390 px горизонтального переполнения нет. Проверены режимы прослушивания и уменьшенного движения. Исходный HTML не менялся.

### Проверки и сборки

- Локально прошли `./gradlew --max-workers=4 assembleDebug compileFullDebugUnitTestKotlin compileLiteDebugUnitTestKotlin`, `python3 scripts/check-apk-abis.py debug`, `apksigner verify` для всех восьми APK, actionlint и Gitleaks для изменений. Полные тесты и Lint вынесены на GitHub из-за HTTP 403 при загрузке Robolectric в этой среде.
- [Первая проверка](https://github.com/umar3767/jarvis/actions/runs/50976995716) на `5fc0bde` прошла, 592 теста без сбоев и пропусков. При просмотре PNG обнаружены отличия в выравнивании значений, подзаголовке настроек и затемнении за панелью.
- Итоговая проверка — [GitHub Actions](https://github.com/umar3767/jarvis/actions/runs/50978608927) для `e3f4a0d961d5018d1729fba5649e56ac0bc7344c`. Запуск `gh workflow run ci.yml --ref master -f build_llama=false -f publish_screenshots=true`.
- На итоговом коммите прошли `assembleDebug`, проверка ABI и подписей, `testFullDebugUnitTest testLiteDebugUnitTest lintFullDebug lintLiteDebug --continue`. По JUnit XML суммарно **592 теста, 0 сбоев, 0 ошибок, 0 пропусков**. [Отчёты](https://github.com/umar3767/jarvis/actions/runs/50978608927/artifacts/17513293176).
- [Архив APK](https://github.com/umar3767/jarvis/actions/runs/50978608927/artifacts/17513418195) содержит Full и Lite, ARM64, ARMv7, x86_64, universal и SHA256SUMS. Для Redmi подходят `full/debug/app-full-arm64-v8a-debug.apk` и `lite/debug/app-lite-arm64-v8a-debug.apk`. Это отладочные сборки без необязательного llama-server. Для загрузки артефактов требуется вход в GitHub. Подписи разных запусков могут различаться.
- [Семь PNG для просмотра](https://github.com/umar3767/jarvis/tree/c392d8cf73fadf5e8d2370d91aa5679ccb926dbd) и [все скриншоты](https://github.com/umar3767/jarvis/actions/runs/50978608927/artifacts/17513731947). На итоговых изображениях проверены главный экран на обеих ширинах, настройки, панель, приветствие, память и история.
- Снимки получены из нативного рендера Robolectric API 34 на тестовых данных. Главный экран проверяется также на 320 × 640 dp. При ручном запуске на master можно сохранить семь PNG Full в отдельной ветке скриншотов. Только эта задача получает право записи. Артефакт screenshots содержит обе версии.
- На физическом Redmi Note 13 4G с HyperOS остаётся проверить установку с Play Protect, размеры шрифтов, вырезы и клавиатуру, управление голосом, системные панели, плавность и расход батареи. Устройства в ADB нет. До миграции в Keystore не вводить реальные ключи в debug APK.

## Архив этапа 01

**01 FOUNDATION — завершён. Сборка, тесты и Lint прошли в GitHub Actions.** База master `b3228a3f79098b45ebe74ca4968ff7f0942dd206`. Первая локальная сборка — `83ec6763f088daf580d5d77ccea2087a354c1389`. Постоянные инструкции в [AGENTS.md](../AGENTS.md), карта архитектуры, риски и проверки HyperOS в [аудите](JARVIS_FOUNDATION.md).

## Что изменено

- Сохранены архитектура, UI и персона исходного приложения. Удалена выдача тел HTTP-ошибок чата, списка моделей Gemini и облачной озвучки. Добавлен тест для обычного и потокового чата в RateLimitTest. Выполнен в итоговом прогоне Robolectric.
- Проверен SHA-256 wrapper JAR по services.gradle.org, добавлен официальный SHA-256 дистрибутива Gradle. Sherpa-ONNX проверяется также после восстановления кэша. Ограничение версии Commons Lang устраняет использование 3.16.0 с CVE-2025-48924.
- Существующий CI на push в master/main, PR и ручной запуск дополнен установкой SDK, фиксацией Actions на SHA, проверкой подписи и SHA256SUMS. Артефакт jarvis-debug-apk передаётся до тестов. Ошибки тестов и Lint по-прежнему делают запуск неуспешным. Удалённые результаты приведены ниже.
- Ponytail full. Из [android/skills](https://github.com/android/skills/tree/8e780adf75c24cefcd8d0f239c4b9cd0a4227724) скопированы только adaptive, jetpack-compose-performance и testing-setup с references и Apache-2.0. Содержимое сверено с upstream, сохранены пробелы оригинала в двух Markdown-файлах. RTK 1.4.0 x86_64 Linux установлен в ~/.local/bin, SHA-256 архива сверена с GitHub Releases. Выполнены `rtk --version`, `rtk git status -sb`, `rtk gain` без хуков. На этапе 01 Playwright не требовался.

## Локальная проверка

Temurin 21, SDK 35, Build Tools 34.0.0 и 35.0.0, Gradle Wrapper 8.11.1. В облачной машине JAVA_HOME=/workspace/temurin21, ANDROID_HOME=/workspace/android-sdk, ANDROID_USER_HOME=/workspace/.android, GRADLE_USER_HOME=/workspace/.gradle. Для сетевых загрузок Java использован системный прокси и хранилище доверенных сертификатов.

| Команда или проверка | Фактический результат |
|---|---|
| `./gradlew --max-workers=4 assembleDebug testDebugUnitTest lintDebug --continue` на базе | Сборка доступна. testDebugUnitTest, generateDebugUnitTestLintModel и lintAnalyzeDebugUnitTest заблокированы загрузкой зависимости до запуска тестов |
| `./gradlew :app:fetchSherpaOnnx` с заведомо неверным локальным AAR | Отказ Invalid SHA-256, затем исходный файл восстановлен и принят сборкой |
| `./gradlew --max-workers=4 clean assembleDebug compileDebugUnitTestKotlin lintAnalyzeDebug --continue` | BUILD SUCCESSFUL, 46 выполненных задач. В lint-definite.xml основного кода 25 предупреждений, включая отступы, доступность, выделения при отрисовке и StaticFieldLeak. Полный lintDebug локально заблокирован, пройден на GitHub |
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

## Итоговая проверка на GitHub

- Локальное ограничение подтверждено. Официальные repo.maven.apache.org и repo1.maven.org отвечают HTTP 302 для org.robolectric:nativeruntime-dist-compat:1.0.16. Прокси отклоняет CONNECT к gcp.mirrors.maven.org и maven-central.storage-download.googleapis.com (403). Репозитории зависимостей, TLS и состав тестов не менялись.
- [Первый запуск](https://github.com/umar3767/jarvis/actions/runs/50871095353) остановился с кодом 127 на sdkmanager. В `8e94571` указан путь из ANDROID_HOME, добавлен подсчёт результатов по JUnit XML. Ручной запуск `gh workflow run ci.yml --ref master -R umar3767/jarvis -f build_llama=false` соответствует локальной конфигурации без необязательного llama-server. Для обычных push и PR его сборка сохранена.
- [Второй запуск](https://github.com/umar3767/jarvis/actions/runs/50871347008) выполнил 293 теста, один сбой CloudVoiceTest.badKeyIsReportedClearly. Для 401 и 403 теперь формируются разные локальные подсказки. Тест сохраняет проверку понятного сообщения и дополнительно запрещает вывод приватного текста провайдера.
- [Итоговый запуск 50872579417](https://github.com/umar3767/jarvis/actions/runs/50872579417) на `0e9b89e76a3af2c50bb638862afa6dc5af7f3510` завершён успешно. Выполнены assembleDebug, проверка ABI и подписей, testDebugUnitTest и lintDebug. **293 теста, 0 сбоев, 0 ошибок, 0 пропусков** по JUnit XML. Это полный штатный набор, включающий локальные JVM-тесты. Не суммировать с 191 из предыдущего отчёта. Опциональные нативные испытания -Preal и телефонные проверки не входят в этот набор.
- [Архив jarvis-debug-apk](https://github.com/umar3767/jarvis/actions/runs/50872579417/artifacts/17467689197) содержит app-arm64-v8a-debug.apk, app-universal-debug.apk, две другие ABI и SHA256SUMS. SHA-256 ZIP по API GitHub — `797588de7739debca4a82dfcac44c7554eef55af08c4387c226c2b48db1ce1af`. Срок хранения по API до 21 марта 2027. [Отчёты](https://github.com/umar3767/jarvis/actions/runs/50872579417/artifacts/17469826478) и [скриншоты](https://github.com/umar3767/jarvis/actions/runs/50872579417/artifacts/17469073180). Для скачивания нужен вход в GitHub. Суммы прежних локальных APK выше относятся только к тем файлам.
- Публикация подтверждена через шаги CI и API артефактов. Обратное скачивание ZIP из облачной среды блокируется на хосте хранения GitHub (403). Используются артефакты Actions, отдельный Release не опубликован. Прокси вернул 403 на uploads.github.com, пустой черновик удалён.

Остаются проверки на физическом Redmi Note 13 4G с HyperOS по [плану аудита](JARVIS_FOUNDATION.md). До миграции в Keystore не использовать реальные ключи в debug APK.

## Дополнение к FOUNDATION — HyperOS и Play Protect

Сборки Full и Lite используют общий код и интерфейс. Коммиты de45fb8, c57b9d3 и 62ea1e6. Full сохранил com.jarvis.assistant. У Lite отдельный пакет com.jarvis.assistant.lite и отдельные данные. Декларации Accessibility, контактов, звонков, состояния телефона, запуска при загрузке, исключения энергосбережения и команд Termux вынесены в Full. Только Full обращается к TelecomManager. Микрофон и уведомления остаются в обеих версиях.

- Локально выполнены `./gradlew --max-workers=4 assembleDebug compileFullDebugUnitTestKotlin compileLiteDebugUnitTestKotlin`, `python3 scripts/check-apk-abis.py debug`, проверка подписей восьми APK и сравнение манифестов ARM64 через aapt. Имена разрешений и компонентов Full совпадают с предыдущей версией.
- [GitHub Actions](https://github.com/umar3767/jarvis/actions/runs/50879118098) на 62ea1e6 завершён успешно. Для Full и Lite прошли сборка, проверки ABI, подписей и Lint. Суммарно 586 тестов JUnit, без ошибок и пропусков. Сборки debug без необязательного llama-server.
- [Архив с ARM64 и SHA256SUMS](https://github.com/umar3767/jarvis/actions/runs/50879118098/artifacts/17472391801) хранится до 21 марта 2027 по API GitHub. Пути внутри архива приведены в README. Не смешивайте APK разных сборок при обновлении из-за возможного различия отладочных подписей.
- Телефон к ADB не подключён. На Redmi с включённым Play Protect проверить совместную установку, раздельные настройки, отказ и выдачу разрешения микрофона, отсутствие запросов управления телефоном в Lite и сохранение функций Full. Проверять голос по очереди. При блокировке остановиться и записать текст предупреждения и версию HyperOS. Прохождение Play Protect не подтверждено.
