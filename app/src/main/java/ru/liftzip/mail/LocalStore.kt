package ru.liftzip.mail

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

internal const val LOCAL_INBOX_PAGE_SIZE=40
internal data class LocalInboxCursor(val date: Long,val id: String)
internal data class LocalInboxPage(val items: List<MailItem>,val next: LocalInboxCursor?)
internal fun MailItem.inboxCursor()=LocalInboxCursor(date,id)

class LocalStore(context: Context) : SQLiteOpenHelper(context, "mail-v1.db", null, 6) {
    init { setWriteAheadLoggingEnabled(true) }
    internal val archive=MailArchive(this)
    private val searchBackfillLock=Any()
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE accounts (id TEXT PRIMARY KEY, data TEXT NOT NULL)")
        db.execSQL("CREATE TABLE messages (id TEXT PRIMARY KEY, account_id TEXT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE, folder TEXT NOT NULL, data TEXT NOT NULL, preview TEXT, message_date INTEGER NOT NULL DEFAULT 0, source_draft_id TEXT, search_pending INTEGER NOT NULL DEFAULT 1)")
        createSyncTables(db)
        createPagingIndexes(db)
        MailSearch.create(db)
        MailArchive.create(db)
        upgradeHistory(db)
    }
    private fun createSyncTables(db: SQLiteDatabase) {
        val hasPreview=db.rawQuery("PRAGMA table_info(messages)",null).use{c->var found=false;while(c.moveToNext())if(c.getString(c.getColumnIndexOrThrow("name"))=="preview")found=true;found}
        if(!hasPreview)db.execSQL("ALTER TABLE messages ADD COLUMN preview TEXT")
        db.execSQL("CREATE TABLE IF NOT EXISTS server_folders (account_id TEXT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE, path TEXT NOT NULL, data TEXT NOT NULL, PRIMARY KEY(account_id,path))")
        db.execSQL("CREATE TABLE IF NOT EXISTS mail_actions (id TEXT PRIMARY KEY, account_id TEXT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE, revision INTEGER NOT NULL, data TEXT NOT NULL)")
    }
    private fun createPagingIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS inbox_date ON messages(folder,message_date DESC,id DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS inbox_account_date ON messages(account_id,folder,message_date DESC,id DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS edited_draft ON messages(folder,source_draft_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase,oldVersion: Int,newVersion: Int) {
        if(oldVersion<2)createSyncTables(db)
        if(oldVersion<3 && newVersion>=3) {
            db.execSQL("ALTER TABLE messages ADD COLUMN message_date INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE messages ADD COLUMN source_draft_id TEXT")
            // SQLiteOpenHelper already wraps this migration. Walk primary keys in batches
            // so full legacy message content is never collected into a single list.
            var after: String?=null
            while(true) {
                val batch=db.query("messages",arrayOf("id","COALESCE(preview,data)"),after?.let{"id>?"},after?.let{arrayOf(it)},null,null,"id","200").use{cursor->
                    buildList {
                        while(cursor.moveToNext()) {
                            val row=JSONObject(cursor.getString(1))
                            add(Triple(cursor.getString(0),row.getLong("date"),draftSource(row)))
                        }
                    }
                }
                if(batch.isEmpty())break
                for((id,date,source) in batch)db.update("messages",ContentValues().apply{
                    put("message_date",date)
                    put("source_draft_id",source)
                },"id=?",arrayOf(id))
                after=batch.last().first
            }
            createPagingIndexes(db)
            db.execSQL("DROP INDEX IF EXISTS message_account")
        }
        if(oldVersion<4 && newVersion>=4) {
            db.execSQL("ALTER TABLE messages ADD COLUMN search_pending INTEGER NOT NULL DEFAULT 1")
            MailSearch.create(db)
        }
        if(oldVersion<5 && newVersion>=5)MailArchive.create(db)
        if(oldVersion<6 && newVersion>=6)upgradeHistory(db)
    }

    private fun upgradeHistory(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN archive_key TEXT")
        db.execSQL("ALTER TABLE messages ADD COLUMN archive_path TEXT")
        // Sent copies can retain their original local draft id. Preserve that id for pending
        // actions and resolve the canonical server identity through a separate indexed column.
        db.compileStatement("UPDATE messages SET archive_key=?,archive_path=? WHERE id=?").use { update ->
            db.rawQuery("""SELECT id,COALESCE(preview,data) FROM messages
                WHERE folder IN ('inbox','unread-cache') OR folder LIKE 'remote-%' ORDER BY id""",null).use { c ->
                while(c.moveToNext()) {
                    val row=JSONObject(c.getString(1))
                    val uid=row.getLong("uid")
                    val validity=row.getLong("validity")
                    if(uid<=0 || validity<=0)continue
                    val path=row.getString("remoteFolder")
                    update.bindString(1,FolderRules.id(row.getString("account"),path,validity,uid))
                    update.bindString(2,path)
                    update.bindString(3,c.getString(0))
                    update.executeUpdateDelete()
                }
            }
        }
        db.execSQL("CREATE INDEX message_archive_key ON messages(archive_key) WHERE archive_key IS NOT NULL")
        db.execSQL("CREATE INDEX message_archive_folder ON messages(account_id,archive_path) WHERE archive_path IS NOT NULL")
        MailArchive.upgradeHistory(db)
    }
    private fun draftSource(row: JSONObject)=row.optString("sourceDraftId").takeIf{it.isNotBlank() && it!="null"}

    @Synchronized fun folders(): List<ServerFolder> = readableDatabase.rawQuery("SELECT data FROM server_folders",null).use{c->buildList{while(c.moveToNext())add(folderFromJson(JSONObject(c.getString(0))))}}
    @Synchronized fun putFolders(items: List<ServerFolder>) {
        val db=writableDatabase;db.beginTransaction()
        try{items.forEach{putFolder(db,it)};db.setTransactionSuccessful()}finally{db.endTransaction()}
    }
    private fun putFolder(db: SQLiteDatabase, folder: ServerFolder) {
        db.replaceOrThrow("server_folders", null, ContentValues().apply {
            put("account_id", folder.accountId)
            put("path", folder.path)
            put("data", folder.json().toString())
        })
    }
    @Synchronized fun replaceFolders(accountId: String,items: List<ServerFolder>,obsolete: Set<String>) {
        val db=writableDatabase
        db.beginTransaction()
        try {
            db.delete("server_folders","account_id=?",arrayOf(accountId))
            items.forEach{putFolder(db,it)}
            obsolete.forEach{db.delete("messages","account_id=? AND id=?",arrayOf(accountId,it))}
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    @Synchronized fun compact(){writableDatabase.execSQL("VACUUM")}
    @Synchronized fun actions(): List<MailAction> = readableDatabase.rawQuery("SELECT data FROM mail_actions ORDER BY rowid",null).use{c->buildList{while(c.moveToNext())add(actionFromJson(JSONObject(c.getString(0))))}}
    @Synchronized fun action(id: String): MailAction? = readableDatabase.rawQuery("SELECT data FROM mail_actions WHERE id=?",arrayOf(id)).use{c->if(c.moveToFirst())actionFromJson(JSONObject(c.getString(0)))else null}
    private fun putAction(db: SQLiteDatabase,a: MailAction) {db.insertWithOnConflict("mail_actions",null,ContentValues().apply{put("id",a.id);put("account_id",a.accountId);put("revision",a.revision);put("data",a.json().toString())},SQLiteDatabase.CONFLICT_REPLACE)}
    @Synchronized fun putAction(a: MailAction)=putAction(writableDatabase,a)
    @Synchronized fun replaceAction(expected: MailAction,updated: MailAction): Boolean=writableDatabase.update("mail_actions",ContentValues().apply{put("revision",updated.revision);put("data",updated.json().toString())},"id=? AND revision=?",arrayOf(expected.id,expected.revision.toString()))==1
    @Synchronized fun completeAction(a: MailAction)=writableDatabase.delete("mail_actions","id=? AND revision=?",arrayOf(a.id,a.revision.toString()))==1
    @Synchronized fun applyActions(items: List<MailItem>,remove: Set<String> = emptySet(),actions: List<MailAction> = emptyList(),removeActions: Set<String> = emptySet()) {
        val db=writableDatabase;db.beginTransaction()
        try{items.forEach{putMessage(db,it)};remove.forEach{db.delete("messages","id=?",arrayOf(it))};actions.forEach{putAction(db,it)};removeActions.forEach{db.delete("mail_actions","id=?",arrayOf(it))};db.setTransactionSuccessful()}finally{db.endTransaction()}
    }
    @Synchronized fun finishAction(action: MailAction,items: List<MailItem> = emptyList(),remove: Set<String> = emptySet(),enqueue: List<MailAction> = emptyList()): Boolean {
        val db=writableDatabase;db.beginTransaction()
        try {
            if(db.delete("mail_actions","id=? AND revision=?",arrayOf(action.id,action.revision.toString()))!=1)return false
            items.forEach{putMessage(db,it)}
            for(id in remove) {
                // Acknowledged removals must also disappear from offline results. Keep retries
                // and optimistic actions separate: neither of those confirms a server deletion.
                db.execSQL("""DELETE FROM archive_entries WHERE message_id=COALESCE(
                    (SELECT archive_key FROM messages WHERE id=?),?)""",arrayOf(id,id))
                db.delete("messages","id=?",arrayOf(id))
            }
            if(remove.isNotEmpty() && ActionRules.folderMove(action.kind)) {
                db.execSQL("UPDATE archive_folders SET checked=0 WHERE account_id=?",arrayOf(action.accountId))
            }
            enqueue.forEach{putAction(db,it)}
            db.setTransactionSuccessful();return true
        }finally{db.endTransaction()}
    }
    @Synchronized fun accounts(): List<MailAccount> = readableDatabase.rawQuery("SELECT data FROM accounts ORDER BY rowid", null).use { c ->
        buildList { while(c.moveToNext()) { val j=JSONObject(c.getString(0)); add(MailAccount(
            id=j.getString("id"), name=j.getString("name"), email=j.getString("email"), username=j.getString("username"),
            provider=Provider.valueOf(j.getString("provider")), imapHost=j.getString("imapHost"), imapPort=j.getInt("imapPort"),
            imapStartTls=j.getBoolean("imapStartTls"), smtpHost=j.getString("smtpHost"), smtpPort=j.getInt("smtpPort"),
            smtpStartTls=j.getBoolean("smtpStartTls"), secret=j.getString("secret"), senderName=j.optString("senderName",j.getString("name")),enabled=j.optBoolean("enabled",true),authKind=runCatching{AuthKind.valueOf(j.optString("authKind","PASSWORD"))}.getOrDefault(AuthKind.PASSWORD),colorSlot=j.optInt("colorSlot",-1)
        )) } }
    }
    @Synchronized fun putAccount(a: MailAccount) {
        val j=JSONObject().put("id",a.id).put("name",a.name).put("email",a.email).put("username",a.username)
            .put("provider",a.provider.name).put("imapHost",a.imapHost).put("imapPort",a.imapPort).put("imapStartTls",a.imapStartTls)
            .put("smtpHost",a.smtpHost).put("smtpPort",a.smtpPort).put("smtpStartTls",a.smtpStartTls).put("secret",a.secret).put("senderName",a.senderName).put("enabled",a.enabled).put("authKind",a.authKind.name).put("colorSlot",a.colorSlot)
        writableDatabase.insertOrThrow("accounts",null,ContentValues().apply { put("id",a.id);put("data",j.toString()) })
    }
    @Synchronized fun updateAccount(a: MailAccount,resetInbox: Boolean) {
        val db=writableDatabase
        db.beginTransaction()
        try {
            val j=JSONObject().put("id",a.id).put("name",a.name).put("email",a.email).put("username",a.username)
                .put("provider",a.provider.name).put("imapHost",a.imapHost).put("imapPort",a.imapPort).put("imapStartTls",a.imapStartTls)
                .put("smtpHost",a.smtpHost).put("smtpPort",a.smtpPort).put("smtpStartTls",a.smtpStartTls).put("secret",a.secret).put("senderName",a.senderName).put("enabled",a.enabled).put("authKind",a.authKind.name).put("colorSlot",a.colorSlot)
            // UPDATE preserves the account row and its drafts/sent; REPLACE would cascade-delete them.
            require(db.update("accounts",ContentValues().apply{put("data",j.toString())},"id = ?",arrayOf(a.id))==1)
            if(resetInbox) {
                db.delete("archive_accounts","account_id=?",arrayOf(a.id))
                db.delete("messages","account_id = ? AND (folder IN (?, ?) OR folder LIKE ?)",arrayOf(a.id,"inbox","unread-cache","remote-%"))
                db.delete("server_folders","account_id=?",arrayOf(a.id))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    @Synchronized fun removeAccount(id: String) { writableDatabase.delete("accounts","id = ?",arrayOf(id)) }
    @Synchronized fun messages(): List<MailItem> {
        val backfill=mutableListOf<Pair<String,String>>()
        val items=readableDatabase.rawQuery("SELECT id,COALESCE(preview,data),preview IS NULL FROM messages",null).use{c->buildList{
            while(c.moveToNext()) {
                val m=decodeMessage(JSONObject(c.getString(1)),preview=true);add(m)
                if(c.getInt(2)!=0)backfill+=m.id to encodeMessage(m).toString()
            }
        }}
        if(backfill.isNotEmpty()) {
            val db=writableDatabase;db.beginTransaction()
            try{backfill.forEach{(id,json)->db.update("messages",ContentValues().apply{put("preview",json)},"id=? AND preview IS NULL",arrayOf(id))};db.setTransactionSuccessful()}finally{db.endTransaction()}
        }
        return items
    }
    @Synchronized internal fun inboxRows(accountIds: Set<String>,after: LocalInboxCursor?,limit: Int): List<MailItem> {
        require(limit>0)
        if(accountIds.isEmpty())return emptyList()
        val placeholders=accountIds.joinToString(","){"?"}
        val cursorClause=if(after==null)"" else " AND m.message_date<=? AND (m.message_date<? OR m.id<?)"
        val args=accountIds.toList()+listOfNotNull(after?.date?.toString(),after?.date?.toString(),after?.id)+limit.toString()
        val regular=readableDatabase.rawQuery("""
            SELECT COALESCE(m.preview,m.data) FROM messages m
            WHERE m.folder='inbox' AND m.account_id IN ($placeholders)$cursorClause
            AND NOT EXISTS (SELECT 1 FROM messages d WHERE d.folder='drafts' AND d.source_draft_id=m.id)
            ORDER BY m.message_date DESC,m.id DESC LIMIT ?
        """.trimIndent(),args.toTypedArray()).use{cursor->
            buildList{while(cursor.moveToNext())add(decodeMessage(JSONObject(cursor.getString(0)),preview=true))}
        }
        return (regular+archiveInboxRows(accountIds,after,limit))
            .sortedWith(compareByDescending<MailItem>{it.date}.thenByDescending{it.id}).take(limit)
    }
    @Synchronized fun message(id: String): MailItem?=storedMessage(id) ?: archive.header(id)

    @Synchronized internal fun storedMessage(id: String): MailItem? {
        // Full JSON can exceed CursorWindow (especially escaped HTML and non-ASCII text).
        // For ordinary rows read one bounded slice; continue only when the row is longer.
        val size=64*1024
        var offset=1
        val data=buildString {
            while(true) {
                val part=readableDatabase.rawQuery("SELECT substr(data,?,?),length(substr(data,?,?)) FROM messages WHERE id=?",
                    arrayOf(offset.toString(),size.toString(),offset.toString(),size.toString(),id)).use { c ->
                    if(!c.moveToFirst())return null
                    c.getString(0) to c.getInt(1)
                }
                append(part.first)
                if(part.second<size)break
                offset+=size
            }
        }
        return decodeMessage(JSONObject(data))
    }
    // Keep legacy rows from moving to the index partway through a paged SQLite cursor.
    // Mail writes use their own transactions and can still commit under WAL.
    fun search(query: String,checkCancelled: ()->Unit): Set<String> = synchronized(searchBackfillLock) {
        MailSearch.find(readableDatabase,query,checkCancelled)
    }

    internal fun indexSearchBatch(checkCancelled: ()->Unit): Boolean = synchronized(searchBackfillLock) {
        MailSearch.indexBatch(writableDatabase,checkCancelled)
    }

    @Synchronized fun putMessage(m: MailItem) {
        val db=writableDatabase
        db.beginTransactionNonExclusive()
        try {
            putMessage(db,m)
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    private fun putMessage(db: SQLiteDatabase,m: MailItem): JSONObject {
        // List preview updates preserve the full body and HTML.
        val stored=if(m.previewOnly)db.rawQuery("SELECT data FROM messages WHERE id=?",arrayOf(m.id)).use{
            if(it.moveToFirst())JSONObject(it.getString(0))else null
        }else null
        val full=MailContent.forStorage(m,stored?.getString("body"),stored?.optString("htmlBody"),stored?.optInt("contentVersion")).let{it.copy(composer=if(m.previewOnly)stored?.optJSONObject("composer")?.let(ComposeCodec::decode)?:m.composer else m.composer,headers=m.headers?:stored?.optJSONObject("headers")?.let(ComposeCodec::headers),cacheBytes=if(it.contentCached)MailContent.bytes(it)else it.cacheBytes,cachedAt=it.cachedAt.takeIf{time->time>0}?:System.currentTimeMillis())}
        val row=encodeMessage(full)
        val preview=encodeMessage(MailContent.preview(full))
        val values=ContentValues().apply {
            put("id",full.id)
            put("account_id",full.accountId)
            put("folder",full.localFolder)
            if(FolderRules.remote(full)) {
                put("archive_key",FolderRules.id(full.accountId,full.remoteFolder,full.validity,full.uid))
                put("archive_path",full.remoteFolder)
            }else {
                putNull("archive_key")
                putNull("archive_path")
            }
            put("message_date",full.date)
            put("source_draft_id",full.sourceDraftId)
            put("data",row.toString())
            put("preview",preview.toString())
            put("search_pending",0)
        }
        if(db.update("messages",values,"id=?",arrayOf(full.id))==0)db.insertOrThrow("messages",null,values)
        MailSearch.put(db,full.id,row)
        if(FolderRules.remote(full))archive.localFlags(full)
        return preview
    }
    @Synchronized fun removeMessage(id: String) { writableDatabase.delete("messages","id = ?",arrayOf(id)) }
    @Synchronized fun removeMessages(ids: Set<String>) {
        val db=writableDatabase;db.beginTransaction()
        try{ids.forEach{db.delete("messages","id = ?",arrayOf(it))};db.setTransactionSuccessful()}finally{db.endTransaction()}
    }
    @Synchronized fun replaceInbox(accountId: String,items: List<MailItem>) {
        val db=writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages","account_id = ? AND folder = ?",arrayOf(accountId,"inbox"))
            items.forEach { putMessage(db,it) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    @Synchronized fun applyMessages(previous: List<MailItem>, items: List<MailItem>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            applyMessageChanges(db, previous, items)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
    @Synchronized fun applyFolderSync(
        previous: List<MailItem>,
        items: List<MailItem>,
        folder: ServerFolder,
        flagActions: List<MailAction>
    ): List<MailItem> {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val previews = buildList {
                applyMessageChanges(db, previous, items) { preview ->
                    add(decodeMessage(preview, preview = true))
                }
            }
            flagActions.forEach { putAction(db, it) }
            putFolder(db, folder)
            db.setTransactionSuccessful()
            return previews
        } finally {
            db.endTransaction()
        }
    }
    private fun applyMessageChanges(
        db: SQLiteDatabase,
        previous: List<MailItem>,
        items: List<MailItem>,
        onWrite: ((JSONObject) -> Unit)? = null
    ) {
        val old = previous.associateBy { it.id }
        val ids = items.map { it.id }.toSet()
        previous.filter { it.id !in ids }.forEach { db.delete("messages", "id = ?", arrayOf(it.id)) }
        items.forEach { item ->
            if (old[item.id] != item) {
                val preview = putMessage(db, item)
                onWrite?.invoke(preview)
            }
        }
    }
    @Synchronized fun putMessages(items: List<MailItem>) {
        val db=writableDatabase
        db.beginTransaction()
        try {items.forEach{putMessage(db,it)};db.setTransactionSuccessful()}finally{db.endTransaction()}
    }
    internal fun encodeMessage(m: MailItem) = JSONObject().put("id",m.id).put("account",m.accountId).put("uid",m.uid)
        .put("validity",m.validity).put("remoteFolder",m.remoteFolder).put("sender",m.sender).put("email",m.senderEmail)
        .put("to",m.recipients).put("cc",m.cc).put("subject",m.subject).put("body",m.body).put("htmlBody",m.htmlBody).put("contentVersion",m.contentVersion).put("date",m.date).put("unread",m.unread)
        .put("starred",m.starred).put("folder",m.localFolder).put("delivery",m.delivery).put("contentCached",m.contentCached)
        .put("cacheBytes",m.cacheBytes).put("cachedAt",m.cachedAt).put("internetMessageId",m.internetMessageId).put("sourceDraftId",m.sourceDraftId).put("editRevision",m.editRevision).put("pendingDelete",m.pendingDelete)
        .put("searchOnly",m.searchOnly.takeIf { it }).put("answered",m.answered).put("forwarded",m.forwarded).put("responseTo",m.responseTo).put("responseKind",m.responseKind)
        .put("headers",m.headers?.let(ComposeCodec::headers)).put("composer",m.composer?.let(ComposeCodec::encode)).put("bcc",m.bcc)
        .put("forwarding",m.forwarding?.let(::encodeForward)).put("notificationPreview",m.notificationPreview.takeIf{it.isNotEmpty()})
        .put("attachments",JSONArray().apply { m.attachments.forEach { a->put(JSONObject().put("path",a.path).put("name",a.name).put("mime",a.mime).put("size",a.size).put("contentId",a.contentId).put("explicitAttachment",a.explicitAttachment)) } })
        .put("outgoing",JSONArray().apply { m.outgoing.forEach { a->put(JSONObject().put("uri",a.uri).put("name",a.name).put("mime",a.mime).put("size",a.size).put("contentId",a.contentId)) } })
    internal fun decodeMessage(j: JSONObject,preview: Boolean=false): MailItem {
        val attachments=j.optJSONArray("attachments")?:JSONArray()
        val outgoing=j.optJSONArray("outgoing")?:JSONArray()
        return MailItem(j.getString("id"),j.getString("account"),j.getLong("uid"),j.getLong("validity"),j.getString("remoteFolder"),
            HeaderText.decode(j.getString("sender")),j.getString("email"),HeaderText.recipients(j.getString("to")),HeaderText.decode(j.getString("subject")),j.getString("body").let{if(preview)it.take(MailContent.PREVIEW_LENGTH)else it},j.getLong("date"),
            j.getBoolean("unread"),j.getBoolean("starred"),j.getString("folder"),
            List(attachments.length()) { i-> val a=attachments.getJSONObject(i);Attachment(a.getString("path"),a.getString("name"),a.getString("mime"),a.getInt("size"),a.optString("contentId"),a.optBoolean("explicitAttachment")) },
            List(outgoing.length()) { i-> val a=outgoing.getJSONObject(i);OutgoingFile(a.getString("uri"),a.getString("name"),a.getString("mime"),a.getLong("size"),a.optString("contentId")) },j.optString("delivery"),previewOnly=preview,contentCached=j.optBoolean("contentCached",true),forwarding=j.optJSONObject("forwarding")?.let(::decodeForward),internetMessageId=j.optString("internetMessageId").ifBlank{if(j.getString("folder") in setOf("drafts","sent","outbox"))MessageIdentity.forDraft(j.getString("id"))else ""},sourceDraftId=draftSource(j),editRevision=j.optLong("editRevision"),pendingDelete=j.optBoolean("pendingDelete"),cacheBytes=if(j.has("cacheBytes"))j.optLong("cacheBytes")else j.getString("body").length*2L,cachedAt=j.optLong("cachedAt",j.optLong("date")),htmlBody=if(preview)"" else j.optString("htmlBody"),contentVersion=j.optInt("contentVersion"),answered=j.optBoolean("answered"),forwarded=j.optBoolean("forwarded"),responseTo=j.optString("responseTo").takeIf{it.isNotBlank() && it!="null"},responseKind=j.optString("responseKind"),cc=HeaderText.recipients(j.optString("cc")),bcc=j.optString("bcc"),headers=j.optJSONObject("headers")?.let(ComposeCodec::headers),composer=if(preview)null else j.optJSONObject("composer")?.let(ComposeCodec::decode),notificationPreview=j.optString("notificationPreview"),searchOnly=j.optBoolean("searchOnly"))
    }
    private fun encodeForward(p: ForwardPlan)=JSONObject().put("account",p.accountId).put("message",p.messageId)
        .put("uid",p.uid).put("validity",p.validity).put("folder",p.remoteFolder).put("sourceKey",p.sourceKey)
        .put("files",JSONArray().apply{p.files.forEach{f->put(JSONObject().put("key",f.key).put("name",f.name).put("mime",f.mime).put("size",f.size)
            .put("contentId",f.contentId).put("path",f.path).put("sourceUri",f.sourceUri).put("status",f.status.name).put("bytes",f.bytes).put("error",f.error)
            .put("prepared",f.prepared?.let{JSONObject().put("uri",it.uri).put("name",it.name).put("mime",it.mime).put("size",it.size).put("contentId",it.contentId)}))}})
    private fun decodeForward(j: JSONObject): ForwardPlan {
        val files=j.getJSONArray("files")
        return ForwardPlan(j.getString("account"),j.getString("message"),j.getLong("uid"),j.getLong("validity"),j.getString("folder"),
            List(files.length()){i->val f=files.getJSONObject(i)
                ForwardFile(f.getString("key"),f.getString("name"),f.getString("mime"),f.getLong("size"),
                    f.optString("path").takeIf{it.isNotEmpty()},f.optString("sourceUri").takeIf{it.isNotEmpty()},
                    runCatching{ForwardStatus.valueOf(f.optString("status"))}.getOrDefault(ForwardStatus.WAITING),f.optLong("bytes"),
                    f.optJSONObject("prepared")?.let{OutgoingFile(it.getString("uri"),it.getString("name"),it.getString("mime"),it.getLong("size"),it.optString("contentId"))},f.optString("error"),f.optString("contentId"))},j.optString("sourceKey"))
    }
}
