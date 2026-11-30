package me.leaver.rexpocket.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.Phase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Going from tab to tab on a working connection is seamless: the connection is never replaced for
 * it, nothing says Reconnecting, and a tab shown before is drawn at once with its last picture
 * while its stream starts again - even when that takes a while, as over a relayed tailnet path.
 *
 * The whole app on ScriptedRex. Pictures need libghostty, so the picture half runs on the
 * emulator (and on a computer that built it); the connection half runs everywhere.
 */
@RunWith(AndroidJUnit4::class)
class TabSwitchTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    // A real Rex's snapshot, which libghostty restores: ScriptedRex's stand-in draws nothing.
    private val desk = RexOnDesk(sessions = 1).apply { rex.snapshot = java.util.Base64.getDecoder().decode(REX_SNAPSHOT) }
    private var model: RexViewModel? = null

    private fun string(id: Int) = compose.activity.getString(id)

    @After
    fun stop() {
        desk.rex.release("data.connect")
        model?.let { m -> compose.runOnUiThread { m.disconnect() } }
        desk.close()
    }

    private fun onTerminal(): RexViewModel {
        val app = freshApp()
        desk.saveFor(app, lastSession = desk.ids[0])
        val m = launchedModel(compose, app, killedOnTerminal = true)
        model = m
        compose.setContent { RexPocketApp(m) }
        compose.awaitThat { m.route.value == Route.Term && m.pocket.value.view?.focusedBlock() != null }
        return m
    }

    private fun bootstraps() = desk.rex.calls.count { it.startsWith("session.bootstrap") }

    private fun show(m: RexViewModel, tab: String) {
        compose.runOnUiThread { m.act { focusWindow(tab) } }
        compose.awaitThat { m.pocket.value.view?.activeWindow()?.id == tab }
    }

    private fun pictureShown(): Boolean =
        compose.onAllNodes(androidx.compose.ui.test.hasText(string(R.string.pane_reading))).fetchSemanticsNodes().isEmpty() &&
            compose.onAllNodes(androidx.compose.ui.test.hasText(string(R.string.pane_no_picture))).fetchSemanticsNodes().isEmpty()

    private fun assertNothingSaysReconnecting(m: RexViewModel) {
        assertEquals(Phase.Live, m.pocket.value.phase)
        compose.onNodeWithText(string(R.string.status_reconnecting)).assertDoesNotExist()
        compose.onNodeWithText(string(R.string.problem_dropped)).assertDoesNotExist()
    }

    @Test
    fun flippingBetweenTabsKeepsTheConnectionAndShowsEachTabAtOnce() {
        val m = onTerminal()
        val (first, second) = desk.tabs(desk.ids[0])
        show(m, first)
        val pictures = ghosttyLoads()
        if (pictures) compose.awaitThat { pictureShown() }
        val connections = bootstraps()

        repeat(3) {
            show(m, second)
            if (pictures) compose.awaitThat { pictureShown() }
            assertNothingSaysReconnecting(m)
            show(m, first)
            if (pictures) compose.awaitThat { pictureShown() }
            assertNothingSaysReconnecting(m)
        }

        if (pictures) {
            // A slow path: the stream of the tab shown again cannot start for a while. The tab
            // still shows its last picture rather than an empty pane that says it is reading.
            show(m, second)
            compose.awaitThat { pictureShown() }
            desk.rex.hold("data.connect")
            show(m, first)
            compose.waitForIdle()
            assertEquals("the tab shown again waits for its stream with no picture", true, pictureShown())
            desk.rex.release("data.connect")
            compose.awaitThat { pictureShown() }
        }
        assertNothingSaysReconnecting(m)
        assertEquals("connections made while flipping tabs", connections, bootstraps())
    }
}

/** The `GHOSTSNP` snapshot at the start of a real Rex stream (app/src/test/resources/rex-stream.bin, its first 1260 bytes). */
private const val REX_SNAPSHOT =
    "R0hPU1RTTlABAAEAmQMAAGU0AF9QABgAAAAAAAAAAAAAABcAAABPAAAAAAEAWQAAAAEBAQEAAAAACAAEIgBkAAAAAAQiAGQA" +
    "AAAABCIAZAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAAAP//////////AAEBAQEBAQEBAR0fIcxmZrW9aPDG" +
    "dIGivrKUu4q+t8XIxmZmZtVOU7nKSufFR3qm2sOX2HDAserq6gAAAAAAXwAAhwAArwAA1wAA/wBfAABfXwBfhwBfrwBf1wBf" +
    "/wCHAACHXwCHhwCHrwCH1wCH/wCvAACvXwCvhwCvrwCv1wCv/wDXAADXXwDXhwDXrwDX1wDX/wD/AAD/XwD/hwD/rwD/1wD/" +
    "/18AAF8AX18Ah18Ar18A118A/19fAF9fX19fh19fr19f119f/1+HAF+HX1+Hh1+Hr1+H11+H/1+vAF+vX1+vh1+vr1+v11+v" +
    "/1/XAF/XX1/Xh1/Xr1/X11/X/1//AF//X1//h1//r1//11///4cAAIcAX4cAh4cAr4cA14cA/4dfAIdfX4dfh4dfr4df14df" +
    "/4eHAIeHX4eHh4eHr4eH14eH/4evAIevX4evh4evr4ev14ev/4fXAIfXX4fXh4fXr4fX14fX/4f/AIf/X4f/h4f/r4f/14f/" +
    "/68AAK8AX68Ah68Ar68A168A/69fAK9fX69fh69fr69f169f/6+HAK+HX6+Hh6+Hr6+H16+H/6+vAK+vX6+vh6+vr6+v16+v" +
    "/6/XAK/XX6/Xh6/Xr6/X16/X/6//AK//X6//h6//r6//16///9cAANcAX9cAh9cAr9cA19cA/9dfANdfX9dfh9dfr9df19df" +
    "/9eHANeHX9eHh9eHr9eH19eH/9evANevX9evh9evr9ev19ev/9fXANfXX9fXh9fXr9fX19fX/9f/ANf/X9f/h9f/r9f/19f/" +
    "//8AAP8AX/8Ah/8Ar/8A1/8A//9fAP9fX/9fh/9fr/9f1/9f//+HAP+HX/+Hh/+Hr/+H1/+H//+vAP+vX/+vh/+vr/+v1/+v" +
    "///XAP/XX//Xh//Xr//X1//X////AP//X///h///r///1////wgICBISEhwcHCYmJjAwMDo6OkRERE5OTlhYWGJiYmxsbHZ2" +
    "doCAgIqKipSUlJ6enqioqLKysry8vMbGxtDQ0Nra2uTk5O7u7gAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
    "AAAAAAACADYAAAD3L6XxAAABAAAAAAAAAAAAAAACAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAACAAAAAAAAAAAAAAAAAAAAwDH" +
    "AAAA/u1kdFAAGAABAAAAgADAAAAgAAAACAAAAQACDMhaAAAAAAAAAAABAAAAMAkAHAEABAAAAABIAQAEAAAAABQBAAQAAAAA" +
    "FAEABAAAAAA4AQAEAAAAAIAAAAAAAAAA7A4AAAAAAAAA5gcAAAQAAAAAAAAACAAAAA0AR0hPU1RUWV9SRUFEWQAAAAAAAAAA" +
    "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAHAAAAAAAngGPR" +
    "BQAAAAAA5CDvCgQABgAAAKERil4AAAAAAAAGAAAAAAA+61M+"
