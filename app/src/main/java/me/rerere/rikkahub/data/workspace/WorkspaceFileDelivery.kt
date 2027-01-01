package me.rerere.rikkahub.data.workspace

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.annotation.StringRes
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.utils.reportExportFailure
import me.rerere.rikkahub.utils.writeUriViaTempFile
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/** Metadata returned without loading the file into memory. */
data class WorkspaceFileInfo(
    val reference: WorkspaceFileReference,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String,
)

private class UnavailableWorkspaceFile : FileNotFoundException()
private class WorkspaceFileTooLarge : IOException()

// The source may grow after stat. Limit the bytes actually written, including bulk writes.
private class LimitedCacheStream(output: OutputStream, private var remaining: Long) : FilterOutputStream(output) {
    private fun reserve(count: Int) {
        if (count > remaining) throw WorkspaceFileTooLarge()
        remaining -= count
    }

    override fun write(b: Int) {
        reserve(1)
        out.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        reserve(len)
        out.write(b, off, len)
    }
}

@StringRes
internal fun Exception.workspaceFileError(): Int = when (this) {
    is UnavailableWorkspaceFile -> R.string.chat_workspace_file_unavailable
    is WorkspaceFileTooLarge -> R.string.chat_workspace_file_too_large
    else -> R.string.chat_workspace_file_delivery_failed
}

// Multiple messages and Markdown links may be visible at once. Share the budget across them.
private val inspectionPermits = Semaphore(3)

internal suspend fun inspectWorkspaceFile(
    reference: WorkspaceFileReference,
    preview: Boolean = false,
    readSize: suspend () -> Long?,
): WorkspaceFileInfo? {
    val size = try {
        try {
            inspectionPermits.withPermit { readSize() }
        } catch (error: IOException) {
            // A reconnect can recover a preview. Never hold a permit during backoff or retry a missing file.
            if (!preview || error is FileNotFoundException) return null
            delay(1_000)
            inspectionPermits.withPermit { readSize() }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    } ?: return null
    return WorkspaceFileInfo(
        reference = reference,
        name = reference.path.substringAfterLast('/'),
        sizeBytes = size,
        mimeType = WorkspaceFileDelivery.mimeTypeFor(reference.path),
    )
}

/**
 * The single file-delivery boundary used by Markdown links and assistant file cards.
 * Every operation resolves through WorkspaceRepository, so local and SSH workspaces
 * share the same path validation and streaming export implementation.
 */
class WorkspaceFileDelivery(
    private val repository: WorkspaceRepository,
) {
    suspend fun inspect(
        workspaceId: String,
        reference: WorkspaceFileReference,
        preview: Boolean = false,
    ): WorkspaceFileInfo? =
        inspectWorkspaceFile(reference, preview) {
            val path = reference.path
            val layout = repository.layout(workspaceId) ?: return@inspectWorkspaceFile null
            if (layout.resolveDeliveryPath(path) != path) return@inspectWorkspaceFile null
            repository.absoluteFileSize(workspaceId, path)
        }

    private suspend fun requireAvailable(workspaceId: String, reference: WorkspaceFileReference): WorkspaceFileInfo =
        inspect(workspaceId, reference) ?: throw UnavailableWorkspaceFile()

    suspend fun writeTo(workspaceId: String, reference: WorkspaceFileReference, output: OutputStream) {
        requireAvailable(workspaceId, reference)
        repository.exportAbsoluteFile(workspaceId, reference.path, output)
    }

    suspend fun saveToUri(
        context: Context,
        workspaceId: String,
        reference: WorkspaceFileReference,
        uri: Uri,
    ) {
        context.contentResolver.writeUriViaTempFile(uri, context.cacheDir) { output ->
            writeTo(workspaceId, reference, output)
        }
    }

    suspend fun open(context: Context, workspaceId: String, reference: WorkspaceFileReference) {
        val info = requireAvailable(workspaceId, reference)
        val uri = contentUri(context, workspaceId, info)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, info.mimeType)
        context.launchChooser(intent)
    }

    suspend fun share(context: Context, workspaceId: String, reference: WorkspaceFileReference) {
        val info = requireAvailable(workspaceId, reference)
        val uri = contentUri(context, workspaceId, info)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = info.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
        }
        context.launchChooser(intent)
    }

    private fun Context.launchChooser(intent: Intent) {
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Delivery uses the application context so a slow export cannot retain a destroyed Activity.
        startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private suspend fun contentUri(context: Context, workspaceId: String, info: WorkspaceFileInfo): Uri =
        withContext(Dispatchers.IO) {
            val path = info.reference.path
            provideFile(
                info = info,
                local = repository.resolveAbsoluteFile(workspaceId, path),
                cacheDir = File(context.cacheDir, CACHE_DIR),
                uriForFile = { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) },
                export = { repository.exportAbsoluteFile(workspaceId, path, it) },
            )
        }

    companion object {
        const val CACHE_DIR = "workspace_delivery"
        const val MAX_CACHE_BYTES = 256L * 1024 * 1024
        const val CACHE_MAX_AGE_MILLIS = 24L * 60 * 60 * 1000

        /** A mounted file can be readable by the app but outside every configured FileProvider root. */
        internal suspend fun <T> provideFile(
            info: WorkspaceFileInfo,
            local: File?,
            cacheDir: File,
            uriForFile: (File) -> T,
            maxCacheBytes: Long = MAX_CACHE_BYTES,
            export: suspend (OutputStream) -> Unit,
        ): T {
            if (local != null) {
                if (!local.isFile) throw UnavailableWorkspaceFile()
                try {
                    return uriForFile(local)
                } catch (_: IllegalArgumentException) {
                    // Keep the provider roots narrow and use the same cache path as SSH.
                }
            }
            if (info.sizeBytes > maxCacheBytes) throw WorkspaceFileTooLarge()
            cacheDir.mkdirs()
            cleanupCache(cacheDir)
            val ext = info.name.substringAfterLast('.', "").takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) }
            val file = File(cacheDir, "workspace_${UUID.randomUUID()}.${ext ?: "bin"}")
            try {
                file.outputStream().use { export(LimitedCacheStream(it, maxCacheBytes)) }
                return uriForFile(file)
            } catch (error: Throwable) {
                file.delete()
                // SFTP may wrap the output stream's exception in a transport exception.
                val cause = error.cause
                if (error !is CancellationException && cause is WorkspaceFileTooLarge) throw cause
                throw error
            }
        }

        fun cleanupCache(cacheDir: File, now: Long = System.currentTimeMillis()) {
            cacheDir.listFiles()?.forEach { file ->
                if (now - file.lastModified() > CACHE_MAX_AGE_MILLIS) file.delete()
            }
        }

        fun mimeTypeFor(path: String): String {
            val extension = path.substringAfterLast('.', "").lowercase()
            return FALLBACK_MIME_TYPES[extension]
                ?: runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) }.getOrNull()
                ?: "application/octet-stream"
        }

        private val FALLBACK_MIME_TYPES = mapOf(
            "csv" to "text/csv",
            "md" to "text/markdown",
            "markdown" to "text/markdown",
            "json" to "application/json",
            "xml" to "application/xml",
            "yaml" to "application/yaml",
            "yml" to "application/yaml",
            "pdf" to "application/pdf",
            "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "xls" to "application/vnd.ms-excel",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        )
    }
}

// SSH delivery can outlive the message's composition or the chat page. Cancellation of AppScope still propagates.
internal fun AppScope.launchWorkspaceDelivery(onFailure: (Exception) -> Unit, action: suspend () -> Unit) = launch {
    reportExportFailure(onFailure, action)
}
