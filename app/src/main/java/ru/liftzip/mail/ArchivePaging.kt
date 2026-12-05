package ru.liftzip.mail

import org.json.JSONObject

/** Include an archived inbox header that exists only as an unread-cache row in the recent list.
 * Materialized inbox/sent/draft rows retain their own IDs and pending local edits. */
private fun archiveFolderSelection(accountCount: Int,path: String?): String {
    val placeholders = List(accountCount) { "?" }.joinToString(",")
    return """FROM archive_folders f JOIN archive_entries e USING(account_id,path)
        WHERE f.account_id IN ($placeholders) AND ${if(path==null)"f.role=?" else "f.path=?"}
        AND e.header IS NOT NULL
        AND NOT EXISTS(SELECT 1 FROM messages m WHERE m.archive_key=e.message_id AND m.folder!='unread-cache')
        AND NOT EXISTS(SELECT 1 FROM messages d WHERE d.folder='drafts' AND d.source_draft_id=e.message_id)"""
}

internal fun LocalStore.archiveInboxIds(accountIds: Set<String>): Set<String> {
    if(accountIds.isEmpty())return emptySet()
    val sql="SELECT e.message_id " + archiveFolderSelection(accountIds.size,null)
    return readableDatabase.rawQuery(sql,(accountIds.toList()+FolderRole.INBOX.name).toTypedArray()).use { c ->
        buildSet { while(c.moveToNext())add(c.getString(0)) }
    }
}

internal fun LocalStore.archiveInboxRows(accountIds: Set<String>,after: LocalInboxCursor?,limit: Int): List<MailItem> =
    archiveFolderRows(accountIds,FolderRole.INBOX,null,after,limit)

internal fun LocalStore.archiveFolderRows(
    accountIds: Set<String>,role: FolderRole?,path: String?,after: LocalInboxCursor?,limit: Int
): List<MailItem> {
    if(accountIds.isEmpty()) return emptyList()
    require(limit>0)
    val args=accountIds.toMutableList()
    args.add(path ?: requireNotNull(role).name)
    val cursorClause=if(after==null)"" else {
        args.add(after.date.toString())
        args.add(after.date.toString())
        args.add(after.id)
        " AND e.date<=? AND (e.date<? OR e.message_id<?)"
    }
    args.add(limit.toString())
    // Sort bounded keys before projecting JSON; older Android versions use a small cursor window.
    val sql="""SELECT e.header,e.unread,e.starred,page.role FROM (
        SELECT e.docid,e.date,e.message_id,f.role ${archiveFolderSelection(accountIds.size,path)}$cursorClause
        ORDER BY e.date DESC,e.message_id DESC LIMIT ?
    ) page JOIN archive_entries e ON e.docid=page.docid ORDER BY page.date DESC,page.message_id DESC"""
    return readableDatabase.rawQuery(sql,args.toTypedArray()).use { c ->
        buildList {
            while(c.moveToNext())add(decodeMessage(JSONObject(c.getString(0)),preview=true).copy(
                unread=c.getInt(1)!=0,starred=c.getInt(2)!=0,localFolder=FolderRules.local(FolderRole.valueOf(c.getString(3)))))
        }
    }
}
