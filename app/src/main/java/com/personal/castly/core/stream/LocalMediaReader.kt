package com.personal.castly.core.stream

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.net.toUri
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/** Fuente buscable por offset de byte para servir archivos de video del teléfono al TV. */
interface LocalMediaSource {
    val sizeBytes: Long
    val mimeType: String
    val displayName: String?
    fun open(offsetBytes: Long): InputStream
}

/** Lectura acotada de subtítulos y videos locales desde URIs `content://` o `file://` (SAF). */
object LocalMediaReader {

    private const val TAG = "LocalMediaReader"
    const val MAX_LOCAL_SUBTITLE_BYTES = 4 * 1024 * 1024
    private val SAFE_EXT = Regex("""^[a-z0-9]{2,4}$""")

    /** Lee y parsea un archivo `.srt` o `.vtt` local hasta [MAX_LOCAL_SUBTITLE_BYTES]; null si no es válido. */
    fun readSubtitleCues(context: Context, uriString: String): List<Subtitles.Cue>? {
        val text = readDownloadedSubtitle(context, uriString)
            ?: readTextBounded(context, uriString, MAX_LOCAL_SUBTITLE_BYTES, "el subtítulo local") ?: return null
        return Subtitles.parse(text).takeIf { it.isNotEmpty() }
    }

    /** Donde quedan los subtítulos que se bajan del buscador. */
    fun subtitleFolder(context: Context) = File(context.filesDir, "subtitulos")

    /** Un `file://` solo vale si es uno de los que bajó el buscador: el resto de los archivos propios no se lee. */
    private fun readDownloadedSubtitle(context: Context, uriString: String): String? {
        val path = runCatching { uriString.toUri() }.getOrNull()?.takeIf { it.scheme.equals("file", ignoreCase = true) }?.path ?: return null
        val file = File(path)
        if (!isInside(file, listOf(subtitleFolder(context))) || !file.isFile || file.length() > MAX_LOCAL_SUBTITLE_BYTES) return null
        return runCatching { Subtitles.decodeBytes(file.readBytes()) }.getOrNull()
    }

    /** Lee un archivo de texto `content://` hasta [maxBytes] y lo decodifica en UTF-8/Windows-1252; null si excede o falla. */
    fun readTextBounded(context: Context, uriString: String, maxBytes: Int, label: String = "el archivo local"): String? {
        val uri = runCatching { uriString.toUri() }.getOrNull() ?: return null
        if (!uri.scheme.equals("content", ignoreCase = true)) return null
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) {
                        Log.w(TAG, "$label supera el tope de $maxBytes bytes")
                        return null
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            } ?: return null
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo leer $label: ${e.message}")
            return null
        }
        return Subtitles.decodeBytes(bytes)
    }

    /** Nombre visible del archivo `content://` o `file://` para mostrar en la UI. */
    fun displayName(context: Context, uriString: String): String? {
        val uri = runCatching { uriString.toUri() }.getOrNull() ?: return null
        val queried = if (uri.scheme.equals("content", ignoreCase = true)) {
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else {
                        null
                    }
                }
            }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return queried ?: uri.lastPathSegment?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** true si [file] está adentro de alguna de [dirs], también a través de un enlace o de `..`. */
    internal fun isInside(file: File, dirs: List<File>): Boolean =
        runCatching { dirs.any { file.canonicalFile.startsWith(it.canonicalFile) } }.getOrDefault(true)

    /** Abre metadatos y acceso por rango a un video `content://` o `file://`; null si no se puede leer. */
    fun openMediaSource(context: Context, uriString: String): LocalMediaSource? {
        val uri = runCatching { uriString.toUri() }.getOrNull() ?: return null
        val appContext = context.applicationContext
        return when {
            uri.scheme.equals("file", ignoreCase = true) -> {
                val path = uri.path ?: return null
                val file = File(path).takeIf { it.isFile && it.canRead() && it.length() > 0L } ?: return null
                // Otra app puede mandar la ruta que quiera: los datos propios (cookies, historial) nunca salen
                val own = listOf(appContext.dataDir, appContext.createDeviceProtectedStorageContext().dataDir)
                if (isInside(file, own)) return null
                val name = file.name
                val mime = mimeForExtension(name) ?: "video/mp4"
                object : LocalMediaSource {
                    override val sizeBytes: Long = file.length()
                    override val mimeType: String = mime
                    override val displayName: String = name
                    override fun open(offsetBytes: Long): InputStream {
                        val fis = FileInputStream(file)
                        if (offsetBytes > 0L) fis.channel.position(offsetBytes)
                        return BufferedInputStream(fis, 64 * 1024)
                    }
                }
            }
            uri.scheme.equals("content", ignoreCase = true) -> {
                val name = displayName(appContext, uriString)
                val size = resolveContentSize(appContext, uri) ?: return null
                if (size <= 0L) return null
                val resolverMime = runCatching { appContext.contentResolver.getType(uri) }.getOrNull()
                    ?.takeIf { it.startsWith("video/", ignoreCase = true) }
                val mime = resolverMime ?: mimeForExtension(name) ?: "video/mp4"
                object : LocalMediaSource {
                    override val sizeBytes: Long = size
                    override val mimeType: String = mime
                    override val displayName: String? = name
                    override fun open(offsetBytes: Long): InputStream = openSeekableContentStream(appContext, uri, offsetBytes)
                }
            }
            else -> null
        }
    }

    private fun resolveContentSize(context: Context, uri: Uri): Long? {
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()?.takeIf { it > 0L }
        if (queried != null) return queried
        val afdSize = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()?.takeIf { it > 0L }
        if (afdSize != null) return afdSize
        return runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        }.getOrNull()?.takeIf { it > 0L }
    }

    private fun openSeekableContentStream(context: Context, uri: Uri, offsetBytes: Long): InputStream {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("No se pudo abrir el descriptor del video")
        return try {
            val fis = FileInputStream(pfd.fileDescriptor)
            if (offsetBytes > 0L) {
                try {
                    fis.channel.position(offsetBytes)
                } catch (_: Exception) {
                    var rem = offsetBytes
                    val scratch = ByteArray(16 * 1024)
                    while (rem > 0L) {
                        val n = fis.read(scratch, 0, minOf(rem, scratch.size.toLong()).toInt())
                        if (n <= 0) break
                        rem -= n
                    }
                }
            }
            object : BufferedInputStream(fis, 64 * 1024) {
                override fun close() {
                    var closeErr: IOException? = null
                    try {
                        super.close()
                    } catch (e: IOException) {
                        closeErr = e
                    } finally {
                        runCatching { pfd.close() }
                    }
                    if (closeErr != null) throw closeErr
                }
            }
        } catch (e: Exception) {
            runCatching { pfd.close() }
            throw e
        }
    }

    /** Conserva permiso de lectura entre reinicios cuando el proveedor SAF lo permite. */
    fun persistReadPermission(context: Context, uri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    internal fun mimeForExtension(filename: String?): String? {
        val ext = filename?.substringAfterLast('.', "")?.lowercase(Locale.ROOT) ?: return null
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "ts", "m2ts" -> "video/mp2t"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            else -> null
        }
    }

    internal fun fileExtensionForMime(mimeType: String?, displayName: String?): String {
        val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        when (cleanMime) {
            "video/x-matroska" -> return "mkv"
            "video/webm" -> return "webm"
            "video/mp2t" -> return "ts"
            "video/quicktime" -> return "mov"
            "video/x-msvideo" -> return "avi"
            "video/mp4" -> return "mp4"
        }
        val ext = displayName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        return if (ext != null && SAFE_EXT.matches(ext)) ext else "mp4"
    }
}
