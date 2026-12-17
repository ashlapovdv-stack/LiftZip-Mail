package ru.liftzip.mail

internal fun responseSubject(subject: String, kind: String): String {
    val prefix = if (kind == "reply") "Re:" else "Fwd:"
    return if (subject.startsWith(prefix, true)) subject else "$prefix $subject"
}

/** New replies have generated headers and sometimes a worker preparing the quoted images.
 * Neither is an edit. A reopened draft already has a timestamp or a server origin. */
internal fun ComposeDraft.shouldSaveOnExit(): Boolean {
    if (timestamp != 0L || sourceDraftId != null || previousDeliveryUncertain ||
        attachments.isNotEmpty() || cc.isNotBlank() || bcc.isNotBlank() || ComposerHtml.hasContent(this)) return true
    val original = quote
    if (original == null) return subject.isNotBlank() || to.isNotBlank() || forwarding != null
    if (original.kind != "reply" || responseKind != "reply" || original.messageId != responseTo) return true
    return !quoteIncluded || accountId != original.accountId ||
        to != ReplyHeaders.recipient(original.sourceMessage()) || subject != responseSubject(original.subject, "reply")
}
