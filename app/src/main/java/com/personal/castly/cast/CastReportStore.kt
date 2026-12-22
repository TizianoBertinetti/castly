package com.personal.castly.cast

import android.util.Log
import com.personal.castly.core.sniffer.VideoUrl
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Administra el [CastReport] del envío actual o último y lo persiste de forma atómica en orden FIFO
 * dentro del almacenamiento privado para poder enviarlo desde Ajustes incluso si la app se reinició.
 */
internal class CastReportStore(
    private val filesDirProvider: () -> File?,
    private val phoneInfoProvider: () -> List<String>,
    private val writer: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "cast-report-io").apply { isDaemon = true }
    }
) {
    @Volatile
    var current: CastReport? = null
        private set

    /** Informe que el usuario borró mientras seguía en curso: la sesión lo usa, pero no se guarda ni se muestra. */
    private var discarded: CastReport? = null

    /** Cierra el informe anterior (si seguía abierto) y abre uno nuevo para este envío. */
    @Synchronized
    fun open(device: DiscoveredDevice, video: VideoUrl, clock: () -> Long = System::currentTimeMillis): CastReport {
        current?.let { prev -> if (prev.result == null) close(prev, CastReport.REPLACED) }
        return CastReport(device, video, clock).also { current = it }
    }

    /** Marca el resultado final, arma el texto y agenda su guardado atómico en cola FIFO de 1 hilo. */
    @Synchronized
    fun close(report: CastReport, result: String): String? {
        val alreadyClosed = report.result != null
        report.finish(result)
        val dir = filesDirProvider() ?: return null
        val text = report.toText(phoneInfoProvider())
        if (alreadyClosed || report === discarded) return text
        writer.execute {
            runCatching { writeAtomically(dir, text) }
                .onFailure { Log.w(TAG, "No se pudo guardar el informe: ${it.message}") }
        }
        return text
    }

    /** Texto del informe en curso o del último guardado; null si nunca se registró ninguno o falta Context. */
    fun text(): String? {
        val dir = filesDirProvider() ?: return null
        current?.takeIf { it !== discarded }?.let { return it.toText(phoneInfoProvider()) }
        return runCatching { File(dir, REPORT_FILE).readText() }.getOrNull()
    }

    /** Olvida el informe en memoria y borra el guardado, en la misma cola que las escrituras. */
    @Synchronized
    fun clear() {
        discarded = current
        val dir = filesDirProvider() ?: return
        writer.execute {
            dir.listFiles { _, name -> name.startsWith("ultimo_envio_al_tv.") }?.forEach { file ->
                if (!file.delete()) Log.w(TAG, "No se pudo borrar ${file.name}")
            }
        }
    }

    internal fun flushForTest() {
        writer.submit {}.get()
    }

    private fun writeAtomically(dir: File, payload: String) {
        dir.mkdirs()
        val target = File(dir, REPORT_FILE)
        val tmp = File.createTempFile("ultimo_envio_al_tv.", ".tmp", dir)
        try {
            tmp.writeText(payload)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        private const val TAG = "CastReportStore"
        internal const val REPORT_FILE = "ultimo_envio_al_tv.txt"
    }
}
