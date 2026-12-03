package app.giovchat.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NPS_SOON = EPOCH + 3_600_000L
private const val NPS_LATER = EPOCH + 86_400_000L
private const val NPS_TEXT = "How likely are you to recommend Acme?"

private typealias NpsAnswer = Triple<Int, Map<String, Any?>, Map<String, String>>

private fun npsCard(id: String = "n1", request: String = "nreq-1", closesAt: Long = NPS_SOON, extra: Map<String, Any?> = emptyMap()): Map<String, Any?> = mapOf(
    "id" to id,
    "role" to "agent",
    "content" to NPS_TEXT,
    "createdAt" to 20,
    "isAutomated" to true,
    "blocks" to listOf(mapOf("type" to "nps", "requestId" to request, "closesAt" to closesAt) + extra),
)

private fun npsSaved(score: Int, comment: String? = null, request: String = "nreq-1", closesAt: Long = NPS_LATER): NpsAnswer =
    Triple(200, mapOf("requestId" to request, "score" to score, "comment" to comment, "closesAt" to closesAt, "answeredAt" to EPOCH), emptyMap())

private fun CRig.deliverNps(message: Map<String, Any?>) {
    socket.receiveRaw(jsonValue(message).toString())
    pump()
}

private fun CRig.npsBlock(id: String = "n1"): GiovNpsBlock? = ui.messages.firstOrNull { it.id == id }?.nps

class NpsParsingTest {
    private fun message(vararg blocks: Map<String, Any?>) =
        GiovMessage.fromJson(json("id" to "m", "role" to "agent", "content" to NPS_TEXT, "createdAt" to 1, "blocks" to blocks.toList()))!!

    @Test
    fun anNpsBlockIsReadAndAScoreOfZeroIsAnAnswer() {
        val answered = message(mapOf("type" to "nps", "requestId" to "r", "closesAt" to 5, "score" to 0, "comment" to "Meh")).nps!!
        assertEquals(GiovNpsBlock("r", 5, 0, "Meh"), answered)
        assertEquals(GiovNpsBlock("r", 5), message(mapOf("type" to "nps", "requestId" to "r", "closesAt" to 5)).nps)
    }

    @Test
    fun malformedBlocksAndOutOfRangeScoresAreNotAnswers() {
        assertNull("closesAt is required", message(mapOf("type" to "nps", "requestId" to "r")).nps)
        assertNull("requestId is required", message(mapOf("type" to "nps", "closesAt" to 5)).nps)
        assertNull(message(mapOf("type" to "nps", "requestId" to "r", "closesAt" to 0)).nps)
        assertNull("an nps block is not a rating", message(mapOf("type" to "nps", "requestId" to "r", "closesAt" to 5)).rating)
        assertNull(message(mapOf("type" to "nps", "requestId" to "r", "closesAt" to 5, "score" to 11)).nps!!.score)
        assertNull(message(mapOf("type" to "nps", "requestId" to "r", "closesAt" to 5, "score" to 4.5)).nps!!.score)
        assertNull("a comment without a score is dropped", message(mapOf("type" to "nps", "requestId" to "r", "closesAt" to 5, "comment" to "x")).nps!!.comment)
    }
}

class NpsCardStateTest {
    private val block = GiovNpsBlock("r", 1000)

    @Test
    fun pendingAnsweredChangedClosed() {
        assertEquals(GiovNpsCardState.Form(null, "", false), GiovNpsCardState.make(block, 0))
        val answered = block.copy(score = 0, comment = "Meh")
        assertEquals(GiovNpsCardState.Answered(0, "Meh", true), GiovNpsCardState.make(answered, 0))
        assertEquals(GiovNpsCardState.Form(0, "Meh", true), GiovNpsCardState.make(answered, 0, editing = true, selected = 0, comment = "Meh"))
        assertEquals("past closesAt", GiovNpsCardState.Answered(0, "Meh", false), GiovNpsCardState.make(answered, 1000, editing = true))
        assertEquals(GiovNpsCardState.Closed, GiovNpsCardState.make(block, 1000))
        assertEquals(GiovNpsCardState.Closed, GiovNpsCardState.make(block, 0, lock = GiovRatingFailure.Closed))
    }

    @Test
    fun theScaleWrapsAndTextIsClamped() {
        assertEquals(1, GiovNpsCardState.step(0, 1))
        assertEquals(0, GiovNpsCardState.step(10, 1))
        assertEquals(10, GiovNpsCardState.step(0, -1))
        assertEquals(1000, GiovNpsCardState.clampComment("x".repeat(1500)).length)
        assertEquals("a".repeat(999), GiovNpsCardState.clampComment("a".repeat(999) + "😀"))
    }

    @Test
    fun refusalsMapToTheirFailure() {
        fun failure(status: Int, code: String?) = GiovServerException("x", status, code).npsFailure
        assertEquals(GiovRatingFailure.Closed, failure(409, "nps_closed"))
        assertEquals(GiovRatingFailure.Closed, failure(404, "request_not_found"))
        assertEquals(GiovRatingFailure.Invalid, failure(400, "invalid_nps"))
        assertEquals(GiovRatingFailure.Retry, failure(500, null))
        assertEquals(GiovRatingFailure.RateLimited(7), GiovRateLimitedException("x", 7, "rate_limited").npsFailure)
    }

    @Test
    fun everyLanguageHasTheNpsText() {
        for (code in listOf("en", "fr", "es", "pt", "de")) {
            val nps = resolveGiovStrings(code).nps
            assertTrue("$code scale", nps.scale.isNotBlank() && nps.low.isNotBlank() && nps.high.isNotBlank() && nps.closed.isNotBlank())
            assertTrue("$code score", nps.scoreLabel(7).contains("7") && nps.scoreLabel(7).contains("10"))
            assertTrue("$code thanks", nps.thanks(7).contains("7/10"))
        }
        assertEquals("Thanks · 9/10", resolveGiovStrings("en").nps.thanks(9))
    }
}

class NpsControllerTest {
    private fun ready(rig: CRig) {
        rig.start()
        rig.begin()
    }

    @Test
    fun answeringShowsAtOnceSendsTheVisitorTokenAndPatchesTheCard() {
        val rig = CRig()
        ready(rig)
        rig.deliverNps(npsCard())
        assertEquals(GiovNpsBlock("nreq-1", NPS_SOON), rig.npsBlock())
        rig.server.npsResponder = { npsSaved(9, "Quick answer") }
        val result = rig.settle { rig.controller.submitNps(9, "  Quick answer ", "nreq-1") }
        assertEquals(GiovNpsResult("nreq-1", 9, "Quick answer", NPS_LATER, EPOCH), result)
        val sent = rig.server.to("/conversations/conv-1/nps", "POST").last()
        assertEquals(json("requestId" to "nreq-1", "score" to 9, "comment" to "Quick answer"), sent.json)
        assertTrue(sent.headers["Authorization"]!!.startsWith("Bearer visitor-token-"))
        assertEquals(GiovNpsBlock("nreq-1", NPS_LATER, 9, "Quick answer"), rig.npsBlock())
        rig.dispose()
    }

    @Test
    fun theOpenCardIsUsedWithoutARequestIdAndZeroCanBeSent() {
        val rig = CRig()
        ready(rig)
        rig.deliverNps(npsCard())
        rig.server.npsResponder = { request -> npsSaved(request.json["score"].asNumber()!!.toInt()) }
        rig.settle { rig.controller.submitNps(0) }
        val sent = rig.server.to("/conversations/conv-1/nps", "POST").last()
        assertEquals("nreq-1", sent.json["requestId"].asString())
        assertEquals(0.0, sent.json["score"].asNumber()!!, 0.0)
        assertNull("no comment, none sent", sent.json["comment"])
        assertEquals(0, rig.npsBlock()!!.score)
        rig.dispose()
    }

    @Test
    fun aFailureRollsBackAndAClosedRefusalMakesTheCardReadOnly() {
        val rig = CRig()
        ready(rig)
        rig.deliverNps(npsCard())
        rig.server.npsResponder = { Triple(500, mapOf("error" to "boom"), emptyMap()) }
        val failed = runCatching { rig.settle { rig.controller.submitNps(7, "x", "nreq-1") } }.exceptionOrNull() as GiovChatException
        assertEquals(GiovRatingFailure.Retry, failed.npsFailure)
        assertEquals("rolled back", GiovNpsBlock("nreq-1", NPS_SOON), rig.npsBlock())
        rig.server.npsResponder = { Triple(409, mapOf("error" to "nps_closed"), emptyMap()) }
        val closed = runCatching { rig.settle { rig.controller.submitNps(7, null, "nreq-1") } }.exceptionOrNull() as GiovChatException
        assertEquals("nps_closed", closed.code)
        val block = rig.npsBlock()!!
        assertNull(block.score)
        assertEquals(GiovRatingPhase.CLOSED, block.phaseAt(rig.now() + 1))
        rig.dispose()
    }

    @Test
    fun aBadScoreNeverLeavesTheDevice() {
        val rig = CRig()
        ready(rig)
        rig.deliverNps(npsCard())
        rig.server.npsResponder = { npsSaved(5) }
        for (bad in listOf(-1, 11)) {
            val error = runCatching { rig.settle { rig.controller.submitNps(bad, null, "nreq-1") } }.exceptionOrNull() as GiovChatException
            assertEquals("invalid_nps", error.code)
        }
        assertTrue(rig.server.to("/conversations/conv-1/nps", "POST").isEmpty())
        rig.dispose()
    }

    @Test
    fun historyReturnsTheCardWithTheAnswerApplied() {
        val rig = CRig()
        rig.server.history = listOf(npsCard(extra = mapOf("score" to 8, "comment" to "Good")))
        rig.start()
        rig.begin()
        assertFalse(rig.ui.messages.isEmpty())
        assertEquals(GiovNpsBlock("nreq-1", NPS_SOON, 8, "Good"), rig.npsBlock())
        rig.dispose()
    }

    /** Replays the visitor side of `06-nps.json` (a copy of docs/protocol/conformance/fixtures) through the SDK's public API. */
    @Test
    fun fixture06NpsReplays() {
        val text = javaClass.classLoader!!.getResourceAsStream("06-nps.json")!!.bufferedReader().use { it.readText() }
        val steps = (Json.parseToJsonElement(text) as JsonObject)["steps"] as JsonArray
        val requestId = "nreq-fixture-1"
        val vars = mapOf("tenantId" to "t", "conversationId" to "conv-1", "requestId" to requestId)

        fun resolve(value: JsonElement?): JsonElement? = when {
            value == null -> null
            value is JsonPrimitive && value.isString -> when (val raw = value.content) {
                "<number>" -> JsonPrimitive(NPS_LATER)
                "<nonempty>" -> JsonPrimitive(NPS_TEXT)
                else -> JsonPrimitive(vars.entries.fold(raw) { acc, (k, v) -> acc.replace("{{$k}}", v) })
            }
            value is JsonArray -> JsonArray(value.map { resolve(it) ?: JsonNull })
            value is JsonObject -> JsonObject(value.mapValues { resolve(it.value) ?: JsonNull })
            else -> value
        }

        val rig = CRig()
        rig.start()
        rig.begin("My parcel is late")
        var exercised = 0
        for (step in steps) {
            val obj = step as JsonObject
            val http = obj["http"] as? JsonObject
            if (http != null && http["auth"].asString() == "agent") {
                // The team closes the conversation: the server pushes the card.
                if (http["path"].asString().orEmpty().endsWith("/close")) {
                    rig.deliverNps(npsCard(id = "msg-nps-1", request = requestId))
                    assertEquals(requestId, rig.npsBlock("msg-nps-1")!!.requestId)
                    exercised++
                }
                continue
            }
            if (http == null || http["auth"].asString() != "visitor") continue
            val path = resolve(http["path"]).asString().orEmpty()
            val body = resolve(http["json"]).asObject()
            val expect = resolve(obj["expect"]).asObject()
            val status = expect["status"].asNumber()?.toInt() ?: 200
            val reply = expect["body"].asObject().toMutableMap()
            if (status == 200) {
                reply.putIfAbsent("requestId", JsonPrimitive(requestId))
                reply.putIfAbsent("closesAt", JsonPrimitive(NPS_LATER))
                reply["answeredAt"] = JsonPrimitive(EPOCH)
            }
            rig.server.npsResponder = { Triple(status, reply, emptyMap()) }
            val score = body["score"].asNumber()?.toInt() ?: 0
            val before = rig.server.requests.size
            val outcome = runCatching { rig.settle { rig.controller.submitNps(score, body["comment"].asString(), body["requestId"].asString()) } }
            val error = outcome.exceptionOrNull() as? GiovChatException
            if (error == null) {
                assertEquals(200, status)
                val result = outcome.getOrThrow()
                assertEquals(reply["score"].asNumber()?.toInt(), result.score)
                assertEquals(reply["comment"].asString(), result.comment)
                val sent = rig.server.requests.last()
                assertEquals("POST", sent.method)
                assertEquals(path, sent.path)
                val sentBody = if (body["requestId"] == null) JsonObject(sent.json - "requestId") else sent.json
                assertEquals("the SDK sends the fixture's body", body, sentBody)
            } else {
                assertEquals(reply["error"].asString(), error.code)
                if (score in 0..10) assertEquals(status, error.status) else assertEquals("an impossible score stays on the device", before, rig.server.requests.size)
            }
            exercised++
        }
        assertEquals("the closed card was answered with a 0", 0, rig.npsBlock("msg-nps-1")!!.score)
        assertTrue("the fixture's visitor steps all ran ($exercised)", exercised >= 6)
        rig.dispose()
    }
}
