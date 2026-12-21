package com.carm.camara

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            CarmTheme {
                CarmApp()
            }
        }
    }
}

@Composable
fun CarmTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(primary = Color(0xFFFFB74D)),
        content = content
    )
}

@Composable
fun CarmApp() {
    val context = LocalContext.current
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasPermission = granted }

    LaunchedEffect(Unit) {
        if (!hasPermission) launcher.launch(Manifest.permission.CAMERA)
    }

    if (hasPermission) {
        CameraScreen()
    } else {
        PermissionScreen(onRequest = { launcher.launch(Manifest.permission.CAMERA) })
    }
}

@Composable
fun PermissionScreen(onRequest: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0D))
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "CARM necesita acceso a la cámara para funcionar.",
            color = Color.White,
            fontSize = 18.sp
        )
        Button(onClick = onRequest, modifier = Modifier.padding(top = 24.dp)) {
            Text("Dar permiso")
        }
    }
}

@Composable
fun CameraScreen() {
    val context = LocalContext.current
    val lifecycleOwner = context as LifecycleOwner

    var lensFacing by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
    var flashMode by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_OFF) }
    var message by remember { mutableStateOf<String?>(null) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var scene by remember { mutableStateOf(SceneResult(SceneType.NONE, null, null)) }
    var exposureEv by remember { mutableFloatStateOf(0f) }
    var analyzer by remember { mutableStateOf<SceneAnalyzer?>(null) }
    var diag by remember { mutableStateOf("v0.3.1 | iniciando…") }

    // Prioridad a disparar rápido (útil para spottear).
    val imageCapture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
    }
    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    // El reconocimiento se prepara en segundo plano para que la cámara abra primero.
    LaunchedEffect(Unit) {
        try {
            analyzer = withContext(Dispatchers.Default) { SceneAnalyzer() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            diag = "FALLO al iniciar el reconocimiento: ${e.javaClass.simpleName} ${e.message}"
        }
    }
    DisposableEffect(Unit) {
        onDispose { analyzer?.close() }
    }

    LaunchedEffect(flashMode) {
        imageCapture.flashMode = flashMode
    }

    LaunchedEffect(message) {
        if (message != null) {
            delay(2000)
            message = null
        }
    }

    DisposableEffect(lensFacing) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val selector = CameraSelector.Builder()
                .requireLensFacing(lensFacing)
                .build()
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(lifecycleOwner, selector, preview, imageCapture)
                exposureEv = 0f
            } catch (e: Exception) {
                message = "No se pudo abrir la cámara"
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose { }
    }

    // Bucle de análisis: mira la vista previa cada ~0,7 s, solo con la app en primer plano.
    LaunchedEffect(lensFacing) {
        var lastFocusMs = 0L
        var lastFocusX = -1f
        var lastFocusY = -1f
        delay(1200) // deja que la imagen de la cámara salga antes de empezar a analizar
        while (true) {
            delay(700)
            val an = analyzer
            if (an == null) {
                if (!diag.contains("FALLO")) diag = "v0.3.1 | cargando reconocimiento…"
                continue
            }
            if (an.busy) continue
            if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) continue
            val full = previewView.bitmap
            if (full == null) {
                diag = "v0.3.1 | la vista previa no entrega imagen"
                continue
            }
            val smallH = (320f * full.height / full.width).toInt().coerceAtLeast(16)
            val small = Bitmap.createScaledBitmap(full, 320, smallH, true)
            full.recycle()
            an.analyze(small) { result ->
                small.recycle()
                scene = smooth(scene, result)

                val cam = camera
                val evTxt = result.evError?.let { String.format(Locale.US, "%+.1f", it) } ?: "-"
                val evSop = cam?.cameraInfo?.exposureState?.isExposureCompensationSupported
                diag = "v0.3.1 cam=${if (cam != null) "ok" else "NO"} ${result.debug} evErr=$evTxt evSop=$evSop"

                // 1) Enfoca y mide la luz sobre el sujeto principal.
                val s = result.subject
                if (cam != null && s != null && result.type != SceneType.LANDSCAPE) {
                    val now = System.currentTimeMillis()
                    val moved = abs(s.cx - lastFocusX) > 0.08f || abs(s.cy - lastFocusY) > 0.08f
                    if ((now - lastFocusMs > 3000 || moved) &&
                        previewView.width > 0 && previewView.height > 0
                    ) {
                        val point = previewView.meteringPointFactory.createPoint(
                            s.cx * previewView.width,
                            s.cy * previewView.height
                        )
                        val action = FocusMeteringAction.Builder(
                            point,
                            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                        try {
                            cam.cameraControl.startFocusAndMetering(action)
                        } catch (e: Exception) {
                            // Si el móvil no deja enfocar ahora, se ignora.
                        }
                        lastFocusMs = now
                        lastFocusX = s.cx
                        lastFocusY = s.cy
                    }
                }

                // 2) Ajusta exposición/brillo según la escena (máximo ±2 EV).
                val ev = result.evError
                if (cam != null && ev != null && abs(ev) > 0.3f) {
                    val state = cam.cameraInfo.exposureState
                    if (state.isExposureCompensationSupported) {
                        val step = state.exposureCompensationStep.toFloat()
                        if (step > 0f) {
                            val range = state.exposureCompensationRange
                            val current = state.exposureCompensationIndex
                            val wanted = (current * step + ev * 0.6f).coerceIn(-2f, 2f)
                            val idx = Math.round(wanted / step).coerceIn(range.lower, range.upper)
                            if (idx != current) {
                                try {
                                    cam.cameraControl.setExposureCompensationIndex(idx)
                                    exposureEv = idx * step
                                } catch (e: Exception) {
                                    // Se ignora si el móvil no lo admite en este momento.
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val currentScene = scene
    val guide = computeGuide(currentScene)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize()
        )

        // Marcas de encuadre
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val amber = Color(0xFFFFB74D)
            val good = Color(0xFF66BB6A)
            val grid = Color(0x40FFFFFF)
            val thin = 1.dp.toPx()

            drawLine(grid, Offset(w / 3f, 0f), Offset(w / 3f, h), thin)
            drawLine(grid, Offset(2f * w / 3f, 0f), Offset(2f * w / 3f, h), thin)
            drawLine(grid, Offset(0f, h / 3f), Offset(w, h / 3f), thin)
            drawLine(grid, Offset(0f, 2f * h / 3f), Offset(w, 2f * h / 3f), thin)

            val markColor = if (guide.ok) good else Color.White

            if (currentScene.type == SceneType.LANDSCAPE) {
                currentScene.horizonY?.let { hy ->
                    drawLine(
                        amber,
                        Offset(0f, hy * h),
                        Offset(w, hy * h),
                        2.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(24f, 16f))
                    )
                }
                guide.targetY?.let { ty ->
                    drawLine(markColor, Offset(0f, ty * h), Offset(w, ty * h), 3.dp.toPx())
                }
            } else {
                currentScene.subject?.let { s ->
                    drawRoundRect(
                        color = amber,
                        topLeft = Offset(s.left * w, s.top * h),
                        size = Size((s.right - s.left) * w, (s.bottom - s.top) * h),
                        cornerRadius = CornerRadius(12.dp.toPx()),
                        style = Stroke(3.dp.toPx())
                    )
                    val tx = guide.targetX
                    val ty = guide.targetY
                    if (tx != null && ty != null) {
                        drawLine(
                            amber.copy(alpha = 0.7f),
                            Offset(s.cx * w, s.cy * h),
                            Offset(tx * w, ty * h),
                            2.dp.toPx()
                        )
                        drawCircle(
                            markColor,
                            16.dp.toPx(),
                            Offset(tx * w, ty * h),
                            style = Stroke(3.dp.toPx())
                        )
                    }
                }
            }
        }

        // Diagnóstico (temporal)
        Text(
            text = diag,
            color = Color(0xFFB9F6CA),
            fontSize = 11.sp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 8.dp, end = 8.dp, bottom = 140.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xAA000000))
                .padding(6.dp)
        )

        // Textos de arriba
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Chip("Escena: ${currentScene.type.label}")
            Chip(
                guide.hint,
                if (guide.ok) Color(0xCC2E7D32) else Color(0xAA000000)
            )
            Chip("☀ Exposición auto: ${String.format(Locale.US, "%+.1f", exposureEv)} EV")
            message?.let { Chip(it) }
        }

        // Botones de abajo
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 32.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                val label = when (flashMode) {
                    ImageCapture.FLASH_MODE_ON -> "⚡ON"
                    ImageCapture.FLASH_MODE_AUTO -> "⚡AUTO"
                    else -> "⚡OFF"
                }
                RoundButton(label = label, fontSize = 12) {
                    flashMode = when (flashMode) {
                        ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
                        ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                        else -> ImageCapture.FLASH_MODE_OFF
                    }
                }
            } else {
                Box(modifier = Modifier.size(52.dp))
            }

            ShutterButton {
                takePhoto(context, imageCapture) { message = it }
            }

            RoundButton(label = "🔄", fontSize = 22) {
                lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                    CameraSelector.LENS_FACING_FRONT
                } else {
                    CameraSelector.LENS_FACING_BACK
                }
            }
        }
    }
}

@Composable
fun Chip(text: String, background: Color = Color(0xAA000000)) {
    Text(
        text = text,
        color = Color.White,
        fontSize = 14.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(background)
            .padding(horizontal = 14.dp, vertical = 6.dp)
    )
}

@Composable
fun RoundButton(label: String, fontSize: Int, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(Color(0x66000000))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = fontSize.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun ShutterButton(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(78.dp)
            .border(4.dp, Color.White, CircleShape)
            .padding(8.dp)
            .clip(CircleShape)
            .background(Color.White)
            .clickable(onClick = onClick)
    )
}

fun takePhoto(context: Context, imageCapture: ImageCapture, onResult: (String) -> Unit) {
    val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "CARM_$name")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CARM")
    }
    val options = ImageCapture.OutputFileOptions.Builder(
        context.contentResolver,
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        values
    ).build()

    imageCapture.takePicture(
        options,
        ContextCompat.getMainExecutor(context),
        object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                onResult("Foto guardada en Pictures/CARM")
            }

            override fun onError(exception: ImageCaptureException) {
                onResult("Error al guardar la foto")
            }
        }
    )
}
