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
