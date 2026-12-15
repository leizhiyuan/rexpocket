package me.leaver.rexpocket.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size as GeoSize
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import kotlinx.coroutines.delay
import me.leaver.rexpocket.R
import me.leaver.rexpocket.diagnostics.Diagnostics
import me.leaver.rexpocket.scan.QrAnalyzer
import me.leaver.rexpocket.scan.QrScanResult

private sealed interface ScannerState {
    data object NoCamera : ScannerState
    data object RequestingPermission : ScannerState
    data object PermissionDenied : ScannerState
    data object CameraFailed : ScannerState
    data class Scanning(val rejectTick: Int = 0) : ScannerState {
        val rejected: Boolean get() = rejectTick > 0
    }
    data class Found(val address: String) : ScannerState
}

/** The camera is always dimmed the same way, whatever the app's appearance. */
private val Scrim = Color.Black.copy(alpha = 0.55f)
private val FrameSide = 280.dp
private val FrameCorner = 28.dp
private val FrameArm = 36.dp
private val FrameStroke = 4.dp

/** How long the frame shows it has read the code before the scanner hands it over. */
private const val FOUND_HOLD_MS = 350L

/** How long a rejected-code warning stays up once no non-Rex code is in view. */
private const val REJECT_HOLD_MS = 2_000L

/** Minimum spacing between rejected-code timer refreshes while an invalid code stays in view. */
private const val REJECT_REFRESH_MS = 500L

private const val SCAN_TAG = "RexPocketScan"

/**
 * Pair via QR Code: the back camera reads the code a Rex server shows under Pair from Another
 * Device and hands its address to [onAddress]. A code that is not a server address is said so and
 * the camera keeps looking; nothing is saved here.
 */
@Composable
internal fun QrScannerDialog(onAddress: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val currentOnAddress by rememberUpdatedState(onAddress)
    val hasCamera = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    var state by remember {
        mutableStateOf<ScannerState>(
            when {
                !hasCamera -> ScannerState.NoCamera
                ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED ->
                    ScannerState.Scanning()
                else -> ScannerState.RequestingPermission
            },
        )
    }
    var lastRejectedAt by remember { mutableLongStateOf(0L) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        state = if (granted) ScannerState.Scanning() else ScannerState.PermissionDenied
    }
    LaunchedEffect(Unit) {
        if (state is ScannerState.RequestingPermission) askCamera.launch(Manifest.permission.CAMERA)
    }
    // Returning from system Settings after toggling camera permission updates the scanner in place.
    LifecycleResumeEffect(Unit) {
        if (hasCamera) {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            when {
                granted && state is ScannerState.PermissionDenied -> state = ScannerState.Scanning()
                !granted && state is ScannerState.Scanning -> state = ScannerState.PermissionDenied
            }
        }
        onPauseOrDispose {}
    }
    val foundAddress = (state as? ScannerState.Found)?.address
    LaunchedEffect(foundAddress) {
        val address = foundAddress ?: return@LaunchedEffect
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        delay(FOUND_HOLD_MS)
        currentOnAddress(address)
    }
    val rejectTick = (state as? ScannerState.Scanning)?.rejectTick ?: 0
    LaunchedEffect(rejectTick) {
        if (rejectTick == 0) return@LaunchedEffect
        delay(REJECT_HOLD_MS)
        if ((state as? ScannerState.Scanning)?.rejectTick == rejectTick) {
            state = ScannerState.Scanning()
        }
    }
    val onScanResult: (QrScanResult) -> Unit = { result ->
        val current = state
        if (current is ScannerState.Scanning) {
            when (result) {
                is QrScanResult.Valid -> state = ScannerState.Found(result.address)
                QrScanResult.Invalid -> {
                    val now = SystemClock.elapsedRealtime()
                    if (!current.rejected || now - lastRejectedAt >= REJECT_REFRESH_MS) {
                        lastRejectedAt = now
                        state = ScannerState.Scanning(rejectTick = current.rejectTick + 1)
                    }
                }
            }
        }
    }
    val cameraLive = state is ScannerState.Scanning || state is ScannerState.Found
    val rejected = (state as? ScannerState.Scanning)?.rejected == true
    val frameColor by animateColorAsState(
        when (state) {
            is ScannerState.Found -> Colors.ok
            is ScannerState.Scanning -> if (rejected) Colors.danger else Colors.onAccent
            else -> Colors.onAccent
        },
        label = "frame",
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        SystemBarAppearance(Colors.isDark)
        DialogEdgeToEdge()
        val topInsetPx = WindowInsets.statusBars.getTop(LocalDensity.current).toFloat()
        Box(Modifier.fillMaxSize().background(Colors.bg)) {
            if (cameraLive) {
                CameraPreview(
                    onResult = onScanResult,
                    onFailed = { state = ScannerState.CameraFailed },
                )
            }
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (cameraLive) {
                        Viewfinder(frameColor, topInsetPx)
                    } else {
                        Glyph(R.drawable.ic_qr_scan, Colors.muted, Modifier.align(Alignment.Center), size = 72.dp)
                    }
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .then(if (cameraLive) Modifier.background(Scrim) else Modifier)
                        .clip(RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet))
                        .background(Colors.surface)
                        .navigationBarsPadding()
                        .padding(horizontal = 24.dp, vertical = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.action_pair_qr), color = Colors.ink, fontSize = TextStyles.title, fontWeight = FontWeight.SemiBold)
                    val (message, tone) = when (state) {
                        ScannerState.NoCamera -> R.string.pair_no_camera to Colors.amber
                        ScannerState.PermissionDenied -> R.string.pair_camera_denied to Colors.amber
                        ScannerState.CameraFailed -> R.string.pair_camera_failed to Colors.amber
                        is ScannerState.Scanning -> if (rejected) {
                            R.string.pair_not_rex to Colors.danger
                        } else {
                            R.string.pair_scan_hint to Colors.muted
                        }
                        ScannerState.RequestingPermission, is ScannerState.Found -> R.string.pair_scan_hint to Colors.muted
                    }
                    Text(stringResource(message), color = tone, fontSize = TextStyles.subhead, lineHeight = labelLeading)
                    if (cameraLive && !rejected) {
                        Text(stringResource(R.string.pair_same_network), color = Colors.muted, fontSize = TextStyles.label, lineHeight = labelLeading)
                    }
                    if (state is ScannerState.PermissionDenied) {
                        SecondaryButton(stringResource(R.string.pair_open_settings), modifier = Modifier.padding(top = 8.dp)) {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }
                }
            }
            RoundButton(
                R.drawable.ic_close,
                stringResource(R.string.action_close),
                onDismiss,
                modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(12.dp).floating(),
                size = 42.dp,
            )
        }
    }
}

/** The camera dimmed around a square window, with four rounded corners marking where to hold the code. */
@Composable
private fun Viewfinder(color: Color, topInsetPx: Float) {
    Canvas(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
        drawRect(Scrim)
        val topClear = topInsetPx + 16.dp.toPx()
        val bottomClear = 16.dp.toPx()
        val availHeight = (size.height - topClear - bottomClear).coerceAtLeast(0f)
        val side = minOf(FrameSide.toPx(), size.width * 0.75f, availHeight * 0.85f).coerceAtLeast(0f)
        if (side <= 0f) return@Canvas
        val corner = minOf(FrameCorner.toPx(), side / 4f)
        val frame = Rect(
            Offset((size.width - side) / 2f, topClear + (availHeight - side) / 2f),
            GeoSize(side, side),
        )
        drawRoundRect(Color.Black, frame.topLeft, frame.size, CornerRadius(corner), blendMode = BlendMode.Clear)
        drawCorners(frame, corner, color)
    }
}

private fun DrawScope.drawCorners(frame: Rect, corner: Float, color: Color) {
    val r = corner
    val arm = minOf(FrameArm.toPx(), frame.width / 2f)
    val stroke = Stroke(width = FrameStroke.toPx(), cap = StrokeCap.Round)
    val l = frame.left
    val t = frame.top
    val rt = frame.right
    val b = frame.bottom
    drawPath(cornerPath(l, t + arm, l, t + r, Rect(l, t, l + 2 * r, t + 2 * r), 180f, l + r, t, l + arm, t), color, style = stroke)
    drawPath(cornerPath(rt - arm, t, rt - r, t, Rect(rt - 2 * r, t, rt, t + 2 * r), 270f, rt, t + r, rt, t + arm), color, style = stroke)
    drawPath(cornerPath(rt, b - arm, rt, b - r, Rect(rt - 2 * r, b - 2 * r, rt, b), 0f, rt - r, b, rt - arm, b), color, style = stroke)
    drawPath(cornerPath(l + arm, b, l + r, b, Rect(l, b - 2 * r, l + 2 * r, b), 90f, l, b - r, l, b - arm), color, style = stroke)
}

/** One corner: a line in, a quarter arc in [box] from [start], a line out. */
private fun cornerPath(
    x0: Float, y0: Float, x1: Float, y1: Float,
    box: Rect, start: Float,
    x2: Float, y2: Float, x3: Float, y3: Float,
): Path = Path().apply {
    moveTo(x0, y0)
    lineTo(x1, y1)
    arcTo(box, start, 90f, forceMoveTo = false)
    lineTo(x2, y2)
    lineTo(x3, y3)
}

/** The back camera's preview, with each frame handed to a [QrAnalyzer]; unbound when it leaves. */
@Composable
private fun CameraPreview(onResult: (QrScanResult) -> Unit, onFailed: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val currentOnResult by rememberUpdatedState(onResult)
    val currentOnFailed by rememberUpdatedState(onFailed)
    val previewView = remember { PreviewView(context) }
    DisposableEffect(owner) {
        var disposed = false
        var boundProvider: ProcessCameraProvider? = null
        var boundUseCases: Array<UseCase> = emptyArray()
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val analyzer = QrAnalyzer { result ->
            mainExecutor.execute {
                if (!disposed) currentOnResult(result)
            }
        }
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            if (disposed) return@addListener
            try {
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
                val analysis = ImageAnalysis.Builder()
                    // A styled code needs its modules several pixels wide, so ask for full HD.
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                            .build(),
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(analysisExecutor, analyzer) }
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                boundProvider = provider
                boundUseCases = arrayOf(preview, analysis)
            } catch (e: Exception) {
                Diagnostics.event(SCAN_TAG, "camera start failed: ${e.javaClass.simpleName}: ${e.message}")
                if (!disposed) currentOnFailed()
            }
        }, mainExecutor)
        onDispose {
            disposed = true
            analyzer.stop()
            if (boundUseCases.isNotEmpty()) {
                runCatching { boundProvider?.unbind(*boundUseCases) }
            }
            analysisExecutor.shutdown()
        }
    }
    AndroidView({ previewView }, Modifier.fillMaxSize())
}
