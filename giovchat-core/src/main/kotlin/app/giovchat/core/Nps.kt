package app.giovchat.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// The NPS survey (docs/protocol/README.md, "NPS survey"): after a conversation is closed the workspace may ask "How likely
// are you to recommend us?" with an `nps` block, answered with `POST /conversations/{id}/nps` (0 to 10, optional comment).
// A card takes answers for 7 days after it was sent; after the first answer it can be changed for 24 hours. Like the
// rating card, everything here is plain data and pure functions; the Compose card only draws a [GiovNpsCardState].

/** The scores of the NPS card, `0` (not at all likely) to `10` (extremely likely). */
public val GIOV_NPS_SCORES: List<Int> = (0..10).toList()

/** The longest comment the server takes. */
public const val GIOV_NPS_COMMENT_MAX_LENGTH: Int = 1000

/** An `nps` block of a message: the survey, with the visitor's answer once given. */
public data class GiovNpsBlock(
    val requestId: String,
    /** When the card stops accepting answers or changes, Unix milliseconds. The server decides. */
    val closesAt: Long,
    /** 0 to 10 once the visitor has answered. */
    val score: Int? = null,
    val comment: String? = null,
) {
    /** `OPEN` (can be answered or changed) or `CLOSED` (read-only) at [now]. */
    public fun phaseAt(now: Long): GiovRatingPhase = if (now < closesAt) GiovRatingPhase.OPEN else GiovRatingPhase.CLOSED

    internal companion object {
        /** The block from a message's `blocks` entry; null when it is not a usable nps block. */
        fun fromJson(json: JsonElement?): GiovNpsBlock? {
            val map = json.asObject()
            if (map["type"].asString() != "nps") return null
            val requestId = map["requestId"].asNonEmpty() ?: return null
            val closesAt = map["closesAt"].asNumber()?.toLong()?.takeIf { it > 0 } ?: return null
            val score = validNpsScore(map["score"])
            return GiovNpsBlock(requestId, closesAt, score, if (score == null) null else map["comment"].asNonEmpty())
        }
    }
}

internal fun validNpsScore(value: JsonElement?): Int? {
    val number = value.asNumber() ?: return null
    return if (number == Math.rint(number) && number in 0.0..10.0) number.toInt() else null
}

/** What the server stored for an answer (`POST /conversations/{id}/nps`). */
public data class GiovNpsResult(
    val requestId: String,
    val score: Int,
    val comment: String?,
    val closesAt: Long,
    /** Unix milliseconds. */
    val answeredAt: Long,
) {
    internal companion object {
        fun fromJson(json: JsonObject, now: Long): GiovNpsResult? {
            val requestId = json["requestId"].asNonEmpty() ?: return null
            val score = validNpsScore(json["score"]) ?: return null
            val closesAt = json["closesAt"].asNumber()?.toLong() ?: return null
            return GiovNpsResult(requestId, score, json["comment"].asNonEmpty(), closesAt, json["answeredAt"].asNumber()?.toLong() ?: now)
        }
    }
}

/** Sets the answer and deadline on the card [requestId] names; other messages stay as they are. */
internal fun patchNps(messages: List<GiovMessage>, requestId: String, closesAt: Long, score: Int?, comment: String?): List<GiovMessage> =
    messages.map { message ->
        val block = message.nps
        if (block == null || block.requestId != requestId) message else message.copy(nps = block.copy(closesAt = closesAt, score = score, comment = comment))
    }

/**
 * What a failed NPS call means for the card: `nps_closed` and `request_not_found` make it read-only ([GiovRatingFailure.Closed]),
 * `invalid_nps` is [GiovRatingFailure.Invalid], a rate limit carries its pause, anything else lets the visitor try again.
 */
public val GiovChatException.npsFailure: GiovRatingFailure
    get() = when (code) {
        "nps_closed", "request_not_found" -> GiovRatingFailure.Closed
        "invalid_nps" -> GiovRatingFailure.Invalid
        else -> if (this is GiovRateLimitedException) GiovRatingFailure.RateLimited(retryAfterSeconds) else GiovRatingFailure.Retry
    }

/** What the NPS card draws, worked out from the block, the clock and the visitor's local choices. Pure. */
public sealed interface GiovNpsCardState {
    /** The 0 to 10 scale and the comment field. [canCancel] when an earlier answer exists to go back to. */
    public data class Form(val selected: Int?, val comment: String, val canCancel: Boolean) : GiovNpsCardState

    /** "Thanks" with the score and comment; [canChange] while the window is open. */
    public data class Answered(val score: Int, val comment: String?, val canChange: Boolean) : GiovNpsCardState

    /** Read-only without an answer: "This survey has closed." */
    public data object Closed : GiovNpsCardState

    public companion object {
        public fun make(
            block: GiovNpsBlock,
            now: Long,
            editing: Boolean = false,
            selected: Int? = null,
            comment: String = "",
            lock: GiovRatingFailure? = null,
        ): GiovNpsCardState {
            val locked = lock == GiovRatingFailure.Closed
            val open = block.phaseAt(now) == GiovRatingPhase.OPEN && !locked
            val score = block.score
            if (score != null && (!editing || !open)) return Answered(score, block.comment, canChange = open)
            if (!open) return Closed
            return Form(selected, comment, canCancel = score != null)
        }

        /** The score to focus after an arrow key (or an accessibility adjustment): wraps around 0 to 10. */
        public fun step(from: Int?, by: Int): Int = ((from ?: 0) + by + 11) % 11

        /** [text] cut to the server's limit (UTF-16 units), never splitting a character. */
        public fun clampComment(text: String): String {
            if (text.length <= GIOV_NPS_COMMENT_MAX_LENGTH) return text
            var end = GIOV_NPS_COMMENT_MAX_LENGTH
            if (Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) end--
            return text.substring(0, end)
        }
    }
}

/** The text of the NPS card (the buttons reuse [GiovRatingStrings]), in the same five languages as [GiovChatStrings]. */
public class GiovNpsStrings(
    /** The scale's accessible name. */
    public val scale: String,
    public val low: String,
    public val high: String,
    public val closed: String,
    /** The accessible label of score n, e.g. "7 out of 10". */
    public val scoreLabel: (Int) -> String,
    /** "Thanks · 7/10". */
    public val thanks: (Int) -> String,
) {
    public companion object {
        public val EN: GiovNpsStrings = GiovNpsStrings(
            scale = "How likely are you to recommend us, from 0 to 10",
            low = "Not at all likely",
            high = "Extremely likely",
            closed = "This survey has closed.",
            scoreLabel = { n -> "$n out of 10" },
            thanks = { n -> "Thanks · $n/10" },
        )

        public val FR: GiovNpsStrings = GiovNpsStrings(
            scale = "Quelle est la probabilité que vous nous recommandiez, de 0 à 10",
            low = "Pas du tout probable",
            high = "Extrêmement probable",
            closed = "Ce sondage est terminé.",
            scoreLabel = { n -> "$n sur 10" },
            thanks = { n -> "Merci · $n/10" },
        )

        public val ES: GiovNpsStrings = GiovNpsStrings(
            scale = "¿Qué probabilidad hay de que nos recomiendes, de 0 a 10?",
            low = "Nada probable",
            high = "Muy probable",
            closed = "Esta encuesta ha terminado.",
            scoreLabel = { n -> "$n de 10" },
            thanks = { n -> "Gracias · $n/10" },
        )

        public val PT: GiovNpsStrings = GiovNpsStrings(
            scale = "Qual a probabilidade de você nos recomendar, de 0 a 10",
            low = "Nada provável",
            high = "Extremamente provável",
            closed = "Esta pesquisa foi encerrada.",
            scoreLabel = { n -> "$n de 10" },
            thanks = { n -> "Obrigado · $n/10" },
        )

        public val DE: GiovNpsStrings = GiovNpsStrings(
            scale = "Wie wahrscheinlich ist es, dass du uns weiterempfiehlst, von 0 bis 10",
            low = "Überhaupt nicht wahrscheinlich",
            high = "Äußerst wahrscheinlich",
            closed = "Diese Umfrage ist beendet.",
            scoreLabel = { n -> "$n von 10" },
            thanks = { n -> "Danke · $n/10" },
        )
    }
}
