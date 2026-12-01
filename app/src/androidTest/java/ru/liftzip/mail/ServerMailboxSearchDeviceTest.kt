package ru.liftzip.mail

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServerMailboxSearchDeviceTest {
    @Test fun findsAnUncachedBodyAcrossFoldersWithoutDownloadingBodiesOrSettingSeen(): Unit = runBlocking {
        val commands = CopyOnWriteArrayList<String>()
        LocalImapPeer { line, reply ->
            val tag = line.substringBefore(' ')
            val cmd = line.substringAfter(' ')
            when {
                cmd.startsWith("LIST ") -> {
                    reply("* LIST (\\HasNoChildren) \"/\" INBOX")
                    reply("* LIST (\\Sent) \"/\" Sent")
                    reply("* LIST (\\Noselect) \"/\" Container")
                }
                cmd.startsWith("UID SEARCH ") -> { commands.add(cmd); reply("* SEARCH 1") }
                cmd.startsWith("UID FETCH ") -> { commands.add(cmd); reply("* 1 FETCH (UID 1)") }
                cmd.startsWith("FETCH ") -> {
                    commands.add(cmd)
                    val address = "((\"Buyer\" NIL \"user\" \"example.test\"))"
                    val envelope = "(NIL \"Order\" $address $address $address $address NIL NIL NIL \"<order@example.test>\")"
                    reply("* 1 FETCH (UID 1 FLAGS () ENVELOPE $envelope INTERNALDATE \"30-Nov-2026 12:00:00 +0000\" RFC822.SIZE 900)")
                }
                cmd == "CLOSE" || cmd == "UNSELECT" -> Unit
                else -> return@LocalImapPeer false
            }
            reply("$tag OK done")
            true
        }.use { peer ->
            val app = ApplicationProvider.getApplicationContext<Context>()
            val account = MailAccount(id="test",name="Test",email="user@example.test",provider=Provider.CUSTOM,
                imapHost="localhost",imapPort=peer.port,smtpHost="localhost")
            val cached = MailItem("test:7:1",account.id,uid=1,validity=7,sender="Sender",senderEmail="sender@example.test",
                recipients=account.email,subject="Already on phone",body="",date=0,contentCached=false)
            val pages = mutableListOf<SearchFolderPage>()
            val errors = MailGateway(app,peer.clientFactory).searchMailbox(account,"dummy",MailboxQuery("AB123",account.id),listOf(cached)) { pages.add(it) }
            assertEquals(emptyList<String>(), errors)
            assertEquals(listOf("INBOX","Sent"), pages.map { it.folder.path })
            assertEquals(cached, pages.first().messages.single())
            val sent = pages.last().messages.single()
            assertEquals(FolderRules.id("test","Sent",7,1), sent.id)
            assertEquals("Order", sent.subject)
            assertTrue(sent.searchOnly)
            assertFalse(sent.contentCached)
            assertEquals(2, commands.count { it == "UID SEARCH UNDELETED TEXT ab123" })
            assertFalse(commands.any { it.contains("BODY[]") || it.contains("BODY.PEEK[]") || it.startsWith("STORE ") })
        }
    }
}
