package ru.liftzip.mail

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

internal inline fun <T> withHistoryTestContext(block: (Context) -> T): T {
    val app = ApplicationProvider.getApplicationContext<Context>()
    val root = File(app.cacheDir, "history-test-${UUID.randomUUID()}").apply { mkdirs() }
    val prefs = ConcurrentHashMap.newKeySet<String>()
    val context = object : ContextWrapper(app) {
        override fun getDatabasePath(name: String) = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, handler: DatabaseErrorHandler?) =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, handler)
        override fun getSharedPreferences(name: String, mode: Int) =
            app.getSharedPreferences("${root.name}-$name".also { prefs.add(it) }, mode)
    }
    return try {
        block(context)
    } finally {
        prefs.forEach { app.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }
}

@RunWith(AndroidJUnit4::class)
class UnifiedHistoryDeviceTest {
    private val owner = MailAccount(id = "owner", name = "Test", email = "owner@example.test",
        provider = Provider.CUSTOM, imapHost = "localhost", smtpHost = "localhost")
    private val inbox = ServerFolder(owner.id, "INBOX", "INBOX", FolderRole.INBOX)
    private val sent = ServerFolder(owner.id, "Sent", "Sent", FolderRole.SENT)
    private val epoch = 7L

    private fun letter(folder: ServerFolder, uid: Long) = MailItem(
        id = FolderRules.id(owner.id, folder.path, epoch, uid), accountId = owner.id,
        uid = uid, validity = epoch, remoteFolder = folder.path, localFolder = FolderRules.local(folder.role),
        date = uid, sender = "Sender", senderEmail = "sender@example.test", recipients = owner.email,
        subject = "Monthly report", body = "Message $uid", unread = true,
        contentVersion = MailContent.FORMAT_VERSION)

    @SdkSuppress(minSdkVersion = 28)
    @Test fun twelveThousandLettersRemainPageableAndSearchableOfflineAfterAMove(): Unit = runBlocking {
        withHistoryTestContext { context ->
            val total = 12_001
            val flags = (1..total).map { ArchiveUid(it.toLong(), true, false) }
            val special = letter(inbox, 2).copy(subject = "Inspection ticket TQ721",
                senderEmail = "inspector17@example.test", recipients = "dispatch44@example.test",
                body = "Согласовано. ".repeat(85) + "Архивная отметка ЖК873.")
            val moved = letter(sent, 1).copy(subject = special.subject, senderEmail = special.senderEmail,
                recipients = special.recipients, body = special.body, unread = false)
            val now = System.currentTimeMillis()
            LocalStore(context).use { db ->
                db.putAccount(owner)
                db.archive.discover(owner.id, listOf(inbox, sent), now)
                db.archive.inventory(inbox, epoch, flags, now)
                db.archive.inventory(sent, epoch, emptyList(), now)
                // Use the production writer/indexer. Group fixture setup commits to avoid
                // measuring thousands of emulator fsyncs in this search/paging test.
                for (batch in flags.chunked(100)) {
                    val sql = db.writableDatabase
                    sql.beginTransactionNonExclusive()
                    try {
                        for (flag in batch) db.archive.save(if (flag.uid == special.uid) special else letter(inbox, flag.uid))
                        sql.setTransactionSuccessful()
                    } finally {
                        sql.endTransaction()
                    }
                }
                assertEquals(total, db.archive.progress().getValue(owner.id).saved)

                // An IMAP move changes folder and UID; the new folder can use the same UID as
                // another message in INBOX. UID 3 is expunged independently of the move.
                db.archive.inventory(inbox, epoch, flags.filter { it.uid != 2L && it.uid != 3L }, now + 1)
                db.archive.inventory(sent, epoch, listOf(ArchiveUid(moved.uid, false, false)), now + 1)
                db.archive.save(moved)
                db.archive.save(moved)
                assertNull(db.archive.body(special))
                val progress = db.archive.progress().getValue(owner.id)
                assertEquals(total - 1, progress.saved)
                assertEquals(progress.saved, progress.total)
                assertTrue(progress.ready)
            }

            val repo = MailRepository(context)
            val mainThreadIo = mutableListOf<String>()
            withContext(Dispatchers.Main) {
                val before = StrictMode.getThreadPolicy()
                val policy = StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites()
                    .penaltyListener(Executor { it.run() }) { violation ->
                        if (violation.stackTrace.any { frame ->
                                listOf("MailArchive", "LocalStore", "MailRepository").any {
                                    frame.className.startsWith("ru.liftzip.mail.$it")
                                }
                            }) mainThreadIo.add(violation.stackTraceToString())
                    }.build()
                val handler = Handler(Looper.getMainLooper())
                val started = SystemClock.uptimeMillis()
                val dispatchLagMs = mutableListOf<Long>()
                val heartbeat = object : Runnable {
                    private var due = started
                    override fun run() {
                        val now = SystemClock.uptimeMillis()
                        dispatchLagMs.add(now - due)
                        due = now + 16L
                        handler.postAtTime(this, due)
                    }
                }
                StrictMode.setThreadPolicy(policy)
                handler.post(heartbeat)
                try {
                    repo.load()
                    val first = repo.localInboxPage(owner.id, null, LOCAL_INBOX_PAGE_SIZE)
                    val second = repo.localInboxPage(owner.id, requireNotNull(first.next), LOCAL_INBOX_PAGE_SIZE)
                    assertEquals((total downTo total - 39).map(Int::toLong), first.items.map { it.uid })
                    assertEquals((total - 40 downTo total - 79).map(Int::toLong), second.items.map { it.uid })
                    val sentPage = repo.localFolderPage(owner.id, FolderRole.SENT, null, null, LOCAL_INBOX_PAGE_SIZE)
                    assertEquals(listOf(moved.id), sentPage.items.map { it.id })
                    assertEquals(special.body, repo.message(sentPage.items.single().id)?.body)
                    for (term in listOf("TQ721", "inspector17", "dispatch44", "ЖК873")) {
                        val page = repo.localSearch(MailboxQuery(term, owner.id))
                        assertEquals(term, setOf(moved.id), page.ids)
                        assertFalse(page.more)
                    }
                    val opened = requireNotNull(repo.cachedMessage(moved.id))
                    assertTrue(MailContent.canDisplay(opened))
                    assertEquals(special.body, opened.body)
                    assertFalse(opened.unread)
                    assertTrue("The UI retained rows outside the visible page",
                        repo.snapshot.value.messages.size <= LOCAL_INBOX_PAGE_SIZE + 1)

                    // Continue normal page requests for a measurable window even on fast devices.
                    // The heartbeat runs on the same Looper that dispatches input to the app.
                    var cursor = second.next
                    var pagesRead = 2
                    do {
                        val page = repo.localInboxPage(owner.id, cursor, LOCAL_INBOX_PAGE_SIZE)
                        assertTrue(page.items.isNotEmpty())
                        cursor = page.next
                        pagesRead++
                    } while (pagesRead < 12 || SystemClock.uptimeMillis() - started < 1_000L)

                    // Flush any overdue callback, including one blocked by the final request.
                    val flushed = CompletableDeferred<Unit>()
                    handler.post { flushed.complete(Unit) }
                    flushed.await()
                    val elapsed = SystemClock.uptimeMillis() - started
                    val sorted = dispatchLagMs.sorted()
                    val p95 = sorted[(sorted.size * 95 + 99) / 100 - 1]
                    val max = sorted.last()
                    val metrics = "durationMs=$elapsed inboxPages=$pagesRead searches=4 samples=${sorted.size} p95Ms=$p95 maxMs=$max"
                    Log.i("ArchiveUiTiming", metrics)
                    assertTrue("Too few main-queue callbacks during active archive reads: $metrics", sorted.size >= 8)
                    // Detect a visible freeze; frame-by-frame rendering depends on the emulator.
                    assertTrue("Main queue repeatedly lagged during archive work: $metrics", p95 < 250L)
                    assertTrue("Main thread stalled during archive search or paging: $metrics", max < 1_000L)
                } finally {
                    handler.removeCallbacks(heartbeat)
                    StrictMode.setThreadPolicy(before)
                }
            }
            assertTrue("Mail storage accessed on main thread: $mainThreadIo", mainThreadIo.isEmpty())
        }
    }

    @Test fun interruptedArchiveResumesFromTheSavedFolderWithNoRepeatedBodyFetch(): Unit = runBlocking {
        withHistoryTestContext { context ->
            val disconnected = AtomicBoolean(true)
            val commands = CopyOnWriteArrayList<String>()
            val folderPath = ThreadLocal<String>()
            val fetchedBodies = CopyOnWriteArrayList<String>()
            val body = "This sent letter was initially only on the server."
            val address = "((\"Test\" NIL \"owner\" \"example.test\"))"
            val envelope = "(NIL \"Budget\" $address $address $address $address NIL NIL NIL \"<report@example.test>\")"
            val structure = "(\"TEXT\" \"PLAIN\" (\"CHARSET\" \"UTF-8\") NIL NIL \"7BIT\" ${body.length} 1)"
            val metadata = "UID 1 FLAGS () BODYSTRUCTURE $structure ENVELOPE $envelope " +
                "INTERNALDATE \"30-Nov-2026 12:00:00 +0000\" RFC822.SIZE 230"
            LocalImapPeer { line, reply ->
                val command = line.substringAfter(' ')
                val tag = line.substringBefore(' ')
                if (!command.startsWith("AUTHENTICATE ") && !command.startsWith("LOGIN ")) commands.add(command)
                when {
                    command.startsWith("LIST ") -> {
                        reply("* LIST (\\HasNoChildren) \"/\" INBOX")
                        reply("* LIST (\\Sent) \"/\" Sent")
                    }
                    command.startsWith("EXAMINE ") -> {
                        val path = command.substringAfter(' ').trim('"')
                        folderPath.set(path)
                        if (path != "Sent" || !disconnected.get()) return@LocalImapPeer false
                        reply("* BYE Synthetic lost connection")
                        reply("$tag NO unavailable")
                        return@LocalImapPeer true
                    }
                    command == "UID FETCH 1:* (UID FLAGS)" -> reply("* 1 FETCH (UID 1 FLAGS ())")
                    command.startsWith("UID FETCH ") -> reply("* 1 FETCH (UID 1)")
                    command.startsWith("FETCH ") && "BODY.PEEK[" in command -> {
                        val section = command.substringAfter("BODY.PEEK[").substringBefore(']')
                        val part = when {
                            section == "TEXT" || section == "1" -> {
                                fetchedBodies.add(requireNotNull(folderPath.get()))
                                body
                            }
                            section.startsWith("HEADER.FIELDS") -> "\r\n"
                            else -> return@LocalImapPeer false
                        }
                        val origin = if ("]<" in command) "<0>" else ""
                        val requestedMetadata = if ("ENVELOPE" in command) "$metadata " else ""
                        reply("* 1 FETCH (${requestedMetadata}BODY[$section]$origin {${part.length}}\r\n$part)")
                    }
                    command.startsWith("FETCH ") -> reply("* 1 FETCH ($metadata)")
                    command == "CLOSE" || command == "UNSELECT" -> Unit
                    else -> return@LocalImapPeer false
                }
                reply("$tag OK done")
                true
            }.use { peer ->
                val account = owner.copy(imapPort = peer.port, secret = SecretVault().seal(owner.id, "test-password"))
                val inboxLetter = letter(inbox, 1)
                val sentLetter = letter(sent, 1)
                LocalStore(context).use { db ->
                    db.putAccount(account)
                    db.putMessage(inboxLetter)
                }
                fun reopen() = MailRepository(context, MailGateway(context, peer.clientFactory))
                val first = reopen()
                first.load()
                first.allowMobileArchive(true)
                first.startArchive(listOf(owner.id))
                try {
                    first.syncSearchArchive()
                    LocalStore(context).use { db ->
                        assertEquals(inboxLetter.body, db.archive.body(inboxLetter))
                        assertFalse(db.archive.coverage(owner.id).complete)
                        assertEquals(1, db.archive.progress().getValue(owner.id).saved)
                    }
                    val fetchesBeforePause = commands.count { it == "UID FETCH 1:* (UID FLAGS)" }
                    assertTrue(fetchesBeforePause >= 1)
                    first.pauseArchive()

                    disconnected.set(false)
                    val resumed = reopen()
                    resumed.load()
                    assertTrue(resumed.archiveStatus.value.paused)
                    val before = commands.size
                    resumed.syncSearchArchive()
                    assertEquals("Paused after restart, opened an IMAP connection", before, commands.size)
                    resumed.startArchive(listOf(owner.id))
                    resumed.syncSearchArchive()
                    LocalStore(context).use { db ->
                        val progress = db.archive.progress().getValue(owner.id)
                        assertEquals("IMAP commands: $commands; archive errors: ${resumed.archiveStatus.value.errors}",
                            2, progress.saved)
                        assertEquals(2, progress.total)
                        assertTrue(progress.ready)
                        assertEquals(body, db.archive.body(sentLetter))
                        assertTrue(db.message(inboxLetter.id)!!.unread)
                    }
                    assertEquals(listOf("Sent"), fetchedBodies.toList())
                    resumed.syncSearchArchive()
                    assertEquals("Repeated the completed body download", listOf("Sent"), fetchedBodies.toList())
                    assertFalse(commands.any { it.contains("STORE ", ignoreCase = true) })
                    assertNull(peer.problem.get())
                } finally {
                    first.pauseArchive()
                }
            }
        }
    }
}
