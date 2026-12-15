package ru.liftzip.mail

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID

/** Snapshot external attachments before queueing SMTP, so later edits/removal cannot change a queued letter. */
class QueueFiles(private val context: Context) {
    private val root=File(context.filesDir,"outbox-files")
    fun freeze(draft: ComposeDraft): ComposeDraft {
        val directory=File(root,UUID.randomUUID().toString());var total=0L
        try {
            val files=draft.attachments.mapIndexed{index,file->
                directory.mkdirs()
                val target=File(directory,"$index-"+AttachmentRules.safeName(file.name))
                val input=context.contentResolver.openInputStream(Uri.parse(file.uri))?:error("Не удалось прочитать ${file.name}.")
                val size = input.use { source -> target.outputStream().use { out ->
                    AttachmentRules.copyBounded(source, out, total)
                } }
                total += size
                OutgoingFile(FileProvider.getUriForFile(context,"${context.packageName}.attachments",target).toString(),file.name,file.mime,size,file.contentId)
            }
            return draft.copy(attachments=files)
        }catch(e: Exception){directory.deleteRecursively();throw e}
    }
    /** Only app-owned queue URIs are removable; an external document is never a cleanup target. */
    fun removeUris(uris: Set<String>) {
        uris.forEach{text->runCatching {
            val uri=Uri.parse(text)
            if(uri.authority!="${context.packageName}.attachments" || uri.pathSegments.firstOrNull()!="queued-attachments")return@runCatching
            val file=File(root,uri.pathSegments.drop(1).joinToString("/")).canonicalFile
            if(!file.path.startsWith(root.canonicalPath+File.separator))return@runCatching
            if(file.isFile)file.delete()
            val directory=file.parentFile
            if(directory!=null && directory!=root && directory.list()?.isEmpty()==true)directory.delete()
        }}
    }

}
