package me.leaver.rexpocket.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import kotlinx.coroutines.delay
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.PairingCode
import me.leaver.rexpocket.scan.QrAnalyzer

private enum class CameraAccess { Unknown, Granted, Denied }

/** The camera is always dimmed the same way, whatever the app's appearance. */
private val Scrim = Color.Black.copy(alpha = 0.55f)
private val FrameSide = 280.dp
private val FrameCorner = 28.dp
private val FrameArm = 36.dp
private val FrameStroke = 4.dp

/** How long the frame shows it has read the code before the scanner hands it over. */
private const val FOUND_HOLD_MS = 350L

/**
 * Pair via QR Code: the back camera reads the code a Rex server shows under Pair from Another
 * Device and hands its address to [onAddress]. A code that is not a server address is said so and
 * the camera keeps looking; nothing is saved here.
 */
@Composable
internal fun QrScannerDialog(onAddress: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val hasCamera = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    var access by remember {
        mutableStateOf(
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                CameraAccess.Granted
            } else {
                CameraAccess.Unknown
            },
        )
    }
    var cameraFailed by remember { mutableStateOf(false) }
    var notRex by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<String?>(null) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        access = if (granted) CameraAccess.Granted else CameraAccess.Denied
    }
    LaunchedEffect(hasCamera) {
        if (hasCamera && access == CameraAccess.Unknown) askCamera.launch(Manifest.permission.CAMERA)
    }
    LaunchedEffect(found) {
        val address = found ?: return@LaunchedEffect
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        delay(FOUND_HOLD_MS)
        onAddress(address)
    }
    // Frames arrive on the analyzer thread; the screen answers on the main one, once.
    val onCode = remember(context) {
        { text: String ->
            ContextCompat.getMainExecutor(context).execute {
                val address = PairingCode.address(text)
                when {
                    found != null -> Unit
                    address != null -> { notRex = false; found = address }
                    else -> notRex = true
                }
            }
        }
    }
    val cameraLive = hasCamera && access == CameraAccess.Granted && !cameraFailed
    val frameColor by animateColorAsState(
        when {
            found != null -> Colors.ok
            notRex -> Colors.danger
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
        Box(Modifier.fillMaxSize().background(Colors.bg)) {
            if (cameraLive) {
                CameraPreview(onCode = onCode, onFailed = { cameraFailed = true })
                Viewfinder(frameColor)
            } else {
                Glyph(R.drawable.ic_qr_scan, Colors.muted, Modifier.align(Alignment.Center), size = 72.dp)
            }
            RoundButton(
                R.drawable.ic_close,
                stringResource(R.string.action_close),
                onDismiss,
                modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(12.dp).floating(),
                size = 42.dp,
            )
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet))
                    .background(Colors.surface)
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.action_pair_qr), color = Colors.ink, fontSize = TextStyles.title, fontWeight = FontWeight.SemiBold)
                val (message, tone) = when {
                    !hasCamera -> R.string.pair_no_camera to Colors.amber
                    access == CameraAccess.Denied -> R.string.pair_camera_denied to Colors.amber
                    cameraFailed -> R.string.pair_camera_failed to Colors.amber
                    notRex -> R.string.pair_not_rex to Colors.danger
                    else -> R.string.pair_scan_hint to Colors.muted
                }
                Text(stringResource(message), color = tone, fontSize = TextStyles.subhead, lineHeight = labelLeading)
                if (cameraLive && !notRex) {
                    Text(stringResource(R.string.pair_same_network), color = Colors.muted, fontSize = TextStyles.label, lineHeight = labelLeading)
                }
                if (hasCamera && access == CameraAccess.Denied) {
                    SecondaryButton(stringResource(R.string.pair_open_settings), modifier = Modifier.padding(top = 8.dp)) {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
            }
        }
    }
}

/** The camera dimmed around a square window, with four rounded corners marking where to hold the code. */
@Composable
private fun Viewfinder(color: Color) {
    Canvas(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
        val side = minOf(FrameSide.toPx(), size.width * 0.75f)
        val frame = Rect(
            Offset((size.width - side) / 2f, size.height * 0.4f - side / 2f),
            GeoSize(side, side),
        )
        drawRect(Scrim)
        drawRoundRect(Color.Black, frame.topLeft, frame.size, CornerRadius(FrameCorner.toPx()), blendMode = BlendMode.Clear)
        drawCorners(frame, color)
    }
}

private fun DrawScope.drawCorners(frame: Rect, color: Color) {
    val r = FrameCorner.toPx()
    val arm = FrameArm.toPx()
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
private fun CameraPreview(onCode: (String) -> Unit, onFailed: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    DisposableEffect(owner) {
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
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
                    .also { it.setAnalyzer(analysisExecutor, QrAnalyzer(onCode)) }
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (_: Exception) {
                onFailed()
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            if (providerFuture.isDone) runCatching { providerFuture.get().unbindAll() }
            analysisExecutor.shutdown()
        }
    }
    AndroidView({ previewView }, Modifier.fillMaxSize())
}
