package ru.liftzip.mail

import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import java.io.InputStream
import java.util.Properties
import org.junit.Assert.*
import org.junit.Test

class SearchArchiveTest {
    @Test fun mobileIsOptInAndWiFiMayBeMetered() {
        assertFalse(ArchiveNetwork.allowed(false,internet=true,wifi=false))
        assertTrue(ArchiveNetwork.allowed(false,internet=true,wifi=true))
        assertTrue(ArchiveNetwork.allowed(true,internet=true,wifi=false))
        assertFalse(ArchiveNetwork.allowed(true,internet=false,wifi=false))
    }

    @Test fun offlineArchiveKeepsBothReadableAlternativesAndInlineAttachmentMetadata() {
        val plain=MimeBodyPart().apply{setText("Текст для поиска","UTF-8")}
        val html=MimeBodyPart().apply{setContent("<b>Форматирование</b>","text/html; charset=UTF-8")}
        val image=object: MimeBodyPart(){
            override fun getInputStream(): InputStream=throw AssertionError("Inline payload requested")
        }.apply{setText("pixels");setHeader("Content-Type","image/png");setHeader("Content-ID","<logo>")}
        val related=MimeBodyPart().apply{setContent(MimeMultipart("related").apply{addBodyPart(html);addBodyPart(image)})}
        val message=MimeMessage(Session.getInstance(Properties())).apply{
            setContent(MimeMultipart("alternative").apply{addBodyPart(plain);addBodyPart(related)});saveChanges()
        }
        val result=MimeReader(archiveText=true,htmlToText={ "Форматирование" }).read(message)
        assertEquals("Текст для поиска",result.text)
        assertTrue(result.html.contains("<b>Форматирование</b>"))
        assertEquals(listOf("logo"),result.attachments.map{it.contentId})
    }

    @Test fun fullTextIncludesTheTailAndLeavesAttachmentBytesUntouched() {
        val tail="номер ДК-5198"
        val body="ab ".repeat(185000)+tail
        val text=MimeBodyPart().apply{setText(body,"UTF-8")}
        val file=object: MimeBodyPart(){
            override fun getInputStream(): InputStream=throw AssertionError("Attachment payload requested")
        }.apply{setText("file payload");fileName="invoice.txt";disposition=Part.ATTACHMENT}
        val mail=MimeMessage(Session.getInstance(Properties())).apply{
            setContent(MimeMultipart("mixed").apply{addBodyPart(text);addBodyPart(file)});saveChanges()
        }
        val archived=MimeReader(archiveText=true).read(mail)
        assertTrue(archived.text.endsWith(tail))
        assertEquals(listOf("invoice.txt"),archived.attachments.map{it.name})
        assertFalse(archived.text.contains("file payload"))
    }
}
