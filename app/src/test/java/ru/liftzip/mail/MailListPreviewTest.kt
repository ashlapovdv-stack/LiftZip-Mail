package ru.liftzip.mail

import org.junit.Assert.assertEquals
import org.junit.Test

class MailListPreviewTest {
    @Test fun layoutKeysAreStableAndUnknownValuesUseTheDefault() {
        assertEquals(MailLayout.BY_DATE, MailLayout.fromKey(null))
        assertEquals(MailLayout.BY_DATE, MailLayout.fromKey("old-value"))
        assertEquals(MailLayout.LABELS, MailLayout.fromKey("labels"))
        MailLayout.entries.forEach { assertEquals(it, MailLayout.fromKey(it.key)) }
    }

    @Test fun attachmentsReplaceSignatureNoiseButNotAnActualMessage() {
        val photo = Attachment("1","page.jpg","image/jpeg",1024)
        val logo = photo.copy(path="2", contentId="logo")
        val body = "-- \r\n__________\r\nПодпись"
        val message = MailItem("m","a",sender="S",senderEmail="s@example.org",recipients="r@example.org",
            subject="Документы",body=body,date=1,attachments=listOf(photo,logo,photo.copy(path="3",size=2048)))
        assertEquals("2 вложения · 3 КБ", MailContent.listPreview(message).text)
        assertEquals(body, message.body)
        assertEquals("Документы готовы", MailContent.listPreview(message.copy(body="Документы готовы")).text)
        assertEquals("1 вложение", MailContent.listPreview(message.copy(attachments=listOf(photo.copy(size=-1)))).text)
        assertEquals(false, MailContent.listPreview(message.copy(attachments=listOf(logo))).hasFiles)
    }

    @Test fun leadingSignatureAndSeparatorLinesDoNotReplaceReadableText() {
        val body = "--\r\n   ___________________\r\n\r\nПоставка запчастей\nдля лифтов"
        assertEquals("Поставка запчастей для лифтов", MailContent.snippet(body))
        assertEquals("Счёт готов", MailContent.snippet("[image: logo]\n———\nСчёт готов"))
        assertEquals("", MailContent.snippet("--\n____________________"))
    }

    @Test fun filenameAndPartsNumbersKeepTheirMeaning() {
        val text = "АБ___01 — DCSS-5, IMG_0001.jpg, -15 °C"
        assertEquals(text, MailContent.snippet(text))
        assertEquals("--option=test", MailContent.snippet("--option=test"))
    }
}
