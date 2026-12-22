# JARVIS — approved product plan
Russian Android assistant, Android 8.0+ across manufacturers, no root, no mandatory payment, no ads. Preserve upstream GPL-3.0 and notices. BYOK per user, independent provider accounts and quotas. No paid fallback.
## Stages (sequential)
1 FOUNDATION: inspect existing code/build/licences/permissions, baseline tests, configure CI for actual Gradle/JDK versions, debug APK artifact; record blockers.
2 PORCELAIN: preserve original PORCELAIN HTML layout and palette, transplant exact GALLERY central visual; implement native Compose home, onboarding, settings, history, memory and compact panel. Obtain original HTML before claiming fidelity. No generated art, no invented replacement. 
3 INTELLIGENCE: reuse provider support, Groq first, optional free alternatives; validate keys, encrypt with Android Keystore, stream replies, Russian persona per docs/JARVIS_PERSONA.md (calm, confident, concise, dry wit and restrained irony), local routing, cancellation, limits/errors.
4 VOICE: Russian ASR and wake word Джарвис; system assistant role/gesture where supported; offline deep, natural Russian male TTS if available, per docs/JARVIS_PERSONA.md, interruption and follow-up; test microphone foreground lifecycle, screen off and vendor background restrictions. Do not claim English upstream models support Russian.
5 CONTROL: local app launches, media, volume, flashlight, alarms; user-approved notification access and accessibility; scoped screen reading, bounded actions, confirmation before sending/deleting/purchases, no lock bypass.
6 MEMORY: local editable/deletable useful memories, opt-in automatic capture, exclude secrets and private messages by default; routines and reminders with explicit permissions; audit log.
7 PERFORMANCE: measure latency, battery, animation FPS, network failure, lifecycle, permissions, accessibility, process death; fix regressions. Targets not guarantees: wake response 0.5s, simple command 1s, cloud first response 1–3s, 60fps, extra battery <=5%/day.
7A FINAL QUALITY AUDIT (mandatory release gate): follow [JARVIS_FINAL_AUDIT.md](JARVIS_FINAL_AUDIT.md); reproduce real-device defects, audit all subsystems, fix root causes, add regression tests, run mandatory CI and record one final evidence table. Device acceptance remains explicit; no public release with open critical defects.
8 RELEASE: clean install/update, stable signing (secrets outside repo), independent-user data tests, GPL source distribution, public APK release and instructions.
## Definition of done
Actual passing tests/build, evidence recorded, no fake features, device-only checks explicitly pending until tested. Stop at stage boundary. No arbitrary architecture rewrite.
## Универсальная совместимость Android

Поддерживайте ARM64, ARMv7 и x86_64 на всех версиях Android от minSdk проекта. Не привязывайте функции к производителю, модели или прошивке. Учитывайте размер экрана, масштаб текста, память, производительность и фоновые ограничения. Используйте стандартные API Android, проверяйте версию, доступность и разрешения. Предусматривайте безопасный резервный путь или понятный отказ. Не обходите системную защиту. Проверка ABI не подтверждает работу на физических устройствах. Называйте только фактически проверенные конфигурации.
