package ru.liftzip.mail

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryStorageDeviceTest {
    private val account = MailAccount(id="a", name="A", email="test@example.com",
        provider=Provider.CUSTOM, imapHost="example.com", smtpHost="example.com")
    private val folder = ServerFolder("a", "Sent", "Sent", FolderRole.SENT)
    private fun mail(uid: Long, localId: String = FolderRules.id("a","Sent",12,uid)) =
        MailItem(id=localId, accountId="a", uid=uid, validity=12, remoteFolder="Sent",
            sender="S", senderEmail="s@example.com", recipients="r@example.com", subject="S",
            body="полностью сохранённый текст", htmlBody="<p>полностью сохранённый текст</p>",
            localFolder="remote-sent", date=uid, unread=true, contentCached=true)

    @Test fun upgradesVersionFiveAndReusesBothArchiveAndNoncanonicalReaderCache() = withHistoryTestContext { context ->
        val cache = mail(2, "local-send-id")
        val saved = mail(1)
        val helper = LocalStore(context)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("mail-v1.db"),null).use { db ->
            // These are the v5 tables the migration reads. This fixture is independent of the new schema.
            db.execSQL("CREATE TABLE accounts(id TEXT PRIMARY KEY,data TEXT NOT NULL)")
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY,account_id TEXT,folder TEXT,data TEXT,preview TEXT,message_date INTEGER,source_draft_id TEXT,search_pending INTEGER)")
            db.execSQL("CREATE TABLE archive_accounts(account_id TEXT PRIMARY KEY,listed INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE archive_folders(account_id TEXT,path TEXT,role TEXT,validity INTEGER,checked INTEGER,served INTEGER,PRIMARY KEY(account_id,path))")
            db.execSQL("CREATE TABLE archive_entries(docid INTEGER PRIMARY KEY,account_id TEXT,path TEXT,uid INTEGER,message_id TEXT UNIQUE,unread INTEGER,starred INTEGER,header TEXT,date INTEGER,retry_at INTEGER DEFAULT 0,UNIQUE(account_id,path,uid))")
            db.execSQL("CREATE VIRTUAL TABLE archive_text USING fts4(grams,searchable,body,notindexed=searchable,notindexed=body,matchinfo=fts3)")
            db.execSQL("CREATE TRIGGER archive_delete AFTER DELETE ON archive_entries BEGIN DELETE FROM archive_text WHERE docid=old.docid; END")
            db.execSQL("INSERT INTO accounts VALUES('a','{}')")
            db.execSQL("INSERT INTO archive_accounts VALUES('a',10)")
            db.execSQL("INSERT INTO archive_folders VALUES('a','Sent','SENT',12,10,0)")
            val oldHeader = helper.encodeMessage(MailContent.preview(saved).copy(contentCached=false)).toString()
            db.execSQL("INSERT INTO archive_entries VALUES(1,'a','Sent',1,?,1,0,?,1,0)",arrayOf(saved.id,oldHeader))
            db.execSQL("INSERT INTO archive_text VALUES(?,?,?)",arrayOf(MailSearch.tokens(saved.body),saved.body,saved.body))
            db.execSQL("INSERT INTO archive_entries VALUES(2,'a','Sent',2,?,1,0,NULL,0,0)",arrayOf(FolderRules.id("a","Sent",12,2)))
            db.execSQL("INSERT INTO messages VALUES(?,'a','remote-sent',?,?,2,NULL,0)",arrayOf(cache.id,
                helper.encodeMessage(cache).toString(),helper.encodeMessage(MailContent.preview(cache)).toString()))
            db.version = 5
        }
        helper.use { db ->
            assertEquals(listOf(2L),db.archive.next(folder,12,16,11))
            assertEquals(saved.body,db.archive.body(saved))
            assertEquals(setOf(2L),db.archive.reuseCached(folder,12,listOf(2)))
            assertEquals(emptyList<Long>(),db.archive.next(folder,12,16,11))
            assertTrue(db.archive.progress().getValue("a").ready)
            assertTrue(db.archive.read(cache)!!.unread)
            assertEquals(cache.htmlBody,db.archive.read(cache)!!.htmlBody)
            assertEquals(cache.body,db.message(cache.id)?.body)
            assertEquals(1,db.archive.find(MailboxQuery("текст","a"),setOf("a")) {}.count{it.uid==2L})
        }
    }

    @Test fun freshInventoryRemovesLegacyAliasesThatNeverEnteredTheArchive() = withHistoryTestContext { context ->
        val deleted = mail(4,"old-sent-id")
        val current = mail(5)
        val localDraft = mail(0,"local-draft").copy(validity=0,localFolder="drafts",body="local draft")
        LocalStore(context).use { db ->
            db.putAccount(account)
            db.putMessages(listOf(deleted,current,localDraft))
            db.archive.discover("a",listOf(folder),1)
            assertEquals(setOf(deleted.id),db.archive.inventory(folder,12,listOf(ArchiveUid(5,true,false)),2))
            assertNull(db.message(deleted.id))
            assertEquals(localDraft.body,db.message(localDraft.id)?.body)
            assertEquals(current.body,db.message(current.id)?.body)
            assertFalse(deleted.id in db.search("сохранённый") {})
        }
    }

    @Test fun partialCacheFailureAndRetryAreIndependentAcrossRestarts() = withHistoryTestContext { context ->
        val partial=mail(3).copy(body="начало [Показана часть длинного письма]")
        LocalStore(context).use { db ->
            db.putAccount(account)
            db.putMessage(partial)
            db.archive.discover("a",listOf(folder),1)
            db.archive.inventory(folder,12,(1..3).map{ArchiveUid(it.toLong(),true,false)},2)
            assertTrue(db.archive.reuseCached(folder,12,listOf(3)).isEmpty())
            db.archive.defer(partial.id,9000,"Ошибка MIME")
            db.archive.save(mail(1))
            db.archive.save(mail(1))
        }
        LocalStore(context).use { db ->
            val progress=db.archive.progress().getValue("a")
            assertEquals(1,progress.saved)
            assertEquals(3,progress.total)
            assertEquals(1,progress.failed)
            assertEquals("Ошибка MIME",progress.error)
            assertEquals(listOf(2L),db.archive.next(folder,12,16,3))
            db.archive.retryDeferred(setOf("a"))
            assertEquals(listOf(3L,2L),db.archive.next(folder,12,16,3))
            assertTrue(db.archive.progress().getValue("a").bytes > 0)
        }
    }
}
