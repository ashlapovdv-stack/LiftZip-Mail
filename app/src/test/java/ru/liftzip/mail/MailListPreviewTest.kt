package ru.liftzip.mail

import org.junit.Assert.assertEquals
import org.junit.Test

class MailListPreviewTest {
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
