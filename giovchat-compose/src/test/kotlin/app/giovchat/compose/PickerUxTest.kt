package app.giovchat.compose

import android.net.Uri
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import app.giovchat.core.GiovPickedFile
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h900dp")
class PickerUxTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun aFileTheProviderCannotDescribeIsKeptSoTheVisitorIsToldWhyItWasRefused() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val uri = Uri.parse("content://giov.test/docs/7")
        Shadows.shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(ByteArray(1234)))
        val file = describeUri(context, uri)
        assertEquals("no type reported: the policy check refuses it by name", "", file.mimeType)
        assertEquals("no size reported: counted by reading it", 1234L, file.size)
    }

    @Test
    fun aPickHoldingMoreFilesThanFitSaysUpToNFiles() {
        val rig = UiRig(rule)
        val picker: GiovAttachmentPicker = {
            (1..6).map { GiovPickedFile.bytes("p$it.png", "image/png", byteArrayOf(1, 2, 3)) }
        }
        rig.show(picker = picker)
        rig.begin()
        rule.onNodeWithTag("giov-attach").performClick()
        rig.settle()
        rule.onNodeWithText("You can attach up to 5 files at a time.").assertExists()
        rig.finish()
    }
}
