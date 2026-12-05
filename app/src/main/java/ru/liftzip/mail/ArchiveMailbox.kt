package ru.liftzip.mail

import jakarta.mail.FetchProfile
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.UIDFolder
import org.eclipse.angus.mail.iap.Argument
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.imap.IMAPMessage
import org.eclipse.angus.mail.imap.protocol.FLAGS
import org.eclipse.angus.mail.imap.protocol.FetchResponse
import org.eclipse.angus.mail.imap.protocol.UID

/** A read-only folder on a cancellable connection. Only the selected MIME text parts are read. */
internal class ArchiveMailbox(
    private val reader: IdleConnection, private val folder: IMAPFolder, val validity: Long,
    private val envelope: (Message,Long)->MailItem
) {
    suspend fun inventory(): List<ArchiveUid> = reader.call {
        val rows=ArrayList<ArchiveUid>()
        val received=HashSet<Long>()
        folder.doCommand { protocol ->
            val args=Argument().writeAtom("1:*").writeArgument(Argument().writeAtom("UID").writeAtom("FLAGS"))
            val responses=protocol.command("UID FETCH",args)
            val result=responses.last()
            protocol.handleResult(result)
            for((index,response) in responses.withIndex()) {
                if(response !is FetchResponse)continue
                val uid=response.getItem(UID::class.java) ?: continue
                val flags=requireNotNull(response.getItem(FLAGS::class.java)){"Сервер не вернул признаки письма."}
                check(received.add(uid.uid)){"Список UID папки изменился во время загрузки."}
                if(!flags.contains(Flags.Flag.DELETED)) rows.add(ArchiveUid(uid.uid,!flags.contains(Flags.Flag.SEEN),flags.contains(Flags.Flag.FLAGGED)))
                responses[index]=null
            }
            protocol.notifyResponseHandlers(responses)
            null
        }
        check(received.size==folder.messageCount){"Сервер вернул неполный список писем папки."}
        rows
    }

    suspend fun headers(uids: List<Long>): Map<Long,Message> = reader.call {
        if(uids.isEmpty())return@call emptyMap()
        val messages=folder.getMessagesByUID(uids.toLongArray()).filterNotNull().toTypedArray()
        if(messages.isNotEmpty())folder.fetch(messages, FetchProfile().apply {
            add(UIDFolder.FetchProfileItem.UID)
            add(FetchProfile.Item.ENVELOPE)
            add(FetchProfile.Item.FLAGS)
            add(FetchProfile.Item.CONTENT_INFO)
            add("In-Reply-To")
            add("References")
            add("Reply-To")
            add("Message-ID")
        })
        messages.filterNot { it.isExpunged }.associateBy { folder.getUID(it) }
    }

    suspend fun read(uid: Long, message: Message, check: ()->Unit): MailItem = reader.call {
        check()
        (message as? IMAPMessage)?.setPeek(true)
        val item=envelope(message,uid)
        val budget=MailReadBudget(checkCancelled=check)
        val mail=MimeReader(checkCancelled=budget::check,archiveText=true).read(message)
        item.copy(body=mail.text,htmlBody=mail.html,contentVersion=MailContent.FORMAT_VERSION,attachments=mail.attachments,headers=ReplyHeaders.read(message),
            bcc=HeaderText.addresses(message.getRecipients(Message.RecipientType.BCC)),searchOnly=true)
    }
}
