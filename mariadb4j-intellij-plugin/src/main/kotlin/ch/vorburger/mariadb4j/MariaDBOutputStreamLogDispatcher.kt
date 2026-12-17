package ch.vorburger.mariadb4j

import ch.vorburger.exec.OutputStreamLogDispatcher
import ch.vorburger.exec.OutputStreamType
import org.slf4j.event.Level

class MariaDBOutputStreamLogDispatcher : OutputStreamLogDispatcher() {

    companion object {
        /**
         * Optional sink for every line the managed processes (mariadbd,
         * mariadb-dump, ...) print, used by the IntelliJ plugin to feed its
         * log console.
         *
         * Limitation: this is a single process-wide listener, because core
         * creates a fresh dispatcher per process and has no notion of which
         * project a process belongs to. If several projects run embedded
         * databases at the same time, the most recently started one wins and
         * receives all lines. Acceptable for a dev tool; revisit if core ever
         * grows per-instance dispatchers.
         */
        @Volatile
        var lineListener: ((String) -> Unit)? = null
    }

    override fun dispatch(type: OutputStreamType, line: String): Level {
        try {
            lineListener?.invoke(line)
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
