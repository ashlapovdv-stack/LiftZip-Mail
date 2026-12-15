package ru.liftzip.mail

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class SharedDraft(val draft: ComposeDraft, val errors: List<String>)

/** Never retain the sender's URI as a draft attachment. Only our FileProvider can reopen a copy. */
internal class SharedDrafts(private val context: Context) {
    private val resolver = context.contentResolver
    private val root = File(context.filesDir, "draft-files")
    private val authority = context.packageName + ".attachments"

    companion object {
        fun accepts(intent: Intent) = when (intent.action) {
            Intent.ACTION_SENDTO -> intent.scheme == "mailto"
            Intent.ACTION_SEND_MULTIPLE -> intent.type != null
            else -> false
        }
    }

    private fun fields(intent: Intent, sender: String): ComposeDraft {
        // mailto is opaque, and a literal '+' is not a space.
        val encoded = if (intent.action == Intent.ACTION_SENDTO) intent.data?.encodedSchemeSpecificPart.orEmpty() else ""
        val query = encoded.substringAfter('?', "").split('&').associate {
            Uri.decode(it.substringBefore('=')).orEmpty().lowercase() to Uri.decode(it.substringAfter('=', ""))
        }
        val addresses = intent.getStringArrayExtra(Intent.EXTRA_EMAIL)?.filter { it.isNotBlank() }
        val to = addresses?.joinToString(", ") ?: Uri.decode(encoded.substringBefore('?')).orEmpty().ifBlank { query["to"].orEmpty() }
        return ComposeDraft(accountId=sender, to=to,
            subject=intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: query["subject"].orEmpty(),
            body=intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: query["body"].orEmpty())
    }

    suspend fun read(intent: Intent, sender: String): SharedDraft {
        val id = UUID.randomUUID().toString()
        try {
            return withContext(Dispatchers.IO) {
                val draft = fields(intent, sender).copy(id=id)
                if (intent.action != Intent.ACTION_SEND_MULTIPLE) return@withContext SharedDraft(draft, emptyList())
                val sources = linkedSetOf<Uri>()
                val errors = mutableListOf<String>()
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { sources.addAll(it) }
                intent.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { sources.add(it) }
                }
                if (sources.isEmpty()) errors.add("Приложение не передало доступных файлов.")
                val files = mutableListOf<OutgoingFile>()
                val directory = File(root, id)
                var total = 0L
                for ((index, uri) in sources.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    var name = uri.lastPathSegment?.let(AttachmentRules::safeName) ?: "Файл №${index+1}"
                    var partial: File? = null
                    try {
                        // Do not turn Mail's own privileges (contacts or private providers) into attachments.
                        if (uri.scheme != "content" || uri.authority == authority ||
                            context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED)
                            throw SecurityException()
                        var reported: Long? = null
                        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                val label = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                val length = c.getColumnIndex(OpenableColumns.SIZE)
                                if (label >= 0) c.getString(label)?.takeIf { it.isNotBlank() }?.let {
                                    name = it.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\p{Cntrl}]"), "_")
                                }
                                if (length >= 0 && !c.isNull(length)) reported = c.getLong(length)
                            }
                        }
                        reported?.let { AttachmentRules.checkSize(it, total) }
                        val mime = AttachmentRules.mime(name, resolver.getType(uri).orEmpty())
                        if (!directory.isDirectory && !directory.mkdirs()) throw IOException()
                        val target = File(directory, "$index-" + AttachmentRules.safeName(name).takeLast(60))
                        partial = target
                        val input = resolver.openInputStream(uri) ?: throw IOException()
                        val job = currentCoroutineContext()
                        val size = input.use { source -> target.outputStream().use { out ->
                            AttachmentRules.copyBounded(source, out, total) { job.ensureActive() }
                        } }
                        if (reported != null && reported!! > size) throw IOException()
                        val stored = FileProvider.getUriForFile(context, authority, target, name)
                        files.add(OutgoingFile(stored.toString(), name, mime, size))
                        partial = null
                        total += size
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val reason = when (e) {
                            is AttachmentRules.SizeExceeded -> e.message
                            is SecurityException -> "нет доступа к файлу"
                            else -> "не удалось прочитать или сохранить файл"
                        }
                        errors.add("$name — $reason")
                    } finally {
                        partial?.delete()
                    }
                }
                SharedDraft(draft.copy(attachments=files), errors)
            }
        } catch (e: Exception) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { discard(id) }
            throw e
        }
    }

    /** Delete only files belonging to a locally generated draft, after committing its new state. */
    fun discard(id: String, keep: List<OutgoingFile> = emptyList()) {
        if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return
        val directory = File(root, id)
        val entries = directory.listFiles() ?: return
        val retained = keep.mapTo(mutableSetOf()) { Uri.parse(it.uri).lastPathSegment }
        entries.filter { it.name !in retained }.forEach { it.delete() }
        directory.delete()
    }
}
