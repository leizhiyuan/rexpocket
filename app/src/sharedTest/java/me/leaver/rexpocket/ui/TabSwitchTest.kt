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

    private val desk = RexOnDesk(sessions = 1)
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
