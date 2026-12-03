package app.giovchat.compose

import app.giovchat.core.AttachmentProblem
import app.giovchat.core.GiovAttachmentPolicy
import app.giovchat.core.GiovPickedFile
import app.giovchat.core.MAX_ATTACHED_FILES
import app.giovchat.core.validateAttachments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInPickerTest {
    @Test
    fun imagesOnlyGoToThePhotoPickerAndASingleTypeNarrowsIt() {
        val many = pickSourceFor(listOf("image/jpeg", "image/png"))
        assertTrue(many is GiovPickSource.Photos)
        assertEquals(null, (many as GiovPickSource.Photos).mimeType)
        val one = pickSourceFor(listOf("image/png")) as GiovPickSource.Photos
        assertEquals("image/png", one.mimeType)
    }

    @Test
    fun anythingElseOpensTheDocumentPickerWhichAlsoBrowsesPhotos() {
        assertEquals(GiovPickSource.Documents, pickSourceFor(listOf("image/png", "application/pdf")))
        assertEquals(GiovPickSource.Documents, pickSourceFor(listOf("application/pdf")))
        assertEquals(GiovPickSource.Documents, pickSourceFor(emptyList()))
    }

    @Test
    fun whatTheBuiltInPickerReturnsIsCheckedForTypeSizeAndCount() {
        val policy = GiovAttachmentPolicy(enabled = true, allowedTypes = listOf("image/jpeg", "application/pdf"), maxSizeMb = 1.0)
        fun file(name: String, type: String, size: Long) = GiovPickedFile(name, type, size) { error("not opened") }
        val big = file("big.jpg", "image/jpeg", 2L * 1024 * 1024)
        val exe = file("setup.exe", "application/x-msdownload", 1)
        val ok = (0 until MAX_ATTACHED_FILES).map { file("$it.pdf", "application/pdf", 10) }
        val check = validateAttachments(listOf(big, exe) + ok, policy, existingCount = 1)
        assertEquals(MAX_ATTACHED_FILES - 1, check.accepted.size)
        assertTrue(check.problems[0] is AttachmentProblem.TooLarge)
        assertTrue(check.problems[1] is AttachmentProblem.TypeNotAllowed)
        assertTrue(check.problems[2] is AttachmentProblem.TooMany)
    }
}
