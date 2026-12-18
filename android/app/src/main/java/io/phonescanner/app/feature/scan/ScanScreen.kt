package io.phonescanner.app.feature.scan

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as ComposeSize
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.phonescanner.app.PhoneScannerViewModel
import io.phonescanner.app.R
import io.phonescanner.app.ui.localizedErrorExplanation
import io.phonescanner.app.ui.localizedLabel
import io.phonescanner.core.model.OutputStatus
import io.phonescanner.core.model.OverlayBoxState
import io.phonescanner.core.model.PerformanceMode
import io.phonescanner.core.model.ScanEvent
import io.phonescanner.core.model.ScanTriggerMode
import io.phonescanner.core.model.TriggerButtonSide
import io.phonescanner.core.overlay.BarcodeOverlayView
import io.phonescanner.core.scanner.BarcodeAnalyzer
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@SuppressLint("ClickableViewAccessibility")
@Composable
fun ScanScreen(vm: PhoneScannerViewModel) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settings by vm.settings.collectAsState()
    val transport by vm.transportState.collectAsState()
    val ble by vm.bleServer.state.collectAsState()
    val lastScan by vm.lastScanEvent.collectAsState()
    val diag by vm.diagnostics.collectAsState()

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) permLauncher.launch(Manifest.permission.CAMERA)
    }

    if (!hasCameraPermission) {
        Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.scan_camera_perm_title), style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.scan_camera_perm_desc), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(20.dp))
                Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text(stringResource(R.string.scan_grant_camera))
                }
            }
        }
        return
    }

    var torchOn by remember(settings.torchDefaultOn) { mutableStateOf(settings.torchDefaultOn) }
    var activeCamera by remember { mutableStateOf<Camera?>(null) }
    var activeAnalyzer by remember { mutableStateOf<BarcodeAnalyzer?>(null) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    // Trigger gate state shared lock-free between Compose edge trigger button and CameraX analyzer thread
    val currentTriggerMode by rememberUpdatedState(settings.scanTriggerMode)
    val holdTriggerActive = remember { AtomicBoolean(false) }
    val holdConsumed = remember { AtomicBoolean(false) }
    val tapArmedUntilMs = remember { AtomicLong(0L) }
    var isHoldingUi by remember { mutableStateOf(false) }
    var isHoldLockedUi by remember { mutableStateOf(false) }
    var isTapArmedUi by remember { mutableStateOf(false) }
    var edgeFlashKind by remember { mutableStateOf<String?>(null) } // "SUCCESS" | "ERROR" | null
    var edgeFlashSeq by remember { mutableStateOf(0) }
    val latestDecodedSnapshot = remember { AtomicReference<Pair<Long, Pair<List<ScanEvent>, BarcodeAnalyzer.AnalyzerMetrics>>?>(null) }

    LaunchedEffect(isTapArmedUi) {
        if (isTapArmedUi) {
            while (tapArmedUntilMs.get() > SystemClock.elapsedRealtime()) {
                delay(120)
            }
            tapArmedUntilMs.set(0L)
            isTapArmedUi = false
        }
    }

    LaunchedEffect(edgeFlashSeq) {
        if (edgeFlashKind != null) {
            delay(if (edgeFlashKind == "ERROR") 700L else 550L)
            edgeFlashKind = null
        }
    }

    val onRoutedFeedback: (ScanEvent) -> Unit = { routed ->
        edgeFlashKind = if (routed.outputStatus == OutputStatus.FAILED) "ERROR" else "SUCCESS"
        edgeFlashSeq++
    }
    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }
    val overlayView = remember {
        BarcodeOverlayView(context).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }

    // Pinch-to-zoom + Tap-to-focus
    DisposableEffect(previewView) {
        val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val cam = activeCamera ?: return false
                    val cur = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
                    val maxZ = cam.cameraInfo.zoomState.value?.maxZoomRatio ?: 4f
                    cam.cameraControl.setZoomRatio((cur * detector.scaleFactor).coerceIn(1f, maxZ))
                    return true
                }
            }
        )
        previewView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP && !scaleDetector.isInProgress) {
                val pt = previewView.meteringPointFactory.createPoint(event.x, event.y)
                val act = FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                    .build()
                activeCamera?.cameraControl?.startFocusAndMetering(act)
            }
            true
        }
        onDispose { previewView.setOnTouchListener(null) }
    }

    // Bind CameraX whenever performance mode or enabled formats change; always release LED & camera on stop/dispose
    DisposableEffect(lifecycleOwner, settings.performanceMode, settings.enabledFormats) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        var cameraProvider: ProcessCameraProvider? = null

        val bindCamera = {
            val provider = providerFuture.get()
            cameraProvider = provider
            activeAnalyzer?.close()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val resSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(settings.performanceMode.targetWidth, settings.performanceMode.targetHeight),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                ).build()

            val analyzer = BarcodeAnalyzer(
                performanceMode = settings.performanceMode,
                enabledFormats = settings.enabledFormats,
                onAutoZoomSuggested = { ratio ->
                    activeCamera?.cameraControl?.setZoomRatio(ratio)
                    true
                },
                throttleIntervalProvider = { vm.thermalMonitor.throttleIntervalMs },
                onFrameResult = { detections, decodedEvents, srcW, srcH, rotDeg, metrics ->
                    var boxes = detections
                    val nowMs = SystemClock.elapsedRealtime()
                    if (decodedEvents.isNotEmpty()) {
                        latestDecodedSnapshot.set(nowMs to (decodedEvents to metrics))
                    }

                    val eventsToDispatch: List<ScanEvent> = when (currentTriggerMode) {
                        ScanTriggerMode.CONTINUOUS -> decodedEvents
                        ScanTriggerMode.HOLD_TO_SCAN -> {
                            if (decodedEvents.isNotEmpty() &&
                                holdTriggerActive.get() &&
                                holdConsumed.compareAndSet(false, true)
                            ) {
                                holdTriggerActive.set(false)
                                isHoldLockedUi = true
                                decodedEvents.take(1)
                            } else {
                                emptyList()
                            }
                        }
                        ScanTriggerMode.TAP_TO_SCAN -> {
                            val armedUntil = tapArmedUntilMs.get()
                            if (decodedEvents.isNotEmpty() &&
                                armedUntil > 0L &&
                                nowMs <= armedUntil &&
                                tapArmedUntilMs.compareAndSet(armedUntil, 0L)
                            ) {
                                isTapArmedUi = false
                                decodedEvents.take(1)
                            } else {
                                emptyList()
                            }
                        }
                    }

                    if (eventsToDispatch.isNotEmpty()) {
                        vm.handleDecodedEvents(eventsToDispatch, metrics) { routed ->
                            onRoutedFeedback(routed)
                            val newState = if (routed.outputStatus == OutputStatus.FAILED) {
                                OverlayBoxState.ERROR
                            } else {
                                OverlayBoxState.SENT_ACK
                            }
                            boxes = boxes.map {
                                if (it.rawValue == routed.rawText) it.copy(state = newState) else it
                            }
                            overlayView.updateDetections(boxes, srcW, srcH, rotDeg)
                        }
                    }
                    overlayView.updateDetections(boxes, srcW, srcH, rotDeg)
                }
            )
            activeAnalyzer = analyzer

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
                .also { it.setAnalyzer(analysisExecutor, analyzer) }

            try {
                provider.unbindAll()
                val cam = provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
                activeCamera = cam
                cam.cameraControl.enableTorch(torchOn)
                Log.i("PhoneScannerCamera", "Bound ${settings.performanceMode.name} formats=${settings.enabledFormats.size}")
            } catch (e: Exception) {
                Log.e("PhoneScannerCamera", "Camera bind failed", e)
            }
        }

        providerFuture.addListener({ bindCamera() }, ContextCompat.getMainExecutor(context))

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                activeCamera?.cameraControl?.enableTorch(false)
            } else if (event == Lifecycle.Event.ON_RESUME) {
                activeCamera?.cameraControl?.enableTorch(torchOn)
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            activeCamera?.cameraControl?.enableTorch(false)
            activeCamera = null
            activeAnalyzer?.close()
            activeAnalyzer = null
            cameraProvider?.unbindAll()
        }
    }

    DisposableEffect(Unit) {
        onDispose { analysisExecutor.shutdown() }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                FrameLayout(ctx).apply {
                    (previewView.parent as? ViewGroup)?.removeView(previewView)
                    (overlayView.parent as? ViewGroup)?.removeView(overlayView)
                    addView(previewView)
                    addView(overlayView)
                }
            }
        )

        // Top HUD: Route + Connected Device + Live FPS/Thermal
        Surface(
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(12.dp),
            color = Color(0xCC0F172A),
            shape = RoundedCornerShape(14.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                val deviceText = when {
                    transport.gattHandshakeComplete -> stringResource(R.string.scan_device_gatt, transport.gattDeviceName ?: "Desktop")
                    transport.hidConnected -> stringResource(R.string.scan_device_hid, transport.hidHostName ?: "Host")
                    else -> stringResource(R.string.scan_device_none)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.scan_route_prefix, settings.outputMode.localizedLabel(context)),
                        color = Color(0xFF38BDF8),
                        style = MaterialTheme.typography.labelLarge
                    )
                    Text(
                        text = String.format("%.1f FPS | %s %.0f°C", diag.analysisFps, diag.thermalStatusLabel, diag.batteryTempC),
                        color = Color(0xFFCBD5E1),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(deviceText, color = Color.White, style = MaterialTheme.typography.bodySmall)
                val isEnglish = context.resources.configuration.locales[0]?.language == "en"
                val faultBanner = if (isEnglish) ble.userFaultBannerEn else ble.userFaultBanner
                if (faultBanner != null) {
                    Spacer(Modifier.height(6.dp))
                    val bannerBg = when {
                        ble.linkState == "RECOVERED" -> Color(0xCC065F46)
                        ble.activeFault?.faultCode == io.phonescanner.core.model.BleFaultCode.MIC_FAILURE -> Color(0xCC991B1B)
                        else -> Color(0xCC92400E)
                    }
                    Surface(
                        color = bannerBg,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = faultBanner,
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Edge Trigger Handle (for HOLD_TO_SCAN and TAP_TO_SCAN) — hugs screen edge so center viewfinder stays clear
        if (settings.scanTriggerMode != ScanTriggerMode.CONTINUOUS) {
            val isRight = settings.triggerButtonSide == TriggerButtonSide.RIGHT
            val edgeAlign = if (isRight) Alignment.CenterEnd else Alignment.CenterStart
            val edgeShape = if (isRight) {
                RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp, topEnd = 0.dp, bottomEnd = 0.dp)
            } else {
                RoundedCornerShape(topStart = 0.dp, bottomStart = 0.dp, topEnd = 28.dp, bottomEnd = 28.dp)
            }
            val isScanningActive = (settings.scanTriggerMode == ScanTriggerMode.HOLD_TO_SCAN && isHoldingUi && !isHoldLockedUi) ||
                (settings.scanTriggerMode == ScanTriggerMode.TAP_TO_SCAN && isTapArmedUi)
            val bgColor = when {
                isHoldLockedUi && isHoldingUi -> Color(0xCC059669)
                isScanningActive -> Color(0xE606B6D4)
                else -> Color(0xBF0F172A)
            }
            val borderColor = when {
                isHoldLockedUi && isHoldingUi -> Color(0xFF6EE7B7)
                isScanningActive -> Color(0xFF67E8F9)
                else -> Color(0x8038BDF8)
            }

            val triggerModifier = if (settings.scanTriggerMode == ScanTriggerMode.HOLD_TO_SCAN) {
                Modifier
                    .align(edgeAlign)
                    .padding(top = 96.dp)
                    .width(62.dp)
                    .height(156.dp)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            vm.router.clearDedupState()
                            holdConsumed.set(false)
                            isHoldLockedUi = false
                            holdTriggerActive.set(true)
                            isHoldingUi = true
                            val snap = latestDecodedSnapshot.get()
                            if (snap != null &&
                                (SystemClock.elapsedRealtime() - snap.first) <= 450L &&
                                holdConsumed.compareAndSet(false, true)
                            ) {
                                holdTriggerActive.set(false)
                                isHoldLockedUi = true
                                vm.handleDecodedEvents(snap.second.first.take(1), snap.second.second) { routed ->
                                    onRoutedFeedback(routed)
                                }
                            }
                            waitForUpOrCancellation()
                            holdTriggerActive.set(false)
                            holdConsumed.set(false)
                            isHoldingUi = false
                            isHoldLockedUi = false
                        }
                    }
            } else {
                Modifier
                    .align(edgeAlign)
                    .padding(top = 96.dp)
                    .width(62.dp)
                    .height(156.dp)
                    .clickable {
                        vm.router.clearDedupState()
                        val snap = latestDecodedSnapshot.get()
                        if (snap != null && (SystemClock.elapsedRealtime() - snap.first) <= 400L) {
                            tapArmedUntilMs.set(0L)
                            isTapArmedUi = false
                            vm.handleDecodedEvents(snap.second.first.take(1), snap.second.second) { routed ->
                                onRoutedFeedback(routed)
                            }
                        } else {
                            tapArmedUntilMs.set(SystemClock.elapsedRealtime() + 1800L)
                            isTapArmedUi = true
                        }
                    }
            }

            Surface(
                modifier = triggerModifier,
                color = bgColor,
                shape = edgeShape,
                border = BorderStroke(2.dp, borderColor),
                shadowElevation = 6.dp
            ) {
                Box(modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                    val labelRes = when (settings.scanTriggerMode) {
                        ScanTriggerMode.HOLD_TO_SCAN -> when {
                            isHoldingUi && isHoldLockedUi -> R.string.trigger_btn_hold_done
                            isHoldingUi -> R.string.trigger_btn_hold_active
                            else -> R.string.trigger_btn_hold_idle
                        }
                        ScanTriggerMode.TAP_TO_SCAN -> if (isTapArmedUi) R.string.trigger_btn_tap_armed else R.string.trigger_btn_tap_idle
                        ScanTriggerMode.CONTINUOUS -> R.string.trigger_mode_continuous
                    }
                    Text(
                        text = stringResource(labelRes),
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        // Peripheral Edge Glow Halo — high-visibility perimeter indicator readable via peripheral vision
        val isArmedGlow = (settings.scanTriggerMode == ScanTriggerMode.HOLD_TO_SCAN && isHoldingUi && !isHoldLockedUi) ||
            (settings.scanTriggerMode == ScanTriggerMode.TAP_TO_SCAN && isTapArmedUi)
        val haloBaseColor = when {
            edgeFlashKind == "ERROR" -> Color(0xFFEF4444)
            edgeFlashKind == "SUCCESS" -> Color(0xFF10B981)
            isArmedGlow -> Color(0xFF06B6D4)
            else -> Color.Transparent
        }
        val haloTargetAlpha = when {
            edgeFlashKind != null -> 0.92f
            isArmedGlow -> 0.72f
            else -> 0f
        }
        val haloAlpha by animateFloatAsState(
            targetValue = haloTargetAlpha,
            animationSpec = tween(durationMillis = if (haloTargetAlpha > 0f) 90 else 280),
            label = "edgeHaloAlpha"
        )
        if (haloAlpha > 0.01f && haloBaseColor != Color.Transparent) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val glowW = 26.dp.toPx()
                val coreW = 4.dp.toPx()
                val outer = haloBaseColor.copy(alpha = haloAlpha)
                val clear = haloBaseColor.copy(alpha = 0f)
                // Top edge glow
                drawRect(
                    brush = Brush.verticalGradient(listOf(outer, clear), startY = 0f, endY = glowW),
                    topLeft = Offset.Zero,
                    size = ComposeSize(size.width, glowW)
                )
                // Bottom edge glow
                drawRect(
                    brush = Brush.verticalGradient(listOf(clear, outer), startY = size.height - glowW, endY = size.height),
                    topLeft = Offset(0f, size.height - glowW),
                    size = ComposeSize(size.width, glowW)
                )
                // Left edge glow
                drawRect(
                    brush = Brush.horizontalGradient(listOf(outer, clear), startX = 0f, endX = glowW),
                    topLeft = Offset.Zero,
                    size = ComposeSize(glowW, size.height)
                )
                // Right edge glow
                drawRect(
                    brush = Brush.horizontalGradient(listOf(clear, outer), startX = size.width - glowW, endX = size.width),
                    topLeft = Offset(size.width - glowW, 0f),
                    size = ComposeSize(glowW, size.height)
                )
                // Crisp outer perimeter rim for instant peripheral-vision recognition
                drawRect(color = outer, topLeft = Offset.Zero, size = ComposeSize(size.width, coreW))
                drawRect(color = outer, topLeft = Offset(0f, size.height - coreW), size = ComposeSize(size.width, coreW))
                drawRect(color = outer, topLeft = Offset.Zero, size = ComposeSize(coreW, size.height))
                drawRect(color = outer, topLeft = Offset(size.width - coreW, 0f), size = ComposeSize(coreW, size.height))
            }
        }

        // Bottom Panel: Latest Scan Result + Quick Controls
        Column(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp)
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = Color(0xD90F172A),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    val ev = lastScan
                    if (ev == null) {
                        val readyRes = when (settings.scanTriggerMode) {
                            ScanTriggerMode.HOLD_TO_SCAN -> R.string.trigger_hint_hold
                            ScanTriggerMode.TAP_TO_SCAN -> R.string.trigger_hint_tap
                            ScanTriggerMode.CONTINUOUS -> R.string.scan_ready
                        }
                        Text(stringResource(readyRes), color = Color(0xFF94A3B8), style = MaterialTheme.typography.bodyMedium)
                    } else {
                        val statusColor = when (ev.outputStatus) {
                            OutputStatus.FAILED -> Color(0xFFF87171)
                            OutputStatus.PENDING -> Color(0xFFFBBF24)
                            else -> Color(0xFF4ADE80)
                        }
                        Text(
                            text = "${ev.outputStatus.localizedLabel(context)} • ${ev.symbology.wireName}",
                            color = statusColor,
                            style = MaterialTheme.typography.labelMedium
                        )
                        Text(
                            text = ev.rawText,
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (ev.errorCode != null) {
                            Text(
                                text = localizedErrorExplanation(context, ev.errorCode),
                                color = Color(0xFFFCA5A5),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilledTonalButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        torchOn = !torchOn
                        activeCamera?.cameraControl?.enableTorch(torchOn)
                    }
                ) {
                    Text(stringResource(if (torchOn) R.string.scan_led_on else R.string.scan_led_off), maxLines = 1)
                }
                FilledTonalButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        vm.updateSettings { s ->
                            val next = when (s.scanTriggerMode) {
                                ScanTriggerMode.HOLD_TO_SCAN -> ScanTriggerMode.TAP_TO_SCAN
                                ScanTriggerMode.TAP_TO_SCAN -> ScanTriggerMode.CONTINUOUS
                                ScanTriggerMode.CONTINUOUS -> ScanTriggerMode.HOLD_TO_SCAN
                            }
                            s.copy(scanTriggerMode = next)
                        }
                    }
                ) {
                    val modeRes = when (settings.scanTriggerMode) {
                        ScanTriggerMode.HOLD_TO_SCAN -> R.string.trigger_mode_hold
                        ScanTriggerMode.TAP_TO_SCAN -> R.string.trigger_mode_tap
                        ScanTriggerMode.CONTINUOUS -> R.string.trigger_mode_continuous
                    }
                    Text(stringResource(modeRes), maxLines = 1)
                }
                FilledTonalButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        vm.updateSettings { s ->
                            val next = if (s.performanceMode == PerformanceMode.FAST_720P) {
                                PerformanceMode.ENHANCED_1080P
                            } else {
                                PerformanceMode.FAST_720P
                            }
                            s.copy(performanceMode = next)
                        }
                    }
                ) {
                    Text(
                        stringResource(
                            if (settings.performanceMode == PerformanceMode.FAST_720P) R.string.scan_mode_fast
                            else R.string.scan_mode_enhanced
                        ),
                        maxLines = 1
                    )
                }
            }
        }
    }
}
