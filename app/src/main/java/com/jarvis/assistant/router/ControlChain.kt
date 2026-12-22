package com.jarvis.assistant.router

import com.jarvis.assistant.router.FastActionExecutor.Result
import com.jarvis.assistant.routines.Routine

/** Only commands with an observable postcondition may participate. Never replay a completed prefix. */
internal fun runChain(steps: List<FastCommand>, canAct: () -> Boolean, execute: (FastCommand) -> Result): Result {
    if (steps.size !in 2..Routine.MAX_STEPS || !steps.all {
            when (it) {
                is FastCommand.Volume, is FastCommand.OpenApp -> true
                is FastCommand.Flashlight -> it.on != null
                is FastCommand.Media -> it.action == MediaAction.PLAY || it.action == MediaAction.PAUSE
                else -> false
            }
        }) return Result(true, false, "Назовите до ${Routine.MAX_STEPS} проверяемых действий. Остальные команды выполните отдельно.")
    for ((index, step) in steps.withIndex()) {
        if (!canAct()) return Result(true, false, "Выполнение остановлено.")
        val result = execute(step)
        if (!canAct()) return Result(true, false, "Выполнение остановлено.")
        if (!result.handled || !result.success) return Result(true, false, "Остановлено на шаге ${index + 1}. ${result.message}")
    }
    return Result(true, true, "Выполнено действий — ${steps.size}.")
}
