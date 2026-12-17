package com.vrlizate.native_plugin

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.ConcurrentHashMap

/**
 * Zero-copy Android Storage Access Framework (`content://`) file-descriptor
 * bridge for `.vrlz` / `.vrlw` archives (`fd:<n>/<displayName>`).
 *
 * Avoids copying large multi-world `.vrlz` v2 bundles into internal sandbox
 * storage: opens a read-only [ParcelFileDescriptor], duplicates it with
 * `F_DUPFD_CLOEXEC`, verifies seekable regular-file semantics (`lseek`), and
 * tracks open descriptors for deterministic cleanup on engine teardown.
 */
class VrSafDescriptorPlugin(
    private val activity: Activity,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler {
    private val channel = MethodChannel(messenger, CHANNEL_NAME)
    private val openFds = ConcurrentHashMap<Int, String>()
    private var pendingPickResult: MethodChannel.Result? = null
    private var pendingPersistPermission: Boolean = true

    init {
        channel.setMethodCallHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "openContentUriFd" -> {
                val rawUri = call.argument<String>("uri")?.trim()
                val persist = call.argument<Boolean>("persistPermission") ?: false
                if (rawUri.isNullOrEmpty()) {
                    result.error("invalid_uri", "Content URI must not be empty.", null)
                    return
                }
                openUriToResult(Uri.parse(rawUri), persist, result)
            }
            "pickDocumentFd" -> {
                if (pendingPickResult != null) {
                    result.error("picker_busy", "Another SAF document picker is active.", null)
                    return
                }
                pendingPersistPermission = call.argument<Boolean>("persistPermission") ?: true
                pendingPickResult = result
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                        )
                    }
                    @Suppress("DEPRECATION")
                    activity.startActivityForResult(intent, REQUEST_PICK_VRLZ_FD)
                } catch (e: Exception) {
                    pendingPickResult = null
                    result.error("picker_failed", e.message, null)
                }
            }
            "closeFd" -> {
                val fd = call.argument<Int>("fd")
                if (fd == null || fd < 0) {
                    result.success(false)
                    return
                }
                result.success(closeTrackedFd(fd))
            }
            else -> result.notImplemented()
        }
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_PICK_VRLZ_FD) return false
        val callback = pendingPickResult ?: return true
        pendingPickResult = null
        if (resultCode != Activity.RESULT_OK) {
            callback.success(null)
            return true
        }
        val uri = data?.data
        if (uri == null) {
            callback.success(null)
            return true
        }
        openUriToResult(uri, pendingPersistPermission, callback)
        return true
    }

    private fun openUriToResult(
        uri: Uri,
        persistPermission: Boolean,
        result: MethodChannel.Result,
    ) {
        if (uri.scheme != "content") {
            result.error("unsupported_scheme", "Only content:// URIs are accepted.", null)
            return
        }
        val resolver = activity.contentResolver
        if (persistPermission) {
            try {
                resolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // Ephemeral provider grants do not always support persistence; continue.
            }
        }
        val displayName = sanitizeDisplayName(queryDisplayName(uri) ?: uri.lastPathSegment)
        var pfd: ParcelFileDescriptor? = null
        try {
            pfd = resolver.openFileDescriptor(uri, "r")
            if (pfd == null) {
                result.error("open_failed", "ContentProvider returned null descriptor.", null)
                return
            }
            val size = Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_END)
            if (size <= 0L) {
                result.error("unseekable_fd", "SAF document is empty or not seekable.", null)
                return
            }
            Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_SET)
            val dupFd = Os.fcntlInt(pfd.fileDescriptor, OsConstants.F_DUPFD_CLOEXEC, 0)
            openFds[dupFd] = displayName
            result.success(
                mapOf(
                    "spec" to "fd:$dupFd/$displayName",
                    "fd" to dupFd,
                    "size" to size,
                    "name" to displayName,
                    "uri" to uri.toString(),
                ),
            )
        } catch (e: Exception) {
            result.error("saf_fd_error", e.message ?: "Could not open SAF descriptor.", null)
        } finally {
            try {
                pfd?.close()
            } catch (_: Exception) {}
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            activity.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeDisplayName(raw: String?): String {
        if (raw.isNullOrBlank()) return "archive.vrlz"
        val leaf = raw.replace('\\', '/').substringAfterLast('/').trim()
        val cleaned = leaf.replace(Regex("[\\x00-\\x1F\\x7F]"), "_")
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return "archive.vrlz"
        return if (cleaned.length > 160) cleaned.take(160) else cleaned
    }

    private fun closeTrackedFd(fd: Int): Boolean {
        val removed = openFds.remove(fd) ?: return false
        return try {
            ParcelFileDescriptor.adoptFd(fd).close()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun dispose() {
        channel.setMethodCallHandler(null)
        pendingPickResult?.error("disposed", "Activity destroyed.", null)
        pendingPickResult = null
        val fds = openFds.keys().toList()
        openFds.clear()
        for (fd in fds) {
            try {
                ParcelFileDescriptor.adoptFd(fd).close()
            } catch (_: Exception) {}
        }
    }

    companion object {
        private const val CHANNEL_NAME = "vrlizate/saf_fd"
        const val REQUEST_PICK_VRLZ_FD = 49217
    }
}
