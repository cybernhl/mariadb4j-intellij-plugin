package ch.vorburger.mariadb4j.intellij

import ch.vorburger.mariadb4j.core.BinaryDownloaderCore
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import java.io.File

/**
 * Thin IntelliJ adapter over [BinaryDownloaderCore] (batch 4): the actual
 * download/extract logic lives in :mariadb4j-core so the headless CLI
 * shares it; this wrapper only adds the IDE background Task and
 * ProgressIndicator. Exactly one of onComplete/onError is invoked; when
 * binaries already exist onComplete runs synchronously on the caller's
 * thread (same contract as before the extraction).
 */
object BinaryDownloader {
    private val LOG = Logger.getInstance(BinaryDownloader::class.java)

    @JvmStatic
    fun checkAndDownload(project: Project, onComplete: Runnable, onError: (Exception) -> Unit = {}) {
        if (BinaryDownloaderCore.binariesReady()) {
            onComplete.run()
            return
        }
        object : Task.Backgroundable(project, "Downloading MariaDB Binaries and Dependencies") {
            override fun run(indicator: ProgressIndicator) {
                try {
                    indicator.isIndeterminate = false
                    BinaryDownloaderCore.ensureBinariesBlocking { text, fraction ->
                        indicator.text = text
                        if (fraction == null) {
                            indicator.isIndeterminate = true
                        } else {
                            indicator.isIndeterminate = false
                            indicator.fraction = fraction
                        }
                    }
                    indicator.fraction = 1.0
                    indicator.text = "Download complete"
                    onComplete.run()
                } catch (e: Exception) {
                    LOG.error("Failed to download MariaDB binaries or dependencies", e)
                    onError(e)
                }
            }
        }.queue()
    }

    fun setExecutablePermissions(dir: File) =
        BinaryDownloaderCore.setExecutablePermissions(dir)
}
