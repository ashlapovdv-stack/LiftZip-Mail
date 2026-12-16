package ru.liftzip.mail

import org.junit.Assert.assertEquals
import org.junit.Test

class PlainDraftLinesTest {
    @Test fun orderParagraphsAndLiteralMarkupSurviveEditorSaveAndRendering() {
        val text = "Первая строка\n\nhttps://example.invalid/?p=1&n=2+3\n<текст>\n\n\nВторая позиция"
        val draft = ComposeDraft(accountId="sender", body=text)
        val edited = ComposerHtml.replace(draft, ComposerHtml.initial(draft))
        assertEquals(text, edited.body)
        assertEquals(text, ComposeCodec.snapshot(edited).text)
        assertEquals(text, ComposeContent.render(edited).plain)
    }
}
