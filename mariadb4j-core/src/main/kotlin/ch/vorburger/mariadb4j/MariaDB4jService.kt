package ch.vorburger.mariadb4j

import ch.vorburger.exec.ManagedProcessException
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import javax.annotation.PostConstruct
import javax.annotation.PreDestroy

open class MariaDB4jService {
    protected var db: DB? = null
    protected var configBuilder: DBConfigurationBuilder? = null

    fun getDB(): DB {
        if (!isRunning()) {
            throw IllegalStateException("start() me up first!")
        }
        return db!!
    }

    fun getConfiguration(): DBConfigurationBuilder {
        if (configBuilder == null) {
            configBuilder = DBConfigurationBuilder.newBuilder()
        }
        return configBuilder!!
    }

    @PostConstruct
    @Throws(ManagedProcessRuntimeException::class)
    fun postConstruct() {
        try {
            start()
        } catch (e: ManagedProcessException) {
            throw ManagedProcessRuntimeException(e)
        }
    }

    @Throws(ManagedProcessException::class)
    fun start() {
        if (isRunning()) {
            return
        }
        db = DB.newEmbeddedDB(getConfiguration().build())
        db!!.start()
    }

    @PreDestroy
    @Throws(ManagedProcessRuntimeException::class)
    fun preDestroy() {
        try {
            stop()
        } catch (e: ManagedProcessException) {
            throw ManagedProcessRuntimeException(e)
        }
    }

    @Throws(ManagedProcessException::class)
    fun stop() {
        if (!isRunning()) {
            return
        }
        db?.stop()
        db = null
        configBuilder = null
    }

    fun isRunning(): Boolean = db != null

    companion object {
        @JvmStatic
        @Throws(Exception::class)
        fun main(args: Array<String>) {
            val service = MariaDB4jService()
            service.start()
            waitForKeyPressToCleanlyExit()
            service.stop()
        }

        @JvmStatic
        @Throws(IOException::class)
        fun waitForKeyPressToCleanlyExit() {
            println("\n\nHit Enter to quit...")
            val d = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.US_ASCII))
            d.readLine()
        }
    }
}
