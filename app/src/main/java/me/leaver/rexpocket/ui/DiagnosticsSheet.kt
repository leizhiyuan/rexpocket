package me.leaver.rexpocket.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.leaver.rexpocket.BuildConfig
import me.leaver.rexpocket.R
import me.leaver.rexpocket.diagnostics.Diagnostics

/**
 * Builds the report and hands the text to its callback, or null when it could not be made. The
 * work runs off the main thread and outlives the sheet, which closes as soon as a row is tapped.
 */
internal typealias BuildReport = (limit: Int, use: (String?) -> Unit) -> Unit

/**
 * The report for a bug. The log of the last few hours is already on the phone, so a problem that
 * happened before this sheet was opened can be reported at once; one that only shows up under the
 * person's own hands gets a recording, started here and stopped here. Before anything leaves the
 * phone the report can be read: [onReview] is given the text that will be sent.
 */
@Composable
internal fun DiagnosticsSheet(
    onDismiss: () -> Unit,
    buildReport: BuildReport,
    onReview: (String) -> Unit,
    onRecordingChanged: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var capture by remember { mutableStateOf(Diagnostics.capture(context)) }
    // While a recording runs, the sheet keeps up with it: how long, and how much it has caught.
    LaunchedEffect(capture != null) {
        while (capture != null) {
            delay(1_000)
            capture = Diagnostics.capture(context)
        }
    }
    fun stop() {
        Diagnostics.stop(context, "stopped by the person")
        capture = null
        onRecordingChanged(false)
    }

    ActionSheet(onDismiss = onDismiss, title = stringResource(R.string.diagnostics)) {
        val running = capture
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                if (running == null) {
                    stringResource(R.string.diagnostics_what)
                } else {
                    stringResource(R.string.diagnostics_recording_what, elapsed(running), running.lines)
                },
                color = Colors.muted,
                fontSize = TextStyles.label,
                lineHeight = labelLeading,
            )
        }
        Group(stringResource(R.string.diagnostics_group_report)) {
            if (running != null) {
                SheetItem(stringResource(R.string.diagnostics_stop_share), icon = R.drawable.ic_share) {
                    stop()
                    shareReport(context, buildReport)
                }
            } else {
                // No recording needed for a problem that already happened: the journal has the
                // last few hours, and this is the report of them.
                SheetItem(stringResource(R.string.diagnostics_share), icon = R.drawable.ic_share) {
                    shareReport(context, buildReport)
                }
            }
            SheetItem(stringResource(R.string.diagnostics_review), icon = R.drawable.ic_eye) {
                buildReport(PREVIEW_CHARS) { text ->
                    if (text == null) toast(context, context.getString(R.string.diagnostics_report_failed)) else onReview(text)
                }
            }
            SheetItem(stringResource(R.string.diagnostics_copy), icon = R.drawable.ic_copy) {
                copyReport(context, buildReport)
            }
            // The report goes on the clipboard first, so it is already there when the issue page
            // opens: pasting it is the only thing left to do.
            SheetItem(stringResource(R.string.diagnostics_issue), icon = R.drawable.ic_open_in_new) {
                copyReport(context, buildReport) { openLink(context, issueUrl()) }
            }
        }
        Group(stringResource(R.string.diagnostics_group_recording)) {
            // Both rows keep the sheet open: the person should see the recording begin and end.
            if (running != null) {
                SheetItem(stringResource(R.string.diagnostics_stop), icon = R.drawable.ic_close, keepOpen = true) {
                    stop()
                    toast(context, context.getString(R.string.diagnostics_stopped))
                }
            } else {
                SheetItem(stringResource(R.string.diagnostics_start), icon = R.drawable.ic_add_circle, keepOpen = true) {
                    Diagnostics.start(context)
                    capture = Diagnostics.capture(context)
                    onRecordingChanged(true)
                    toast(context, context.getString(R.string.diagnostics_started))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** The report as it will be sent, to read before it goes. */
@Composable
internal fun ReportPreviewSheet(
    text: String,
    onDismiss: () -> Unit,
    buildReport: BuildReport,
) {
    val context = LocalContext.current
    ActionSheet(onDismiss = onDismiss, title = stringResource(R.string.diagnostics_review)) {
        // The actions come first: a long log would push them out of reach.
        Group {
            SheetItem(stringResource(R.string.diagnostics_share), icon = R.drawable.ic_share) {
                shareReport(context, buildReport)
            }
            SheetItem(stringResource(R.string.diagnostics_copy), icon = R.drawable.ic_copy) {
                copyReport(context, buildReport)
            }
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                stringResource(R.string.diagnostics_preview_hint),
                color = Colors.muted,
                fontSize = TextStyles.label,
                lineHeight = labelLeading,
            )
            Spacer(Modifier.height(8.dp))
            SelectionContainer {
                Text(
                    text,
                    color = Colors.ink,
                    fontFamily = FontFamily.Monospace,
                    fontSize = TextStyles.label,
                )
            }
        }
    }
}

private fun shareReport(context: Context, buildReport: BuildReport) {
    buildReport(Int.MAX_VALUE) { text ->
        if (text == null || !Diagnostics.share(context, text)) {
            toast(context, context.getString(R.string.diagnostics_report_failed))
        }
    }
}

private fun copyReport(context: Context, buildReport: BuildReport, then: () -> Unit = {}) {
    buildReport(PASTE_CHARS) { text ->
        if (text == null) {
            toast(context, context.getString(R.string.diagnostics_report_failed))
        } else {
            clipboardSet(context, text)
            toast(context, context.getString(R.string.diagnostics_copied))
            then()
        }
    }
}

/** How long the recording has run, as minutes and seconds. */
private fun elapsed(capture: Diagnostics.Capture): String {
    val seconds = ((System.currentTimeMillis() - capture.startedAt) / 1_000).coerceAtLeast(0)
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

/** A recording can be megabytes; a paste into an issue box cannot. */
private const val PASTE_CHARS = 60_000

/** Enough of the end to read the story; laying out a whole recording as one text would stall the sheet. */
private const val PREVIEW_CHARS = 20_000

/** Where a bug report goes: the project's issues, with the version it came from already in the title. */
private fun issueUrl(): String =
    "https://github.com/leizhiyuan/rexpocket/issues/new?title=RexPocket%20${BuildConfig.VERSION_NAME}%3A%20"
