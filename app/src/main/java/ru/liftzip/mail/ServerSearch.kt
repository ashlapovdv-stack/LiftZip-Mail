package ru.liftzip.mail

import org.eclipse.angus.mail.iap.Argument
import org.eclipse.angus.mail.imap.protocol.IMAPProtocol
import org.eclipse.angus.mail.imap.protocol.IMAPResponse

internal const val SEARCH_PAGE_SIZE = 60

internal data class MailboxQuery(val text: String = "", val accountId: String? = null, val scope: MailFolder = MailFolder.INBOX,
    val limit: Int = SEARCH_PAGE_SIZE, val attempt: Int = 0)

internal data class SearchFolderPage(
    val folder: ServerFolder, val validity: Long, val messages: List<MailItem>, val hasMore: Boolean
)

/** UID SEARCH keeps the matches stable across expunges. Send operands through Angus's IMAP encoder. */
internal fun searchUids(protocol: IMAPProtocol, terms: List<String>, scope: MailFolder = MailFolder.INBOX, uidRange: String? = null): LongArray {
    require(terms.isNotEmpty() && terms.none(String::isBlank))
    val args = Argument()
    if (!protocol.supportsUtf8() && terms.any { word -> word.any { it.code > 127 } }) {
        args.writeAtom("CHARSET").writeAtom("UTF-8")
    }
    args.writeAtom("UNDELETED")
    if(uidRange!=null)args.writeAtom("UID").writeAtom(uidRange)
    when (scope) {
        MailFolder.UNREAD -> args.writeAtom("UNSEEN")
        MailFolder.STARRED -> args.writeAtom("FLAGGED")
        else -> Unit
    }
    for (term in terms) args.writeAtom("TEXT").writeString(term, Charsets.UTF_8)
    val responses = protocol.command("UID SEARCH", args)
    val result = responses.last()
    val uids = mutableListOf<Long>()
    if (result.isOK) {
        for ((i, response) in responses.withIndex()) {
            if (response !is IMAPResponse || !response.keyEquals("SEARCH")) continue
            var uid = response.readLong()
            while (uid > 0) {
                uids.add(uid)
                uid = response.readLong()
            }
            responses[i] = null
        }
    }
    protocol.notifyResponseHandlers(responses)
    protocol.handleResult(result)
    return uids.toLongArray()
}
