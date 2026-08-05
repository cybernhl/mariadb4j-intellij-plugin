package ch.vorburger.mariadb4j

import ch.vorburger.exec.ManagedProcessException

class ManagedProcessRuntimeException(cause: ManagedProcessException) : RuntimeException(cause)
