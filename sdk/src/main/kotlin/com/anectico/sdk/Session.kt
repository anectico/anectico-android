package com.anectico.sdk

internal data class SessionState(
    val id: String,
    val startMs: Long,
    val lastMs: Long,
)

internal data class SessionDecision(
    val state: SessionState,
    val rotated: Boolean,
)

internal fun decideSession(
    stored: SessionState?,
    nowMs: Long,
    idleMs: Long,
    maxMs: Long,
    newId: () -> String,
): SessionDecision {
    if (stored == null) {
        return SessionDecision(SessionState(newId(), nowMs, nowMs), rotated = true)
    }
    val invalidClock = stored.startMs < 0 || stored.lastMs < stored.startMs || nowMs < stored.lastMs
    val expired = invalidClock || nowMs - stored.lastMs >= idleMs || nowMs - stored.startMs >= maxMs
    return if (expired) {
        SessionDecision(SessionState(newId(), nowMs, nowMs), rotated = true)
    } else {
        SessionDecision(SessionState(stored.id, stored.startMs, nowMs), rotated = false)
    }
}

internal class SessionManager(
    private val store: KeyValueStore,
    private val idleMs: Long = IDLE_MS,
    private val maxMs: Long = MAX_MS,
    private val newId: () -> String = Ids::uuid,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var current: SessionState? = read()

    @Synchronized
    fun getSessionId(): String {
        val decision = decideSession(current, now(), idleMs, maxMs, newId)
        write(decision.state)
        return decision.state.id
    }

    @Synchronized
    fun peekSessionId(): String {
        val decision = decideSession(current, now(), idleMs, maxMs, newId)
        if (decision.rotated) {
            write(decision.state)
        }
        return decision.state.id
    }

    @Synchronized
    fun reset() {
        current = null
        store.remove(ID_KEY)
        store.remove(START_KEY)
        store.remove(LAST_KEY)
    }

    private fun read(): SessionState? {
        val id = store.getString(ID_KEY) ?: return null
        val start = store.getString(START_KEY)?.toLongOrNull() ?: return null
        val last = store.getString(LAST_KEY)?.toLongOrNull() ?: return null
        if (id.isEmpty() || start == 0L || last == 0L) return null
        return SessionState(id, start, last)
    }

    private fun write(state: SessionState) {
        current = state
        store.putAll(
            mapOf(
                ID_KEY to state.id,
                START_KEY to state.startMs.toString(),
                LAST_KEY to state.lastMs.toString(),
            ),
        )
    }

    companion object {
        const val ID_KEY = "anectico_session_id"
        const val START_KEY = "anectico_session_start"
        const val LAST_KEY = "anectico_session_last"
        const val IDLE_MS = 30L * 60L * 1000L
        const val MAX_MS = 24L * 60L * 60L * 1000L
    }
}
