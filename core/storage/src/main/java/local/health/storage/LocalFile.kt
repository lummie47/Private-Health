package local.health.storage

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract

private const val localProvider="com.android.externalstorage.documents"

fun Context.hasPrimaryFileProvider(): Boolean {
    val flags=PackageManager.ComponentInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY.toLong())
    return packageManager.resolveContentProvider(localProvider,flags)?.exported==true
}

/** Single document on primary storage. Never query a provider chosen by an incoming URI. */
fun Context.isPrimaryDocument(uri: Uri): Boolean {
    if (uri.scheme!="content" || uri.encodedAuthority!=localProvider ||
        uri.encodedQuery!=null || uri.encodedFragment!=null) return false
    val segments=uri.pathSegments
    if (segments.size!=2 || segments[0]!="document" || !segments[1].startsWith("primary:")) return false
    if (uri.encodedPath?.matches(Regex("/document/[^/]+"))!=true) return false
    val relative=segments[1].removePrefix("primary:")
    if (relative.split('/').any { it.isBlank() || it=="." || it==".." || '\\' in it || it.any(Char::isISOControl) })
        return false
    return hasPrimaryFileProvider() &&
        DocumentsContract.isDocumentUri(this,uri) && DocumentsContract.getDocumentId(uri)==segments[1]
}

internal fun Context.requireLocal(uri: Uri) {
    require(isPrimaryDocument(uri))
}

enum class ArchiveAction { CREATE, CHECK, RESTORE }

fun Context.archive(uri: Uri, password: ByteArray, action: ArchiveAction): Int {
    try {
        requireLocal(uri)
        val vault = Vault.open(this)
        if (action == ArchiveAction.CREATE) {
            val checkKey = password.copyOf()
            try {
                val count = requireNotNull(contentResolver.openFileDescriptor(uri, "rw")).use { descriptor ->
                    check(descriptor.statSize == 0L)
                    android.os.ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use {
                        vault.writeArchive(it,password)
                    }
                }
                val actual = requireNotNull(contentResolver.openInputStream(uri)).use {
                    vault.readArchive(it,checkKey,false)
                }
                check(actual == count)
                return count
            } finally { checkKey.fill(0) }
        }
        return requireNotNull(contentResolver.openInputStream(uri)).use {
            vault.readArchive(it,password,action==ArchiveAction.RESTORE)
        }
    } finally { password.fill(0) }
}

fun Context.saveCsv(uri: Uri, edits: Boolean = false): Int =
    writeLocalReport(uri) {
        if (edits) Vault.open(this).exportEdits(it) else Vault.open(this).exportCsv(it)
    }

fun Context.loadCsv(uri: Uri): Int {
    requireLocal(uri)
    return requireNotNull(contentResolver.openInputStream(uri)).bufferedReader(Charsets.UTF_8).use {
        Vault.open(this).importCsv(it)
    }
}

/** CSV reports contain only machine values. Free-form journal text uses escaped JSON. */
fun Context.writeLocalReport(uri: Uri, report: (java.io.Writer) -> Int): Int {
    requireLocal(uri)
    return writeEmptyReport(requireNotNull(contentResolver.openFileDescriptor(uri,"rw")),report)
}

/** CreateDocument normally returns an empty local file. Never truncate an existing document.
 * The same descriptor is checked and written. Reject unknown sizes, including pipes. */
internal fun writeEmptyReport(file: android.os.ParcelFileDescriptor, report: (java.io.Writer) -> Int): Int {
    file.use {
        check(it.statSize==0L)
        return android.os.ParcelFileDescriptor.AutoCloseOutputStream(it)
            .bufferedWriter(Charsets.UTF_8).use(report)
    }
}
