package dev.opencode.mobile

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide runtime status. The service updates it; the activity observes it.
 */
object RuntimeState {

    enum class Phase { IDLE, INSTALLING, STARTING, READY, ERROR }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    @Volatile
    var message: String = ""
        private set

    private val listeners = CopyOnWriteArrayList<(Phase, String) -> Unit>()

    fun update(newPhase: Phase, newMessage: String) {
        phase = newPhase
        message = newMessage
        listeners.forEach { it(newPhase, newMessage) }
    }

    fun addListener(listener: (Phase, String) -> Unit) {
        listeners.add(listener)
        listener(phase, message)
    }

    fun removeListener(listener: (Phase, String) -> Unit) {
        listeners.remove(listener)
    }
}
