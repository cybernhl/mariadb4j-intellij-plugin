package ch.vorburger.mariadb4j

import ch.vorburger.exec.OutputStreamLogDispatcher
import ch.vorburger.exec.OutputStreamType
import org.slf4j.event.Level

/**
 * Routes managed-process output lines to an optional sink.
 *
 * Multi-instance note: each [DB] carries its own [DB.outputLineListener]
 * and passes it here per process, so concurrent instances never mix their
 * log streams. The companion [lineListener] remains only as a fallback for
 * core users that do not set a per-DB listener; when a per-instance
 * listener is present it wins and the global one is not called.
 */
class MariaDBOutputStreamLogDispatcher(
    private val instanceListener: ((String) -> Unit)? = null
) : OutputStreamLogDispatcher() {

    companion object {
        /**
         * Fallback sink for every line the managed processes print, used
         * only when the owning [DB] has no per-instance listener. Prefer
         * [DB.outputLineListener]: this global is last-writer-wins across
         * projects/instances.
         */
        @Volatile
        var lineListener: ((String) -> Unit)? = null
    }

    override fun dispatch(type: OutputStreamType, line: String): Level {
        try {
            val listener = instanceListener ?: lineListener
            listener?.invoke(line)
        } catch (ignored: Exception) {
            // A broken log sink must never break process output handling.
        }
        if (type == OutputStreamType.STDOUT) {
            return Level.INFO
        }
        return if (line.contains("ERROR") || line.contains("error")) {
            Level.ERROR
        } else {
            Level.INFO
        }
    }
}
