// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LogEntry(
    /** Wall clock, ms since the epoch. */
    val timeMs: Long,
    val message: String,
)

/** Bounded ring of timestamped lines, published as a [StateFlow]. Thread safe. */
class EventLog(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val ring = ArrayDeque<LogEntry>(capacity)
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    /** Called for every new line (e.g. to forward to the platform log); on the adding thread. */
    @Volatile var listener: ((LogEntry) -> Unit)? = null

    fun add(message: String) {
        val e = LogEntry(clock(), message)
        synchronized(ring) {
            if (ring.size == capacity) ring.removeFirst()
            ring.addLast(e)
            _entries.value = ring.toList()
        }
        try {
            listener?.invoke(e)
        } catch (_: Exception) {
            // a faulty listener must not break the engine
        }
    }

    fun clear() {
        synchronized(ring) {
            ring.clear()
            _entries.value = emptyList()
        }
    }

    companion object {
        const val DEFAULT_CAPACITY = 200
    }
}
