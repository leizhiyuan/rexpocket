package me.leaver.rexpocket.ui

import android.app.Application
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketSession
import me.leaver.rexpocket.core.UploadPhase
import java.io.File

/**
 * Coordinates staging, uploading, retrying, and cleaning up files sent to the shown terminal pane.
 */
internal class UploadController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val teardown: CoroutineScope,
    private val isCurrentTerminal: (Long) -> Boolean,
    private val isCurrentTarget: (Long, TerminalTarget?) -> Boolean,
    private val currentHostId: () -> String?,
    private val currentSession: () -> PocketSession?,
    private val currentDisplayedPane: () -> Pair<String, String>?,
) {
    private val _upload = MutableStateFlow<UploadStatus?>(null)
    val upload: StateFlow<UploadStatus?> = _upload

    private class UploadAttempt(
        val epoch: Long,
        val session: PocketSession,
        val target: TerminalTarget,
        var name: String,
    ) {
        var file: File? = null
        var job: Job? = null
    }

    private var uploadAttempt: UploadAttempt? = null

    fun attach(epoch: Long, target: TerminalTarget?, uri: Uri) {
        if (!isCurrentTarget(epoch, target) || target == null) return
        val s = currentSession() ?: return
        if (s.state.value.phase != Phase.Live) return
        if (_upload.value?.running == true) return
        clear()
        val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
        val attempt = UploadAttempt(epoch, s, target, name)
        uploadAttempt = attempt
        _upload.value = UploadStatus(name, UploadPhase.Preparing)
        attempt.job = scope.launch {
            try {
                val staged = stageUpload(app, uri)
                if (!isCurrentUpload(attempt)) {
                    withContext(NonCancellable + Dispatchers.IO) { staged.file.delete() }
                    return@launch
                }
                attempt.file = staged.file
                attempt.name = staged.name
                runUpload(attempt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrentUpload(attempt)) {
                    _upload.value = UploadStatus(
                        attempt.name,
                        UploadPhase.Failed,
                        error = e.message ?: "Could not read this file",
                        retryable = attempt.file != null,
                    )
                }
            }
        }
    }

    // A reconnect temporarily clears the live view, but does not change the selected terminal.
    // Uploads have a separate connection; keep their outcome even if the control link is down.
    // A real selection change increments the epoch and retires the attempt.
    private fun isCurrentUpload(attempt: UploadAttempt): Boolean =
        uploadAttempt === attempt && currentSession() === attempt.session &&
            isCurrentTerminal(attempt.epoch) && currentHostId() == attempt.target.hostId &&
            currentDisplayedPane() == (attempt.target.sessionId to attempt.target.blockId)

    /** Sends again only to the original pane, and never after an uncertain half-close. */
    fun retry(epoch: Long, target: TerminalTarget?) {
        if (!isCurrentTarget(epoch, target)) return
        val old = uploadAttempt ?: return
        if (old.session.state.value.phase != Phase.Live) return
        if (!isCurrentUpload(old) || old.job?.isCompleted == false || old.file == null ||
            _upload.value?.phase != UploadPhase.Failed || _upload.value?.retryable != true) return
        val attempt = UploadAttempt(epoch, old.session, old.target, old.name)
        attempt.file = old.file
        old.file = null
        uploadAttempt = attempt
        _upload.value = UploadStatus(attempt.name, UploadPhase.Preparing)
        attempt.job = scope.launch { runUpload(attempt) }
    }

    /** Cancel the captured attempt; late progress or failure must not write into a replacement. */
    fun cancel(epoch: Long, target: TerminalTarget?) {
        if (!isCurrentTarget(epoch, target)) return
        val current = _upload.value ?: return
        if (current.running && current.phase == UploadPhase.Finishing) {
            clear()
            _upload.value = current.copy(phase = UploadPhase.Uncertain, retryable = false)
        } else {
            clear()
        }
    }

    fun dismiss(epoch: Long, target: TerminalTarget?) {
        if (!isCurrentTarget(epoch, target)) return
        if (_upload.value?.running == true) cancel(epoch, target) else clear()
    }

    private suspend fun runUpload(attempt: UploadAttempt) {
        val file = attempt.file ?: return
        if (!isCurrentUpload(attempt)) return
        _upload.value = UploadStatus(attempt.name, UploadPhase.Preparing)
        try {
            val target = attempt.target
            attempt.session.upload(file, attempt.name, target.sessionId, target.blockId).collect { progress ->
                if (!isCurrentUpload(attempt)) return@collect
                _upload.value = UploadStatus(
                    attempt.name,
                    progress.phase,
                    progress.sent,
                    progress.total,
                    progress.error,
                    retryable = progress.phase == UploadPhase.Failed,
                )
                if (progress.phase == UploadPhase.Done) {
                    delay(UPLOAD_DONE_MS)
                    if (isCurrentUpload(attempt) && _upload.value?.phase == UploadPhase.Done) clear()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrentUpload(attempt)) {
                // An unexpected transport exception does not prove the server rejected the upload.
                _upload.value = UploadStatus(
                    attempt.name,
                    UploadPhase.Uncertain,
                    error = e.message ?: "Upload outcome unknown",
                    retryable = false,
                )
            }
        }
    }

    fun clear() {
        val old = uploadAttempt
        uploadAttempt = null
        _upload.value = null
        if (old != null) {
            old.job?.cancel()
            teardown.launch {
                old.job?.join()
                old.file?.delete()
            }
        }
    }

    private companion object {
        const val UPLOAD_DONE_MS = 1_500L
    }
}
