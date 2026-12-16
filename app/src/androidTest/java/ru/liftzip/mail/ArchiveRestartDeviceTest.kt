package ru.liftzip.mail

import android.content.Context
import android.net.ConnectivityManager
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Two instrumentation processes on either side of an actual emulator reboot. */
@RunWith(AndroidJUnit4::class)
class ArchiveRestartDeviceTest {
    private val app get() = ApplicationProvider.getApplicationContext<MailApplication>()
    private val accountId = "archive-reboot-fixture"
    private val folder = ServerFolder(accountId, "INBOX", "INBOX", FolderRole.INBOX)
    private fun item(uid: Long) = MailItem(
        id = FolderRules.id(accountId, "INBOX", 7, uid), accountId = accountId, uid = uid, validity = 7,
        sender = "Vendor", senderEmail = "vendor@example.test", recipients = "buyer@example.test",
        subject = "Invoice $uid", body = "Retained body $uid", date = uid, unread = true,
        contentVersion = MailContent.FORMAT_VERSION
    )
    private val fixture get() = app.getSharedPreferences("archive-reboot-test", Context.MODE_PRIVATE)

    @Test fun workSurvivesRebootAndResumesWhenWifiReturns(): Unit = runBlocking {
        val phase = InstrumentationRegistry.getArguments().getString("archiveRestartPhase")
        assumeTrue(phase == "prepare" || phase == "resume")
        val manager = WorkManager.getInstance(app)
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        withTimeout(20_000) { while (connectivity.activeNetwork != null) delay(100) }
        if (phase == "prepare") {
            // After pm clear, MailApplication also opens this fresh database. Let the
            // application finish schema creation before the fixture opens a second helper.
            app.repository.load()
            val port = LocalImapPeer().use { it.port }
            val account = MailAccount(
                id = accountId, name = "Reboot fixture", email = "buyer@example.test", provider = Provider.CUSTOM,
                imapHost = "localhost", imapPort = port, smtpHost = "localhost",
                secret = SecretVault().seal(accountId, "test")
            )
            LocalStore(app).use { db ->
                db.putAccount(account)
                db.putMessage(item(2))
                db.archive.discover(accountId, listOf(folder), System.currentTimeMillis())
                db.archive.inventory(folder, 7, listOf(ArchiveUid(1, true, false), ArchiveUid(2, true, false)), System.currentTimeMillis())
                db.archive.save(item(1))
            }
            val repo = MailRepository(app)
            repo.load()
            repo.startArchive(listOf(accountId))
            val work = withTimeout(15_000) {
                manager.getWorkInfosForUniqueWorkFlow(ArchiveWorker.NAME).first { jobs ->
                    jobs.any { it.state == WorkInfo.State.ENQUEUED }
                }.first { it.state == WorkInfo.State.ENQUEUED }
            }
            assertTrue(fixture.edit().putInt("port", port).putString("work", work.id.toString()).commit())
        } else {
            val id = UUID.fromString(fixture.getString("work", null))
            assertEquals(WorkInfo.State.ENQUEUED, manager.getWorkInfoById(id).get(10, TimeUnit.SECONDS)?.state)
            LocalStore(app).use { db ->
                assertEquals(1, db.archive.progress().getValue(accountId).saved)
                assertEquals(item(1).body, db.archive.body(item(1)))
                assertNull(db.archive.body(item(2)))
            }
            val previousTls = SSLContext.getDefault()
            LocalImapPeer(port = fixture.getInt("port", 0)) { line, reply ->
                val cmd = line.substringAfter(' ')
                when {
                    cmd.startsWith("LIST ") -> reply("* LIST (\\HasNoChildren) \"/\" INBOX")
                    cmd == "UID FETCH 1:* (UID FLAGS)" -> {
                        reply("* 1 FETCH (UID 1 FLAGS ())")
                        reply("* 2 FETCH (UID 2 FLAGS ())")
                    }
                    cmd == "UNSELECT" || cmd == "CLOSE" -> Unit
                    else -> return@LocalImapPeer false
                }
                reply(line.substringBefore(' ') + " OK done")
                true
            }.use { peer ->
                peer.arrival(2)
                // Only this instrumentation process trusts its local fixture.
                SSLContext.setDefault(peer.tlsContext)
                try {
                    val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
                    // Finish the offline part only after the fixture's TLS peer is ready.
                    // Resume with mobile data disabled, as in the actual Wi-Fi-only setting.
                    for (command in listOf("cmd connectivity airplane-mode disable", "svc data disable", "svc wifi enable")) {
                        ParcelFileDescriptor.AutoCloseInputStream(shell.executeShellCommand(command)).use { it.readBytes() }
                    }
                    try {
                        withTimeout(100_000) {
                            while (!ArchiveNetwork.allowed(app)) delay(100)
                            app.repository.archiveStatus.first { it.accounts[accountId]?.ready == true }
                        }
                    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                        val status = app.repository.archiveStatus.value
                        val work = manager.getWorkInfoById(id).get(10, TimeUnit.SECONDS)
                        val progress = status.accounts[accountId]
                        throw AssertionError("Archive after reboot: wifi=${ArchiveNetwork.allowed(app)}, " +
                            "work=${work?.state}, attempts=${work?.runAttemptCount}, " +
                            "enabled=${status.enabled}, saved=${progress?.saved}/${progress?.total}, " +
                            "failed=${progress?.failed}, peer=${peer.problem.get()?.javaClass?.simpleName}", timeout)
                    }
                    LocalStore(app).use { db ->
                        assertEquals(2, db.archive.progress().getValue(accountId).saved)
                        assertEquals(item(2).body, db.archive.body(item(2)))
                    }
                } finally {
                    app.repository.pauseArchive()
                    app.repository.removeAccount(accountId)
                    SSLContext.setDefault(previousTls)
                }
            }
        }
    }
}
