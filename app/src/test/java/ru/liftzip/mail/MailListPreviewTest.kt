package ru.liftzip.mail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MailListPreviewTest {
    private val forwarded = MailItem("m", "a", sender="Сервис", senderEmail="s@example.org",
        recipients="r@example.org", subject="Fwd: Документы", date=1,
        body="-------- Пересылаемое сообщение --------\r\n" +
            "От кого: Склад <stock@example.org>\r\nКому: Сервис\r\nДата: 12 декабря\r\nТема: Заказ\r\n\r\n",
        attachments=listOf(Attachment("1", "order.pdf", "application/pdf", 2048)))

    private val reply = forwarded.copy(subject="Re: Документы", attachments=emptyList())
    private val sentAt = "четверг, 5 ноября 2026\u202fг. в 14:30"

    @Test fun replyPreviewStopsBeforeWrappedAttributionWithoutChangingCachedMail() {
        val source = "Есть в наличии.\r\n12 × 6,50 = 78\r\n\r\n$sentAt +03:00\r\n" +
            "от\u00a0Склад <stock@example.org>:\r\n> Предыдущий вопрос"
        val full = reply.copy(body=source)
        val cached = MailContent.preview(full)
        for (mail in listOf(full, cached)) {
            assertEquals("Есть в наличии. 12 × 6,50 = 78", MailContent.listPreview(mail).text)
            assertEquals(source, mail.body)
            assertTrue(MailContent.matches(mail, listOf("предыдущий")))
        }
    }

    @Test fun flattenedOrTruncatedMailHeaderDoesNotLeakIntoTheAnswer() {
        val answer = "Готово к выдаче."
        val inline = "$answer $sentAt от Офис <office@example.org>: Прошлый вопрос"
        val longAuthor = "$answer\n$sentAt +0300 от " + "Отдел ".repeat(45) + "<office@example.org>:\n> Вопрос"
        assertEquals(answer, MailContent.listPreview(reply.copy(body=inline)).text)
        assertEquals(answer, MailContent.listPreview(MailContent.preview(reply.copy(body=longAuthor))).text)
    }

    @Test fun quoteBoundariesKeepCurrentTextIncludingBottomPostedReplies() {
        val header = "On Tue, 3 Nov 2026, Service <service@example.org> wrote:"
        for (body in listOf("Получено\n$header\n> Запрос", "$header\n> Запрос\n\nПолучено",
            "Получено\n\n> Запрос", "Получено\n5 ноября 2026 г., 10:00 Склад писал(а):\nЗапрос")) {
            assertEquals("Получено", MailContent.listPreview(reply.copy(body=body)).text)
        }
    }

    @Test fun realDeadlinesAndInlineAnswersStayVisible() {
        val deadline = "четверг, 5 ноября 2026 г. в 14:30"
        assertEquals("Срок выдачи $deadline", MailContent.listPreview(reply.copy(body="Срок выдачи\n$deadline")).text)
        assertEquals("Доставка $deadline от склада до офиса", MailContent.listPreview(
            reply.copy(body="Доставка $deadline от склада до офиса")).text)
        assertEquals("Сроки > Первый? Сегодня > Второй? Завтра", MailContent.listPreview(
            reply.copy(body="Сроки\n> Первый?\nСегодня\n> Второй?\nЗавтра")).text)
        val inline = "Ответ ниже\n$sentAt +03:00 от Склад <stock@example.org>:\n> Срок?\nЗавтра"
        assertTrue(MailContent.listPreview(reply.copy(body=inline)).text.endsWith("Завтра"))
    }

    @Test fun forwardedPreviewSkipsTheEnvelopeButKeepsTheActualBodyAndSource() {
        val source = forwarded.body + "Товар готов.\nКод АБ___01."
        val cached = forwarded.copy(body=source, previewOnly=true)
        assertEquals("Товар готов. Код АБ___01.", MailContent.listPreview(cached).text)
        assertEquals(source, cached.body)
        assertEquals("1 вложение · 2 КБ", MailContent.listPreview(forwarded).text)
        assertEquals("Товар готов. Код АБ___01.", MailContent.listPreview(cached.copy(body="--\n$source")).text)
        assertEquals("Передайте в отдел снабжения", MailContent.snippet("Передайте в отдел снабжения\n\n$source"))
    }

    @Test fun nestedAndInlineForwardMarkersDoNotHideTheFirstRealLine() {
        val inner = "> ---- Forwarded message ----\n> From: Shop\n> To: Service\n> Subject: Details\n>\n> Ready for pickup"
        assertEquals("Ready for pickup", MailContent.snippet(forwarded.body + inner))
        assertEquals("Паспорт готов", MailContent.snippet("[image: logo]\n——— Пересланное\u00a0письмо ——— Паспорт готов"))
        assertEquals("Детали в пути", MailContent.snippet("-----Original Message-----\nSent: Tue\n\nДетали в пути"))
        assertEquals("Пересылаемое сообщение отправлено", MailContent.snippet("Пересылаемое сообщение отправлено"))
        assertEquals("Дата: завтра Кому: на склад", MailContent.snippet("Дата: завтра\nКому: на склад"))
    }

    @Test fun longForwardEnvelopeDoesNotConsumeTheWholeCachedPreview() {
        val original = forwarded.body.replace("Кому: Сервис", "Кому: " + "manager@example.org, ".repeat(20)) +
            "Груз принят. " + "Позиция 1. ".repeat(300)
        val full = forwarded.copy(body=original)
        val preview = MailContent.preview(full)
        assertTrue(MailContent.listPreview(preview).text.startsWith("Груз принят."))
        assertTrue(preview.body.length <= MailContent.PREVIEW_LENGTH)
        assertEquals(original, MailContent.forStorage(preview, original).body)
        assertEquals("1 вложение · 2 КБ", MailContent.listPreview(full.copy(
            body=original.take(MailContent.PREVIEW_LENGTH), previewOnly=true)).text)
    }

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
