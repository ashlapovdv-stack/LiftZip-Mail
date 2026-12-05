package ru.liftzip.mail

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveImapDeviceTest {
    @Test fun incompleteInventoryCannotRemovePreviouslySavedMail(): Unit = runBlocking {
        LocalImapPeer { line, reply ->
            val command=line.substringAfter(' ')
            when {
                command.startsWith("LIST ") -> reply("* LIST (\\HasNoChildren) \"/\" INBOX")
                command=="UID FETCH 1:* (UID FLAGS)" -> reply("* 1 FETCH (UID 1 FLAGS ())")
                command=="UNSELECT" || command=="CLOSE" -> Unit
                else -> return@LocalImapPeer false
            }
            reply(line.substringBefore(' ')+" OK done")
            true
        }.use { peer ->
            peer.arrival(2)
            val account=MailAccount(id="a",name="Test",email="a@example.test",provider=Provider.CUSTOM,
                imapHost="localhost",imapPort=peer.port,smtpHost="localhost")
            var committed=false
            var error: Exception?=null
            MailGateway(ApplicationProvider.getApplicationContext(),peer.clientFactory)
                .archiveMailbox(account,"test",choose={it},visit={_,remote->
                    remote.inventory()
                    committed=true
                },failed={error=it})
            assertFalse(committed)
            val failure = requireNotNull(error) { "Incomplete inventory was not reported" }
            assertTrue(failure.stackTraceToString(), mailErrorChain(failure).any {
                it.message.orEmpty().contains("неполный список")
            })
        }
    }

    @Test fun readOnlyInventoryTracksFlagsAndExcludesExpungingMail(): Unit = runBlocking {
        LocalImapPeer { line, reply ->
            val cmd=line.substringAfter(' ')
            when {
                cmd.startsWith("LIST ") -> reply("* LIST (\\HasNoChildren) \"/\" INBOX")
                cmd=="UID FETCH 1:* (UID FLAGS)" -> {
                    reply("* 1 FETCH (UID 1 FLAGS (\\Flagged))")
                    reply("* 2 FETCH (FLAGS (\\Deleted) UID 4)")
                    reply("* 3 FETCH (UID 8 FLAGS (\\Seen))")
                }
                cmd=="UNSELECT" || cmd=="CLOSE" -> Unit
                else -> return@LocalImapPeer false
            }
            reply(line.substringBefore(' ')+" OK done")
            true
        }.use { peer ->
            peer.arrival(3)
            val app=ApplicationProvider.getApplicationContext<Context>()
            val a=MailAccount(id="a",name="Test",email="archive@example.test",provider=Provider.CUSTOM,
                imapHost="localhost",imapPort=peer.port,smtpHost="localhost")
            val inventories=mutableListOf<List<ArchiveUid>>()
            MailGateway(app,peer.clientFactory).archiveMailbox(a,"dummy",choose={it},visit={f,remote->
                assertEquals("INBOX",f.path)
                assertEquals(7L,remote.validity)
                inventories.add(remote.inventory())
            },failed={throw it})
            assertEquals(listOf(listOf(ArchiveUid(1,true,true),ArchiveUid(8,false,false))),inventories)
        }
    }
}
