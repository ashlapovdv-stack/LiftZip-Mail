package ru.liftzip.mail

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.Properties
import org.eclipse.angus.mail.iap.CommandFailedException
import org.eclipse.angus.mail.imap.protocol.IMAPProtocol
import org.junit.Assert.*
import org.junit.Test

class ServerSearchTest {
    private fun protocol(reply: String, sent: ByteArrayOutputStream) = IMAPProtocol(
        reply.byteInputStream(), PrintStream(sent, true, "UTF-8"),
        Properties().apply { setProperty("mail.imap.reusetagprefix", "true") }, false
    )

    @Test fun searchUsesServerTextAndReturnsStableUnsignedUids() {
        val sent = ByteArrayOutputStream()
        val reply = "* SEARCH 7 4000000000\r\nA0 OK search completed\r\n"
        val uids = searchUids(protocol(reply, sent), listOf("ab123/bl2", "abc\"def"))
        assertArrayEquals(longArrayOf(7, 4_000_000_000L), uids)
        assertEquals("A0 UID SEARCH UNDELETED TEXT ab123/bl2 TEXT \"abc\\\"def\"\r\n", sent.toString("UTF-8"))
    }

    @Test fun russianSearchUsesUtf8AndAnEmptyResultIsSuccessful() {
        val sent = ByteArrayOutputStream()
        val reply = "+ send literal\r\n* SEARCH\r\nA0 OK search completed\r\n"
        assertEquals(0, searchUids(protocol(reply, sent), listOf("лифт")).size)
        assertEquals("A0 UID SEARCH CHARSET UTF-8 UNDELETED TEXT {8}\r\nлифт\r\n", sent.toString("UTF-8"))
    }

    @Test fun virtualFoldersFilterOnTheServerBeforePaging() {
        for ((scope, key) in listOf(MailFolder.UNREAD to "UNSEEN", MailFolder.STARRED to "FLAGGED")) {
            val sent = ByteArrayOutputStream()
            searchUids(protocol("* SEARCH\r\nA0 OK complete\r\n", sent), listOf("item"), scope)
            assertTrue(sent.toString("UTF-8").contains("UID SEARCH UNDELETED $key TEXT item"))
        }
    }

    @Test fun aServerErrorIsNotAnEmptySuccessfulSearch() {
        val sent = ByteArrayOutputStream()
        assertThrows(CommandFailedException::class.java) {
            searchUids(protocol("A0 NO search disabled\r\n", sent), listOf("part"))
        }
    }
}
