package app.giovchat.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.giovchat.core.GIOV_NPS_SCORES
import app.giovchat.core.GiovChatException
import app.giovchat.core.GiovNpsBlock
import app.giovchat.core.GiovNpsCardState
import app.giovchat.core.GiovRatingFailure
import app.giovchat.core.npsFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// The NPS survey card (an `nps` block): the scores 0 to 10, an optional comment and Send; "Thanks" with the score after,
// which the visitor may change until the window closes. The decisions are in app.giovchat.core.Nps.kt; this file keeps
// the visitor's local choices in a small immutable model (tested without a UI) and draws them.

/** What the visitor chose to send. */
internal data class NpsChoice(val score: Int, val comment: String?)

/** What the visitor has done to one NPS card on this device. Immutable: every step returns the next model. */
internal data class NpsCardModel(
    val selected: Int? = null,
    val comment: String = "",
    val editing: Boolean = false,
    val sending: Boolean = false,
    /** Read-only after a refusal (`nps_closed`, `request_not_found`). */
    val lock: GiovRatingFailure? = null,
    /** The failure to show above Send (retry), if any. */
    val failure: GiovRatingFailure? = null,
) {
    fun card(block: GiovNpsBlock, now: Long): GiovNpsCardState = GiovNpsCardState.make(block, now, editing, selected, comment, lock)

    fun select(score: Int): NpsCardModel = if (sending || score !in GIOV_NPS_SCORES) this else copy(selected = score)

    fun withComment(text: String): NpsCardModel = copy(comment = GiovNpsCardState.clampComment(text))

    fun beginEditing(block: GiovNpsBlock): NpsCardModel =
        if (sending) this else copy(selected = block.score, comment = block.comment.orEmpty(), failure = null, editing = true)

    fun cancelEditing(): NpsCardModel = if (sending) this else copy(editing = false, failure = null)

    /** Send: the model while it goes, and the choice to submit; null when nothing is picked or an answer is on its way. */
    fun beginSend(): Pair<NpsCardModel, NpsChoice>? {
        val score = selected
        if (sending || score == null) return null
        val text = comment.trim()
        return copy(sending = true, failure = null, editing = false) to NpsChoice(score, text.ifEmpty { null })
    }

    fun sent(): NpsCardModel = copy(sending = false, editing = false, failure = null, selected = null, comment = "")

    /** Refused as closed: read-only; anything else brings the form back with the choice kept and a sentence to show. */
    fun failed(reason: GiovRatingFailure): NpsCardModel = when (reason) {
        GiovRatingFailure.Closed, GiovRatingFailure.NotFound, GiovRatingFailure.Unsupported ->
            copy(sending = false, lock = GiovRatingFailure.Closed, editing = false, failure = null)
        else -> copy(sending = false, editing = true, failure = reason)
    }
}

private fun Throwable.asNpsFailure(): GiovRatingFailure = (this as? GiovChatException)?.npsFailure ?: GiovRatingFailure.Retry

/** The NPS card. [onAnswer] answers it and throws the controller's [GiovChatException]. */
@Composable
internal fun NpsCard(block: GiovNpsBlock, onAnswer: suspend (Int, String?) -> Unit, modifier: Modifier = Modifier) {
    val look = LocalGiovLook.current
    val strings = look.strings.nps
    var model by remember(block.requestId) { mutableStateOf(NpsCardModel()) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val scope = rememberCoroutineScope()

    // Read-only from `closesAt` on, without waiting for another update.
    LaunchedEffect(block.closesAt) {
        while (true) {
            val wait = block.closesAt - System.currentTimeMillis()
            if (wait <= 0) {
                now = System.currentTimeMillis()
                break
            }
            delay(minOf(wait, 3_600_000L))
            now = System.currentTimeMillis()
        }
    }

    fun send() {
        val (next, choice) = model.beginSend() ?: return
        model = next
        scope.launch {
            try {
                onAnswer(choice.score, choice.comment)
                model = model.sent()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                model = model.failed(e.asNpsFailure())
            }
        }
    }

    Box(modifier.testTag("giov-nps-card")) {
        when (val card = model.card(block, now)) {
            GiovNpsCardState.Closed -> BasicText(strings.closed, style = look.hintStyle.copy(fontSize = 13.sp), modifier = Modifier.testTag("giov-nps-closed"))
            is GiovNpsCardState.Answered -> NpsAnswered(card, onChange = { model = model.beginEditing(block) }, changeEnabled = !model.sending)
            is GiovNpsCardState.Form -> NpsForm(
                card = card,
                failure = model.failure,
                sending = model.sending,
                onSelect = { model = model.select(it) },
                onComment = { model = model.withComment(it) },
                onSend = ::send,
                onCancel = { model = model.cancelEditing() },
            )
        }
    }
}

@Composable
private fun NpsAnswered(card: GiovNpsCardState.Answered, onChange: () -> Unit, changeEnabled: Boolean) {
    val look = LocalGiovLook.current
    val strings = look.strings.nps
    val rating = look.strings.rating
    Column(
        Modifier.semantics { contentDescription = "${rating.yourRating}: ${strings.scoreLabel(card.score)}" },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BasicText(
            strings.thanks(card.score),
            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = look.onAgentBubble),
            modifier = Modifier.testTag("giov-nps-thanks"),
        )
        val comment = card.comment
        if (!comment.isNullOrEmpty()) BasicText(comment, style = TextStyle(fontSize = 13.sp, color = look.secondaryText))
        if (card.canChange) {
            Box(
                Modifier
                    .testTag("giov-nps-change")
                    .defaultMinSize(minHeight = 48.dp)
                    .clickable(enabled = changeEnabled, role = Role.Button, onClick = onChange),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicText(rating.change, style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = look.primary))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NpsForm(
    card: GiovNpsCardState.Form,
    failure: GiovRatingFailure?,
    sending: Boolean,
    onSelect: (Int) -> Unit,
    onComment: (String) -> Unit,
    onSend: () -> Unit,
    onCancel: () -> Unit,
) {
    val look = LocalGiovLook.current
    val strings = look.strings.nps
    val rating = look.strings.rating
    Column(
        Modifier.semantics { contentDescription = strings.scale },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FlowRow(
            Modifier.selectableGroup().semantics { contentDescription = strings.scale },
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            for (score in GIOV_NPS_SCORES) {
                val on = card.selected == score
                val label = strings.scoreLabel(score)
                Box(
                    Modifier
                        .testTag("giov-nps-score-$score")
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(if (on) look.primary.copy(alpha = 0.14f) else Color.Transparent)
                        .border(if (on) 2.dp else 1.dp, if (on) look.primary else look.inputBorder, CircleShape)
                        .semantics { contentDescription = label }
                        .selectable(selected = on, enabled = !sending, role = Role.RadioButton, onClick = { onSelect(score) }),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        score.toString(),
                        style = TextStyle(fontSize = 15.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal, color = if (on) look.primary else look.onAgentBubble),
                        modifier = Modifier.clearAndSetSemantics { },
                    )
                }
            }
        }
        // The ends of the scale are spoken once, by the group's name, so they are hidden from the reader here.
        Row(Modifier.fillMaxWidth().clearAndSetSemantics { }, horizontalArrangement = Arrangement.SpaceBetween) {
            BasicText(strings.low, style = look.hintStyle.copy(fontSize = 12.sp))
            BasicText(strings.high, style = look.hintStyle.copy(fontSize = 12.sp))
        }
        run {
            val inputStyle = look.style.text(TextStyle(fontSize = 14.sp, color = look.text), look.style.input)
            val fieldShape = RoundedCornerShape(12.dp)
            val placeholder = rating.commentPlaceholder
            BasicTextField(
                value = card.comment,
                onValueChange = onComment,
                minLines = 2,
                maxLines = 4,
                textStyle = inputStyle,
                cursorBrush = SolidColor(look.primary),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("giov-nps-comment")
                    .semantics { contentDescription = placeholder },
                decorationBox = { inner ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(look.inputFill, fieldShape)
                            .border(1.dp, look.inputBorder, fieldShape)
                            .padding(10.dp),
                    ) {
                        if (card.comment.isEmpty()) BasicText(placeholder, style = look.hintStyle)
                        inner()
                    }
                },
            )
        }
        val problem = failure?.let { rating.describe(it) }
        if (problem != null) {
            BasicText(
                problem,
                style = look.errorStyle.copy(fontSize = 13.sp),
                modifier = Modifier.testTag("giov-nps-error").semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val canSend = card.selected != null && !sending
            Box(
                Modifier
                    .testTag("giov-nps-send")
                    .defaultMinSize(minHeight = 48.dp)
                    .alpha(if (canSend) 1f else 0.4f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(look.buttonColor)
                    .clickable(enabled = canSend, role = Role.Button, onClick = onSend)
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(rating.send, style = look.buttonTextStyle)
            }
            if (card.canCancel) {
                Box(
                    Modifier
                        .testTag("giov-nps-cancel")
                        .defaultMinSize(minHeight = 48.dp)
                        .clickable(role = Role.Button, onClick = onCancel)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(rating.cancel, style = TextStyle(fontSize = 14.sp, color = look.secondaryText))
                }
            }
        }
    }
}
