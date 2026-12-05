package ru.liftzip.mail

object InboxPaging {
    const val PAGE_SIZE = 100

    // A search can find an isolated UID years before the oldest contiguous history page.
    internal fun oldestWindowUid(sameFolder: List<MailItem>, role: FolderRole, size: Int = PAGE_SIZE): Long? =
        sameFolder.asSequence().filter { !it.searchOnly && (role != FolderRole.INBOX || it.localFolder == "inbox") }
            .map{it.uid}.sortedDescending().take(size).lastOrNull()

    fun latest(count: Int, size: Int = PAGE_SIZE): IntRange? = if (count <= 0) null else (count - size.coerceAtLeast(1) + 1).coerceAtLeast(1)..count

    fun older(oldestLoadedSequence: Int, size: Int = PAGE_SIZE): IntRange? = if (oldestLoadedSequence <= 1) null
        else (oldestLoadedSequence - size.coerceAtLeast(1)).coerceAtLeast(1)..(oldestLoadedSequence - 1)
}
