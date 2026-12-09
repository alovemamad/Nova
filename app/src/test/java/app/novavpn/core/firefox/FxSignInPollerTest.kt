package app.novavpn.core.firefox

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FxSignInPollerTest {

    private fun step(
        name: String,
        id: String = "flow-1",
        captcha: String = "",
        error: String = "",
        errorCode: String = ""
    ) = FxSignIn(
        id = id,
        step = name,
        message = "",
        error = error,
        errorCode = errorCode,
        captcha = captcha
    )

    @Test
    fun `pollSignIn continues through working until need_captcha and logs transition`() = runTest {
        val responses = ArrayDeque(
            listOf(
                step("working"),
                step("working"),
                step("need_captcha", captcha = "data:image/png;base64,AAAA")
            )
        )
        val transitions = mutableListOf<Pair<String, String>>()
        var now = 0L

        val result = pollSignIn(
            initial = step("working"),
            nowMs = { now },
            sleep = { now += it },
            onTransition = { from, to -> transitions += from to to }
        ) {
            responses.removeFirstOrNull()
        }

        assertFalse(result.timedOutOrUnreachable)
        assertEquals("need_captcha", result.flow?.step)
        assertEquals("data:image/png;base64,AAAA", result.flow?.captcha)
        assertEquals(listOf("working" to "need_captcha"), transitions)
    }

    @Test
    fun `pollSignIn reaches done after working steps`() = runTest {
        val responses = ArrayDeque(
            listOf(
                step("working"),
                step("working"),
                step("done")
            )
        )
        val transitions = mutableListOf<Pair<String, String>>()
        var now = 0L

        val result = pollSignIn(
            initial = step("working"),
            nowMs = { now },
            sleep = { now += it },
            onTransition = { from, to -> transitions += from to to }
        ) {
            responses.removeFirstOrNull()
        }

        assertFalse(result.timedOutOrUnreachable)
        assertEquals("done", result.flow?.step)
        assertEquals(listOf("working" to "done"), transitions)
    }

    @Test
    fun `pollSignIn reaches failed after working steps`() = runTest {
        val responses = ArrayDeque(
            listOf(
                step("working"),
                step("failed", error = "bad password", errorCode = "wrong_password")
            )
        )
        var now = 0L

        val result = pollSignIn(
            initial = step("working"),
            nowMs = { now },
            sleep = { now += it }
        ) {
            responses.removeFirstOrNull()
        }

        assertFalse(result.timedOutOrUnreachable)
        assertEquals("failed", result.flow?.step)
        assertEquals("wrong_password", result.flow?.errorCode)
    }

    @Test
    fun `pollSignIn keeps polling during need_email_link until done`() = runTest {
        val responses = ArrayDeque(
            listOf(
                step("working"),
                step("need_email_link"),
                step("need_email_link"),
                step("done")
            )
        )
        val transitions = mutableListOf<Pair<String, String>>()
        var now = 0L

        val result = pollSignIn(
            initial = step("working"),
            nowMs = { now },
            sleep = { now += it },
            onTransition = { from, to -> transitions += from to to }
        ) {
            responses.removeFirstOrNull()
        }

        assertFalse(result.timedOutOrUnreachable)
        assertEquals("done", result.flow?.step)
        assertEquals(
            listOf("working" to "need_email_link", "need_email_link" to "done"),
            transitions
        )
    }

    @Test
    fun `pollSignIn stops as timedOutOrUnreachable after 15 consecutive null polls`() = runTest {
        var polls = 0
        val nullAttempts = mutableListOf<Int>()
        var now = 0L

        val result = pollSignIn(
            initial = step("working"),
            nowMs = { now },
            sleep = { now += it },
            onNullPoll = { nullAttempts += it }
        ) {
            polls++
            null
        }

        assertTrue(result.timedOutOrUnreachable)
        assertEquals(15, polls)
        assertEquals((1..15).toList(), nullAttempts)
        assertEquals("working", result.flow?.step)
    }

    @Test
    fun `pollSignIn resets null counter when a valid working response arrives`() = runTest {
        val responses = ArrayDeque<FxSignIn?>().apply {
            repeat(10) { add(null) }
            add(step("working"))
            repeat(10) { add(null) }
            add(step("done"))
        }
        var now = 0L

        val result = pollSignIn(
            initial = step("working"),
            nowMs = { now },
            sleep = { now += it }
        ) {
            responses.removeFirstOrNull()
        }

        assertFalse(result.timedOutOrUnreachable)
        assertEquals("done", result.flow?.step)
    }

    @Test
    fun `pollSignIn times out after 180s when step stays working`() = runTest {
        var polls = 0
        var now = 0L

        val result = pollSignIn(
            initial = step("working"),
            timeoutMs = 180_000L,
            pollIntervalMs = 1_000L,
            nowMs = { now },
            sleep = { now += it }
        ) {
            polls++
            step("working")
        }

        assertTrue(result.timedOutOrUnreachable)
        assertEquals(180, polls)
        assertEquals("working", result.flow?.step)
    }
}
