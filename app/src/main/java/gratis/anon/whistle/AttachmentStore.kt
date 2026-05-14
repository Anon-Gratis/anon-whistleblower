package gratis.anon.whistle

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Local staging area for files the user has attached but not yet submitted.
 *
 * Files live in `cacheDir/attachments/` so they're not visible to other apps,
 * not backed up (per [AndroidManifest] dataExtractionRules), and easy to nuke
 * on PANIC. We hold an in-memory list of [Entry] records so the UI knows what
 * to show; on process death the cache directory survives but the list does
 * not — that's intentional. The user re-attaches if they back out.
 *
 * For image MIME types we run [ExifStripper] before the file lands here, so
 * what we hold on disk is already metadata-clean.
 */
class AttachmentStore(private val context: Context) {

    data class Entry(
        val id: String,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val file: File,
        val exifStripped: Boolean,
        val voiceDistorted: Boolean = false,
    )

    private val rootDir: File by lazy {
        File(context.cacheDir, "attachments").apply { mkdirs() }
    }

    private val entries = mutableListOf<Entry>()

    fun snapshot(): List<Entry> = entries.toList()

    /**
     * Copies the contents of [src] into our cache directory. If the file is
     * an image type, EXIF (incl. GPS) is stripped before save. Returns the
     * created Entry, or null on failure.
     *
     * The displayName / mime / size are queried from the SAF provider where
     * possible; falls back to URI heuristics otherwise.
     */
    fun ingest(src: Uri): Entry? {
        val meta = queryMeta(src)
        val ext = guessExtension(meta.displayName, meta.mimeType)
        val id = UUID.randomUUID().toString()
        val out = File(rootDir, "$id$ext")
        val isImage = meta.mimeType.startsWith("image/")

        try {
            context.contentResolver.openInputStream(src).use { input ->
                requireNotNull(input) { "ContentResolver returned null InputStream for $src" }
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
        } catch (t: Throwable) {
            Log.e(AnonWhistleApp.TAG, "attachment ingest failed for $src", t)
            out.delete()
            return null
        }

        var stripped = false
        if (isImage) {
            stripped = ExifStripper.stripInPlace(out)
        }

        val entry = Entry(
            id = id,
            displayName = meta.displayName,
            mimeType = meta.mimeType,
            sizeBytes = out.length(),
            file = out,
            exifStripped = stripped,
        )
        entries.add(entry)
        return entry
    }

    fun remove(id: String) {
        val idx = entries.indexOfFirst { it.id == id }
        if (idx < 0) return
        entries[idx].file.delete()
        entries.removeAt(idx)
    }

    /** Best-effort scrub of every file we've staged. Called by PANIC. */
    fun wipe() {
        entries.forEach { runCatching { it.file.delete() } }
        entries.clear()
        // Belt + suspenders: nuke any orphans the list lost track of.
        rootDir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    /** Add a programmatically-produced file (e.g. recorded audio from Phase 4). */
    fun ingestRawFile(
        file: File,
        displayName: String,
        mimeType: String,
        voiceDistorted: Boolean = false,
    ): Entry {
        val entry = Entry(
            id = UUID.randomUUID().toString(),
            displayName = displayName,
            mimeType = mimeType,
            sizeBytes = file.length(),
            file = file,
            exifStripped = false,
            voiceDistorted = voiceDistorted,
        )
        entries.add(entry)
        return entry
    }

    private data class Meta(val displayName: String, val mimeType: String, val size: Long)

    private fun queryMeta(uri: Uri): Meta {
        val cr = context.contentResolver
        var name = "attachment"
        var size = 0L
        try {
            cr.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) name = c.getString(nameIdx)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
                }
            }
        } catch (_: Throwable) { /* ignore — fall back to defaults */ }
        val mime = cr.getType(uri) ?: guessMimeFromName(name)
        return Meta(name, mime, size)
    }

    private fun guessMimeFromName(name: String): String {
        val dot = name.lastIndexOf('.').takeIf { it >= 0 } ?: return "application/octet-stream"
        return when (name.substring(dot + 1).lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heif"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    private fun guessExtension(name: String, mime: String): String {
        val dot = name.lastIndexOf('.')
        if (dot >= 0 && dot < name.length - 1) return name.substring(dot)
        return when (mime) {
            "image/jpeg" -> ".jpg"
            "image/png" -> ".png"
            "image/gif" -> ".gif"
            "image/webp" -> ".webp"
            "image/heif" -> ".heic"
            "application/pdf" -> ".pdf"
            "text/plain" -> ".txt"
            "audio/wav" -> ".wav"
            "audio/mpeg" -> ".mp3"
            "audio/ogg" -> ".ogg"
            else -> ".bin"
        }
    }
}
