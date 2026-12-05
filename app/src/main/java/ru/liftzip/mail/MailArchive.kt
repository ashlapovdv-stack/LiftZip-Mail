package ru.liftzip.mail

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

internal data class ArchiveUid(val uid: Long, val unread: Boolean, val starred: Boolean)
internal data class ArchiveFolder(val validity: Long, val checked: Long, val missing: Long, val newest: Long, val total: Int=0) {
    val complete get() = validity > 0 && checked > 0 && missing == 0L
}
internal data class ArchiveCoverage(val discovered: Boolean, val folders: Map<String,ArchiveFolder>) {
    val complete get() = discovered && folders.values.all { it.complete }
}
data class ArchiveProgress(
    val saved: Int, val total: Int, val ready: Boolean, val bytes: Long=0,
    val failed: Int=0, val error: String="", val countKnown: Boolean=true
)
data class ArchiveStatus(val mobile: Boolean = false, val accounts: Map<String,ArchiveProgress> = emptyMap(),
    val revision: Long = 0, val error: String = "", val selected: Set<String> = emptySet(),
    val enabled: Boolean = false, val paused: Boolean = false, val running: Boolean = false,
    val networkAllowed: Boolean = true, val errors: Map<String,String> = emptyMap())
internal data class ArchiveHitPage(val ids: Set<String>, val more: Boolean)

/** The archive owns server identities and searchable text. Reader-cache eviction and list paging
 * do not affect it. Only the headers of actual search hits enter the normal mail list. */
internal class MailArchive(private val store: LocalStore) {
    companion object {
        fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE archive_accounts(account_id TEXT PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE, listed INTEGER NOT NULL)")
            db.execSQL("""CREATE TABLE archive_folders(account_id TEXT NOT NULL REFERENCES archive_accounts(account_id) ON DELETE CASCADE,
                path TEXT NOT NULL, role TEXT NOT NULL, validity INTEGER NOT NULL DEFAULT 0, checked INTEGER NOT NULL DEFAULT 0, served INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(account_id,path))""")
            db.execSQL("""CREATE TABLE archive_entries(docid INTEGER PRIMARY KEY, account_id TEXT NOT NULL, path TEXT NOT NULL,
                uid INTEGER NOT NULL, message_id TEXT NOT NULL UNIQUE, unread INTEGER NOT NULL, starred INTEGER NOT NULL,
                header TEXT, date INTEGER NOT NULL DEFAULT 0, retry_at INTEGER NOT NULL DEFAULT 0,
                UNIQUE(account_id,path,uid), FOREIGN KEY(account_id,path) REFERENCES archive_folders(account_id,path) ON DELETE CASCADE)""")
            db.execSQL("CREATE INDEX archive_pending ON archive_entries(account_id,path,uid DESC) WHERE header IS NULL")
            db.execSQL("CREATE INDEX archive_recent ON archive_entries(account_id,date DESC,docid DESC) WHERE header IS NOT NULL")
            db.execSQL("CREATE VIRTUAL TABLE archive_text USING fts4(grams,searchable,body,notindexed=searchable,notindexed=body,matchinfo=fts3)")
            db.execSQL("""CREATE TRIGGER archive_delete AFTER DELETE ON archive_entries BEGIN
                DELETE FROM archive_text WHERE docid=old.docid;
                DELETE FROM messages WHERE id=old.message_id AND (folder IN ('inbox','unread-cache') OR folder LIKE 'remote-%');
                END""")
        }

        fun upgradeHistory(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE archive_html(docid INTEGER PRIMARY KEY REFERENCES archive_entries(docid) ON DELETE CASCADE, content TEXT NOT NULL)")
            db.execSQL("ALTER TABLE archive_entries ADD COLUMN bytes INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE archive_entries ADD COLUMN error TEXT NOT NULL DEFAULT ''")
            // Compute once in SQLite. No existing body crosses an Android CursorWindow during upgrade.
            db.execSQL("""UPDATE archive_entries SET bytes=length(CAST(header AS BLOB))+
                COALESCE((SELECT length(CAST(t.body AS BLOB)) FROM archive_text t
                    WHERE t.docid=archive_entries.docid),0) WHERE header IS NOT NULL""")
            // Progress reads only integer counters from this index, even when letters are large.
            db.execSQL("CREATE INDEX archive_progress ON archive_entries(account_id,bytes,retry_at)")
            db.execSQL("CREATE INDEX archive_failures ON archive_entries(account_id,retry_at DESC) WHERE retry_at>0")
            db.execSQL("CREATE INDEX archive_folder_page ON archive_entries(account_id,path,date DESC,message_id DESC) WHERE header IS NOT NULL")
            db.execSQL("DROP TRIGGER archive_delete")
            db.execSQL("""CREATE TRIGGER archive_delete AFTER DELETE ON archive_entries BEGIN
                DELETE FROM archive_text WHERE docid=old.docid;
                DELETE FROM messages WHERE archive_key=old.message_id;
                END""")
        }

    }

    private fun <T> write(block: (SQLiteDatabase)->T): T {
        val db=store.writableDatabase
        db.beginTransactionNonExclusive()
        try { val result=block(db); db.setTransactionSuccessful(); return result } finally { db.endTransaction() }
    }

    private fun storedIds(db: SQLiteDatabase, where: String, args: Array<String>): Set<String> =
        db.rawQuery("SELECT m.id FROM messages m JOIN archive_entries e ON e.message_id=m.archive_key WHERE "+where,args).use {
            buildSet { while(it.moveToNext())add(it.getString(0)) }
        }

    fun listedAt(account: String): Long=store.readableDatabase.rawQuery("SELECT listed FROM archive_accounts WHERE account_id=?",arrayOf(account)).use {
        if(it.moveToFirst())it.getLong(0) else 0L
    }

    fun discover(account: String, folders: List<ServerFolder>, now: Long) = write { db ->
        db.execSQL("INSERT OR IGNORE INTO archive_accounts VALUES(?,?)",arrayOf(account,now))
        db.execSQL("UPDATE archive_accounts SET listed=? WHERE account_id=?",arrayOf(now,account))
        val paths=folders.mapTo(hashSetOf()){it.path}
        val previous=db.rawQuery("SELECT path FROM archive_folders WHERE account_id=?",arrayOf(account)).use {
            buildList { while(it.moveToNext()) add(it.getString(0)) }
        }
        val removed=mutableSetOf<String>()
        for(path in previous) if(path !in paths) {
            val args=arrayOf(account,path)
            removed+=storedIds(db,"e.account_id=? AND e.path=?",args)
            db.delete("archive_folders","account_id=? AND path=?",args)
        }
        for(folder in folders) {
            db.execSQL("INSERT OR IGNORE INTO archive_folders(account_id,path,role) VALUES(?,?,?)",arrayOf(account,folder.path,folder.role.name))
            db.execSQL("UPDATE archive_folders SET role=? WHERE account_id=? AND path=? AND role!=?",arrayOf(folder.role.name,account,folder.path,folder.role.name))
        }
        removed
    }

    /** Reconcile rows only after one successful, complete UID/FLAGS response. */
    fun inventory(folder: ServerFolder, validity: Long, flags: List<ArchiveUid>, now: Long) = write { db ->
        require(validity>0)
        val args=arrayOf(folder.accountId,folder.path)
        val old=db.rawQuery("SELECT validity FROM archive_folders WHERE account_id=? AND path=?",args).use {
            if(!it.moveToFirst())return@write emptySet<String>()
            it.getLong(0)
        }
        val removed=mutableSetOf<String>()
        if(old!=validity) removed+=storedIds(db,"e.account_id=? AND e.path=?",args)
        if(old!=validity) db.delete("archive_entries","account_id=? AND path=?",args)
        db.execSQL("CREATE TEMP TABLE IF NOT EXISTS archive_inventory(uid INTEGER PRIMARY KEY,unread INTEGER NOT NULL,starred INTEGER NOT NULL)")
        db.execSQL("DELETE FROM archive_inventory")
        db.compileStatement("INSERT OR REPLACE INTO archive_inventory VALUES(?,?,?)").use { insert ->
            for(flag in flags) {
                insert.bindLong(1,flag.uid); insert.bindLong(2,if(flag.unread)1 else 0)
                insert.bindLong(3,if(flag.starred)1 else 0); insert.executeInsert()
            }
        }
        removed+=storedIds(db,"e.account_id=? AND e.path=? AND e.uid NOT IN (SELECT uid FROM archive_inventory)",args)
        db.execSQL("DELETE FROM archive_entries WHERE account_id=? AND path=? AND uid NOT IN (SELECT uid FROM archive_inventory)",args)
        val prefix=FolderRules.id(folder.accountId,folder.path,validity,0).dropLast(1)
        db.execSQL("""INSERT OR IGNORE INTO archive_entries(account_id,path,uid,message_id,unread,starred)
            SELECT ?,?,uid,? || uid,unread,starred FROM archive_inventory""",arrayOf(folder.accountId,folder.path,prefix))
        db.execSQL("""UPDATE archive_entries SET unread=(SELECT i.unread FROM archive_inventory i WHERE i.uid=archive_entries.uid),
            starred=(SELECT i.starred FROM archive_inventory i WHERE i.uid=archive_entries.uid)
            WHERE account_id=? AND path=? AND EXISTS(SELECT 1 FROM archive_inventory i WHERE i.uid=archive_entries.uid
            AND (i.unread!=archive_entries.unread OR i.starred!=archive_entries.starred))""",args)
        // Include normal messages that had no archive entry when the app was upgraded.
        val vanished = """account_id=? AND archive_path=? AND NOT EXISTS(
            SELECT 1 FROM archive_entries e WHERE e.message_id=messages.archive_key)"""
        db.rawQuery("SELECT id FROM messages WHERE $vanished",args).use { cursor ->
            while(cursor.moveToNext()) removed.add(cursor.getString(0))
        }
        db.delete("messages",vanished,args)
        db.execSQL("UPDATE archive_folders SET validity=?,checked=? WHERE account_id=? AND path=?",arrayOf(validity,now,folder.accountId,folder.path))
        db.execSQL("DELETE FROM archive_inventory")
        removed
    }

    fun next(folder: ServerFolder, validity: Long, limit: Int, now: Long): List<Long> =
        store.readableDatabase.rawQuery("""SELECT e.uid FROM archive_entries e JOIN archive_folders f USING(account_id,path)
            WHERE e.account_id=? AND e.path=? AND f.validity=? AND e.header IS NULL AND retry_at<=?
            ORDER BY e.uid DESC LIMIT ?""",arrayOf(folder.accountId,folder.path,validity.toString(),now.toString(),limit.toString())).use {
            buildList { while(it.moveToNext())add(it.getLong(0)) }
        }

    fun served(folder: ServerFolder, now: Long) {
        store.writableDatabase.execSQL("UPDATE archive_folders SET served=? WHERE account_id=? AND path=?",arrayOf(now,folder.accountId,folder.path))
    }
    fun turns(account: String): Map<String,Long> = store.readableDatabase.rawQuery(
        "SELECT path,served FROM archive_folders WHERE account_id=?",arrayOf(account)).use { c ->
        buildMap { while(c.moveToNext())put(c.getString(0),c.getLong(1)) }
    }

    fun gone(id: String): Set<String> = write { db ->
        val removed=storedIds(db,"e.message_id=?",arrayOf(id))
        db.delete("archive_entries","message_id=?",arrayOf(id))
        removed
    }

    fun localFlags(item: MailItem) {
        val id=FolderRules.id(item.accountId,item.remoteFolder,item.validity,item.uid)
        val unread=if(item.unread)1 else 0
        val starred=if(item.starred)1 else 0
        store.writableDatabase.execSQL("UPDATE archive_entries SET unread=?,starred=? WHERE message_id=? AND (unread!=? OR starred!=?)",
            arrayOf(unread,starred,id,unread,starred))
    }

    fun defer(id: String, until: Long, reason: String) {
        store.writableDatabase.execSQL("""UPDATE archive_entries SET retry_at=?,error=?
            WHERE message_id=? AND header IS NULL""",arrayOf(until,reason,id))
    }

    fun retryDeferred(accounts: Set<String>) {
        for(account in accounts)store.writableDatabase.execSQL("""UPDATE archive_entries SET retry_at=0,error=''
            WHERE account_id=? AND header IS NULL AND retry_at>0""",arrayOf(account))
    }

    private fun key(item: MailItem)=FolderRules.id(item.accountId,item.remoteFolder,item.validity,item.uid)

    fun hasBody(item: MailItem): Boolean = store.readableDatabase.rawQuery(
        "SELECT 1 FROM archive_entries WHERE message_id=? AND header IS NOT NULL",arrayOf(key(item))).use { it.moveToFirst() }

    fun withoutSaved(items: List<MailItem>): List<MailItem> {
        val keys=items.filter(FolderRules::remote).map(::key).distinct()
        val saved=hashSetOf<String>()
        for(batch in keys.chunked(300)) {
            val params=batch.joinToString(","){"?"}
            store.readableDatabase.rawQuery("SELECT message_id FROM archive_entries WHERE header IS NOT NULL AND message_id IN ($params)",batch.toTypedArray()).use { c ->
                while(c.moveToNext()) saved.add(c.getString(0))
            }
        }
        return items.filterNot { FolderRules.remote(it) && key(it) in saved }
    }

    /** Reader data is immutable for a given IMAP identity, including local sent rows with a draft UUID. */
    fun reuseCached(folder: ServerFolder, validity: Long, uids: List<Long>): Set<Long> {
        if(uids.isEmpty()) return emptySet()
        val keys=uids.map{FolderRules.id(folder.accountId,folder.path,validity,it)}
        val result=mutableSetOf<Long>()
        for(batch in keys.chunked(300)) {
            val params=batch.joinToString(","){"?"}
            val local=store.readableDatabase.rawQuery("SELECT id FROM messages WHERE archive_key IN ($params)",batch.toTypedArray()).use { c ->
                buildList { while(c.moveToNext())add(c.getString(0)) }
            }
            for(id in local) {
                val item=store.storedMessage(id) ?: continue
                if(!item.contentCached || item.uid in result || key(item) !in batch ||
                    "[Показана часть длинного письма]" in item.body || "[Показана часть длинного письма]" in item.htmlBody) continue
                if(save(item.copy(id=key(item)))) result.add(item.uid)
            }
        }
        return result
    }

    fun save(message: MailItem): Boolean {
        val header=store.encodeMessage(MailContent.preview(message).copy(contentCached=false,previewOnly=false,
            searchOnly=true,outgoing=emptyList(),forwarding=null)).toString()
        val searchable=MailContent.searchText(HeaderText.decode(message.sender),message.senderEmail,
            HeaderText.decode(message.subject),message.body,HeaderText.recipients(message.recipients),HeaderText.recipients(message.cc),message.bcc)
        val grams=MailSearch.tokens(searchable)
        val size=header.toByteArray().size.toLong()+MailContent.bytes(message)
        return write { db ->
            val id=db.rawQuery("SELECT docid FROM archive_entries WHERE message_id=? AND header IS NULL",arrayOf(message.id)).use {
                if(!it.moveToFirst()) return@write false
                it.getLong(0)
            }
            db.execSQL("INSERT INTO archive_text(docid,grams,searchable,body) VALUES(?,?,?,?)",arrayOf(id,grams,searchable,message.body))
            if(message.htmlBody.isNotEmpty())db.execSQL("INSERT INTO archive_html(docid,content) VALUES(?,?)",arrayOf(id,message.htmlBody))
            db.execSQL("UPDATE archive_entries SET header=?,date=?,bytes=?,retry_at=0,error='' WHERE docid=?",
                arrayOf(header,message.date,size,id))
            true
        }
    }

    fun coverage(account: String): ArchiveCoverage {
        val db=store.readableDatabase
        val exists=db.rawQuery("SELECT 1 FROM archive_accounts WHERE account_id=?",arrayOf(account)).use{it.moveToFirst()}
        val folders=db.rawQuery("""SELECT f.path,f.validity,f.checked,
            COALESCE((SELECT MAX(e.uid) FROM archive_entries e WHERE e.account_id=f.account_id AND e.path=f.path AND e.header IS NULL),0),
            COALESCE((SELECT MAX(e.uid) FROM archive_entries e WHERE e.account_id=f.account_id AND e.path=f.path),0),
            (SELECT COUNT(*) FROM archive_entries e WHERE e.account_id=f.account_id AND e.path=f.path)
            FROM archive_folders f WHERE f.account_id=?""",arrayOf(account)).use { c -> buildMap {
                while(c.moveToNext())put(c.getString(0),ArchiveFolder(c.getLong(1),c.getLong(2),c.getLong(3),c.getLong(4),c.getInt(5)))
            } }
        return ArchiveCoverage(exists,folders)
    }

    fun progress(): Map<String,ArchiveProgress> = store.readableDatabase.rawQuery("""SELECT a.account_id,
        COUNT(CASE WHEN e.bytes>0 THEN 1 END),COUNT(e.bytes),
        NOT EXISTS(SELECT 1 FROM archive_folders f WHERE f.account_id=a.account_id AND f.checked=0),
        COALESCE(SUM(e.bytes),0),COUNT(CASE WHEN e.retry_at>0 THEN 1 END),
        COALESCE((SELECT pending.error FROM archive_entries pending WHERE pending.account_id=a.account_id
            AND pending.retry_at>0 AND pending.error!='' ORDER BY pending.retry_at DESC LIMIT 1),'')
        FROM archive_accounts a LEFT JOIN archive_entries e ON e.account_id=a.account_id GROUP BY a.account_id""",null).use { c ->
        buildMap {
            while(c.moveToNext()){
                val saved=c.getInt(1)
                val total=c.getInt(2)
                val known=c.getInt(3)!=0
                put(c.getString(0),ArchiveProgress(saved,total,known && saved==total,c.getLong(4),c.getInt(5),c.getString(6),known))
            }
        }
    }

    fun header(id: String): MailItem? = store.readableDatabase.rawQuery("""SELECT e.header,e.unread,e.starred,f.role
        FROM archive_entries e JOIN archive_folders f USING(account_id,path)
        WHERE e.message_id=? AND e.header IS NOT NULL""",arrayOf(id)).use { c ->
        if(!c.moveToFirst())null else store.decodeMessage(JSONObject(c.getString(0))).copy(
            unread=c.getInt(1)!=0,starred=c.getInt(2)!=0,localFolder=FolderRules.local(FolderRole.valueOf(c.getString(3))))
    }

    fun find(query: MailboxQuery, accounts: Set<String>, check: ()->Unit): List<MailItem> {
        val terms=MailContent.searchTerms(query.text)
        if(accounts.isEmpty() || terms.isEmpty())return emptyList()
        val grams=MailSearch.queryGrams(terms)
        val exact=terms.take(32)
        val extra=terms.drop(32)
        val args=mutableListOf<String>()
        val where=buildList {
            add("e.account_id IN ("+accounts.joinToString(","){"?"}+")"); args.addAll(accounts)
            add("e.header IS NOT NULL")
            if(grams.isNotEmpty()){add("archive_text MATCH ?");args.add(grams)}
            add(exact.joinToString(" AND "){"instr(t.searchable,?)>0"});args.addAll(exact)
            when(query.scope) {
                MailFolder.UNREAD -> add("e.unread=1 AND f.role NOT IN ('DRAFTS','SENT','TRASH','JUNK')")
                MailFolder.STARRED -> add("e.starred=1 AND f.role NOT IN ('DRAFTS','TRASH')")
                else -> Unit
            }
        }.joinToString(" AND ")
        // With MATCH, start with the FTS candidates. Otherwise SQLite may run a separate
        // MATCH for every mail in the account. Short terms can scan newest headers first.
        val entryJoin=if(grams.isEmpty())"JOIN" else "CROSS JOIN"
        val sql="""SELECT e.header,e.unread,e.starred,f.role,e.docid FROM archive_text t $entryJoin archive_entries e ON e.docid=t.docid
            JOIN archive_folders f ON f.account_id=e.account_id AND f.path=e.path
            WHERE $where ORDER BY e.date DESC,e.docid DESC"""+if(extra.isEmpty())" LIMIT ?" else ""
        if(extra.isEmpty())args.add((query.limit.toLong()+1).toString())
        return store.readableDatabase.rawQuery(sql,args.toTypedArray()).use { c -> buildList {
            while(size<=query.limit && c.moveToNext()){
                check()
                if(extra.isNotEmpty() && !extra.all { term ->
                    store.readableDatabase.rawQuery("SELECT instr(searchable,?)>0 FROM archive_text WHERE docid=?",arrayOf(term,c.getLong(4).toString())).use { it.moveToFirst() && it.getInt(0)!=0 }
                })continue
                val item=store.decodeMessage(JSONObject(c.getString(0))).copy(unread=c.getInt(1)!=0,starred=c.getInt(2)!=0,localFolder=FolderRules.local(FolderRole.valueOf(c.getString(3))))
                add(item)
            }
        } }
    }

    fun body(item: MailItem): String? = content(key(item),html=false)

    fun read(item: MailItem): MailItem? {
        val key=key(item)
        val header=header(key) ?: return null
        val body=content(key,html=false) ?: return null
        return item.copy(body=body,htmlBody=content(key,html=true).orEmpty(),previewOnly=false,contentCached=true,
            contentVersion=header.contentVersion,attachments=header.attachments,headers=item.headers ?: header.headers)
    }

    private fun content(key: String, html: Boolean): String? {
        // Large texts may exceed CursorWindow. SQLite offsets count characters, including surrogate pairs as one.
        val column=if(html)"t.content" else "t.body"
        val source=if(html)"archive_entries e JOIN archive_html t ON t.docid=e.docid" else "archive_entries e JOIN archive_text t ON t.docid=e.docid"
        val sql="SELECT substr($column,?,?),length(substr($column,?,?)) FROM $source WHERE e.message_id=? AND $column IS NOT NULL"
        val size=32*1024
        var offset=1
        return buildString {
            while(true) {
                val part=store.readableDatabase.rawQuery(sql,arrayOf(offset.toString(),size.toString(),offset.toString(),size.toString(),key)).use {
                    if(!it.moveToFirst())return null
                    it.getString(0) to it.getInt(1)
                }
                append(part.first)
                if(part.second<size)break
                offset+=size
            }
        }
    }
}
