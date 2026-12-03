package app.giovchat.compose

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import app.giovchat.core.GiovNpsBlock
import app.giovchat.core.GiovNpsCardState
import app.giovchat.core.GiovRatingFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class NpsModelsTest {
    private val block = GiovNpsBlock("n", 1000)

    @Test
    fun pendingToAnsweredToChangedToClosed() {
        var model = NpsCardModel()
        assertNull("nothing picked yet", model.beginSend())
        model = model.select(0).withComment("  Meh ")
        val (sending, choice) = model.beginSend()!!
        assertEquals("a score of 0 is a real choice", NpsChoice(0, "Meh"), choice)
        assertTrue(sending.sending)
        assertNull("one answer at a time", sending.beginSend())
        val answered = block.copy(score = 0, comment = "Meh")
        model = sending.sent()
        assertEquals(GiovNpsCardState.Answered(0, "Meh", true), model.card(answered, 0))
        model = model.beginEditing(answered)
        assertEquals(GiovNpsCardState.Form(0, "Meh", true), model.card(answered, 0))
        model = model.cancelEditing()
        assertEquals(GiovNpsCardState.Answered(0, "Meh", true), model.card(answered, 0))
        assertEquals(GiovNpsCardState.Answered(0, "Meh", false), model.card(answered, 1000))
    }

    @Test
    fun outOfRangeScoresAreIgnoredAndABlankCommentIsLeftOut() {
        assertNull(NpsCardModel().select(11).selected)
        assertNull(NpsCardModel().select(-1).selected)
        assertNull(NpsCardModel().select(5).withComment("   ").beginSend()!!.second.comment)
        assertEquals(1000, NpsCardModel().withComment("x".repeat(1500)).comment.length)
    }

    @Test
    fun aFailedSendKeepsTheChoiceAndAClosedRefusalLocksTheCard() {
        val (sending, _) = NpsCardModel().select(6).withComment("slow").beginSend()!!
        val failed = sending.failed(GiovRatingFailure.Retry)
        assertTrue(failed.editing && !failed.sending)
        assertEquals(GiovNpsCardState.Form(6, "slow", false), failed.card(block, 0))
        assertEquals(GiovNpsCardState.Closed, sending.failed(GiovRatingFailure.Closed).card(block, 0))
        assertEquals(GiovNpsCardState.Closed, sending.failed(GiovRatingFailure.NotFound).card(block, 0))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h900dp")
class NpsUiTest {
    @get:Rule
    val rule = createComposeRule()

    private fun card(closesAt: Long, extra: Map<String, Any?> = emptyMap()) = mapOf(
        "id" to "n1", "role" to "agent", "content" to "How likely are you to recommend Acme?", "createdAt" to EPOCH + 10, "isAutomated" to true,
        "blocks" to listOf(mapOf("type" to "nps", "requestId" to "nreq-1", "closesAt" to closesAt) + extra),
    )

    @Test
    fun theCardIsAnsweredWithAScoreAndACommentThenShowsThanksAndCanBeChanged() {
        val rig = UiRig(rule)
        rig.show()
        rig.begin()
        rig.socket.receiveRaw(jsonValue(card(System.currentTimeMillis() + 3_600_000)).toString())
        rig.settle()
        rule.onNodeWithTag("giov-nps-card").assertIsDisplayed()
        for (n in 0..10) rule.onNodeWithTag("giov-nps-score-$n").assertExists()
        rule.onNodeWithContentDescription("0 out of 10").assertExists()
        rule.onNodeWithTag("giov-nps-send").performScrollTo().performClick()
        assertEquals("Send waits for a score", 0, rig.server.count("nps"))
        rule.onNodeWithTag("giov-nps-score-9").performScrollTo().performClick()
        rule.onNodeWithTag("giov-nps-comment").performScrollTo().performTextInput("Quick answer")
        rule.onNodeWithTag("giov-nps-send").performScrollTo().performClick()
        rig.settle()
        assertEquals(1, rig.server.count("nps"))
        rule.onNodeWithText("Thanks · 9/10").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Quick answer").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("giov-nps-change").performScrollTo().performClick()
        rig.settle()
        rule.onNodeWithTag("giov-nps-cancel").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("giov-nps-score-0").performScrollTo().performClick()
        rule.onNodeWithTag("giov-nps-send").performScrollTo().performClick()
        rig.settle()
        assertEquals(2, rig.server.count("nps"))
        rule.onNodeWithText("Thanks · 0/10").performScrollTo().assertIsDisplayed()
        rig.finish()
    }

    @Test
    fun aFailedAnswerShowsTheMessageAndAClosedRefusalMakesItReadOnly() {
        val rig = UiRig(rule)
        rig.server.npsStatus = 500
        rig.show()
        rig.begin()
        rig.socket.receiveRaw(jsonValue(card(System.currentTimeMillis() + 3_600_000)).toString())
        rig.settle()
        rule.onNodeWithTag("giov-nps-score-4").performScrollTo().performClick()
        rule.onNodeWithTag("giov-nps-send").performScrollTo().performClick()
        rig.settle()
        rule.onNodeWithTag("giov-nps-error").performScrollTo().assertIsDisplayed()
        assertEquals(
            "announced to screen readers",
            androidx.compose.ui.semantics.LiveRegionMode.Polite,
            rule.onNodeWithTag("giov-nps-error").fetchSemanticsNode().config[SemanticsProperties.LiveRegion],
        )
        rig.server.npsStatus = 409
        rule.onNodeWithTag("giov-nps-send").performScrollTo().performClick()
        rig.settle()
        rule.onNodeWithTag("giov-nps-closed").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("This survey has closed.").performScrollTo().assertIsDisplayed()
        rig.finish()
    }

    @Test
    fun aCardPastItsDeadlineIsReadOnlyAndAnAnsweredOneHasNoChange() {
        val rig = UiRig(rule)
        rig.show()
        rig.begin()
        rig.socket.receiveRaw(jsonValue(card(System.currentTimeMillis() - 1_000)).toString())
        rig.settle()
        rule.onNodeWithTag("giov-nps-closed").performScrollTo().assertIsDisplayed()
        rig.socket.receiveRaw(jsonValue(card(System.currentTimeMillis() - 1_000, mapOf("score" to 8)) + ("id" to "n2") + ("blocks" to listOf(mapOf("type" to "nps", "requestId" to "nreq-2", "closesAt" to System.currentTimeMillis() - 1_000, "score" to 8)))).toString())
        rig.settle()
        rule.onNodeWithText("Thanks · 8/10").performScrollTo().assertIsDisplayed()
        rule.onAllNodesWithTag("giov-nps-change").assertCountEquals(0)
        assertFalse(rig.ui.messages.isEmpty())
        rig.finish()
    }
}
