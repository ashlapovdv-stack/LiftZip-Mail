package ru.liftzip.mail

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class AttachmentSizeTest {
    @Test fun exactBoundariesAreAllowedAndUnknownSizesCannotBypassRemainingBudget() {
        val mib = 1024L * 1024
        AttachmentRules.checkSize(20*mib, 5*mib)
        assertThrows(AttachmentRules.SizeExceeded::class.java) {
            AttachmentRules.checkSize(20*mib+1, 0)
        }
        val target = ByteArrayOutputStream()
        val failure = assertThrows(AttachmentRules.SizeExceeded::class.java) {
            AttachmentRules.copyBounded(byteArrayOf(1,2).inputStream(), target, 25*mib-1)
        }
        assertTrue(failure.message.orEmpty().contains("25 МБ"))
        assertEquals(0, target.size())
        assertEquals(2L, AttachmentRules.copyBounded(byteArrayOf(1,2).inputStream(), target, 25*mib-2))
    }
}
