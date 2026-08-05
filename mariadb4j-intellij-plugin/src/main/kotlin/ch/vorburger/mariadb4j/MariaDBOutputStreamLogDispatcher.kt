package ch.vorburger.mariadb4j

import ch.vorburger.exec.OutputStreamLogDispatcher
import ch.vorburger.exec.OutputStreamType
import org.slf4j.event.Level

class MariaDBOutputStreamLogDispatcher : OutputStreamLogDispatcher() {
    override fun dispatch(type: OutputStreamType, line: String): Level {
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
