package com.fieldlight.aihdr

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.TextureView
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.opencv.android.OpenCVLoader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val CamGreen = Color(0xFF00D18F)
private val CamWhite = Color(0xFFF5F5F5)
private val CamBlack = Color(0xFF050505)

@Composable
fun CameraScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = context as? android.app.Activity
    val scope = rememberCoroutineScope()
    var hasPermission by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var hdrEnabled by remember { mutableStateOf(true) }
    var exposureBoost by remember { mutableFloatStateOf(0f) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("READY") }
    var lastPhoto by remember { mutableStateOf<Uri?>(null) }
    var textureView by remember { mutableStateOf<TextureView?>(null) }
    val preview = remember { CameraPreviewController(context) }
    val camera = remember { Camera2HdrCapture(context) }

    // Bound outstanding HDR jobs to keep JPEG/native memory use predictable.
    val hdrQueue = remember { Channel<Pair<HdrCapturedFrames, Int>>(Channel.UNLIMITED) }
    val hdrSlots = remember { Semaphore(2) }

    LaunchedEffect(camera) {
        for ((capturedFrames, orientation) in hdrQueue) {
            try {
                val hdr = withContext(Dispatchers.Default) {
                    if (!OpenCVLoader.initLocal()) error("OpenCV initialization failed")
                    camera.processHdrFrames(capturedFrames)
                }
                val uri = withContext(Dispatchers.IO) {
                    savePhoto(context, hdr.jpeg, orientation).getOrThrow()
                }
                lastPhoto = uri
                status = "HDR PHOTO SAVED"
            } catch (error: Exception) {
                status = error.message ?: "HDR PROCESSING FAILED"
            } finally {
                hdrSlots.release()
            }
        }
    }

    val permissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasPermission = it
        if (it) textureView?.let { view -> preview.attach(view, false) }
    }
    LaunchedEffect(hasPermission, textureView, frontCamera) {
        if (hasPermission) textureView?.let { preview.attach(it, false) }
    }

    // The external gallery viewer pauses this Activity. Release Camera2 while
    // backgrounded, then explicitly recreate the preview when the camera screen resumes.
    DisposableEffect(lifecycleOwner, preview) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> preview.stopPreview()
                Lifecycle.Event.ON_RESUME -> {
                    if (hasPermission) textureView?.let { preview.attach(it, frontCamera) }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(Unit) {
        onDispose { hdrQueue.close(); preview.release(); camera.close() }
    }

    Box(Modifier.fillMaxSize().background(CamBlack)) {
        Column(Modifier.fillMaxSize()) {
            // Clean, empty top margin replaces the crowded settings toolbar.
            Spacer(Modifier.fillMaxWidth().height(64.dp).background(CamBlack))

            // The camera texture is constrained to the portrait viewfinder only.
            Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black)) {
                AndroidView(
                    factory = { TextureView(it).also { view -> textureView = view } },
                    modifier = Modifier.fillMaxSize()
                )
                Canvas(Modifier.fillMaxSize()) {
                    val sx = size.width / 3f
                    val sy = size.height / 3f
                    for (i in 1..2) {
                        drawLine(Color.White.copy(alpha = 0.42f), androidx.compose.ui.geometry.Offset(sx * i, 0f), androidx.compose.ui.geometry.Offset(sx * i, size.height), 1.dp.toPx())
                        drawLine(Color.White.copy(alpha = 0.42f), androidx.compose.ui.geometry.Offset(0f, sy * i), androidx.compose.ui.geometry.Offset(size.width, sy * i), 1.dp.toPx())
                    }
                }
                if (busy) {
                    CircularProgressIndicator(
                        Modifier.align(Alignment.TopCenter).padding(top = 16.dp).size(24.dp),
                        color = CamGreen,
                        strokeWidth = 2.dp
                    )
                }
            }

            // Minimal capture controls: gallery and one shutter, fixed rear camera.
            Row(
                Modifier.fillMaxWidth().height(116.dp).background(CamBlack).padding(horizontal = 38.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(58.dp).clip(RoundedCornerShape(9.dp)).background(Color(0xFF242424)).clickable {
                        lastPhoto?.let { uri ->
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(uri, "image/jpeg")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                })
                            }
                        }
                    },
                    contentAlignment = Alignment.Center
                ) {
                    Text(if (lastPhoto != null) "▣" else "▧", color = CamWhite, fontSize = 25.sp)
                }

                Box(
                    Modifier.size(82.dp).clip(CircleShape).border(5.dp, Color.White, CircleShape).clickable(enabled = hasPermission && !busy) {
                        if (hdrEnabled && !hdrSlots.tryAcquire()) {
                            status = "HDR QUEUE FULL — WAIT FOR A PHOTO TO FINISH"
                            return@clickable
                        }
                        var reservedHdrSlot = hdrEnabled
                        busy = true
                        status = if (hdrEnabled) "CAPTURING HDR…" else "CAPTURING…"
                        preview.stopPreview()
                        scope.launch {
                            try {
                                @Suppress("DEPRECATION")
                                val rotation = activity?.windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
                                val orientation = camera.jpegOrientation(false, rotation)
                                if (hdrEnabled) {
                                    val captured = withContext(Dispatchers.IO) {
                                        camera.captureHdrFrames(exposureBoost.toDouble(), false, orientation)
                                    }
                                    hdrQueue.send(captured to orientation)
                                    status = "HDR PROCESSING IN BACKGROUND"
                                    reservedHdrSlot = false
                                } else {
                                    val uri = withContext(Dispatchers.IO) {
                                        val comp = preview.currentExposureCompensation()
                                        val jpeg = camera.captureStandard(false, orientation, comp)
                                        savePhoto(context, jpeg, orientation).getOrThrow()
                                    }
                                    lastPhoto = uri
                                    status = "PHOTO SAVED"
                                }
                            } catch (error: Exception) {
                                status = error.message ?: "CAPTURE FAILED"
                            } finally {
                                if (reservedHdrSlot) hdrSlots.release()
                                textureView?.surfaceTexture?.let { preview.startPreview(it) }
                                busy = false
                            }
                        }
                    },
                    contentAlignment = Alignment.Center
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(36.dp), color = CamGreen, strokeWidth = 3.dp)
                    else Box(Modifier.size(66.dp).clip(CircleShape).background(Color.White))
                }

                Spacer(Modifier.size(58.dp))
            }
            if (status != "READY") {
                Text(
                    status,
                    color = CamWhite.copy(alpha = .75f),
                    fontSize = 10.sp,
                    modifier = Modifier.fillMaxWidth().background(CamBlack).padding(bottom = 5.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            } else {
                Spacer(Modifier.height(5.dp))
            }
        }

        if (!hasPermission) {
            Column(
                Modifier.align(Alignment.Center).padding(28.dp).clip(RoundedCornerShape(16.dp))
                    .background(Color(0xEE111111)).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Camera permission is required", color = CamWhite)
                Spacer(Modifier.height(12.dp))
                Button(onClick = { permissionRequest.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
            }
        }
    }
}

@Composable
private fun TopCamControl(symbol: String, description: String, onClick: () -> Unit) {
    Column(Modifier.clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(symbol, color = CamWhite, fontSize = 23.sp, fontWeight = FontWeight.Light)
    }
}

private fun savePhoto(context: android.content.Context, jpeg: ByteArray, orientationDegrees: Int): Result<Uri> {
    return try {
        val resolver = context.contentResolver
        val name = "AIHDR_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AI HDR Camera")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create a gallery photo.")
        resolver.openOutputStream(uri)?.use { it.write(jpeg) } ?: error("Could not write the photo.")
        val orientation = when (((orientationDegrees % 360) + 360) % 360) {
            90 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90
            180 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180
            270 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270
            else -> androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
        }
        resolver.openFileDescriptor(uri, "rw")?.use { descriptor ->
            val exif = androidx.exifinterface.media.ExifInterface(descriptor.fileDescriptor)
            val timestamp = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
            exif.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, orientation.toString())
            exif.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME, timestamp)
            exif.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME_ORIGINAL, timestamp)
            exif.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_SOFTWARE, "AI HDR Camera")
            exif.saveAttributes()
        } ?: error("Could not reopen the saved photo to write EXIF metadata.")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val complete = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, complete, null, null)
        }
        Result.success(uri)
    } catch (error: Exception) {
        Result.failure(error)
    }
}

private fun saveHdrReport(context: android.content.Context, report: String): Uri {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        error("Saving a shared diagnostics report requires Android 10 or later.")
    }
    val resolver = context.contentResolver
    val name = "AIHDR_Diagnostics_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt"
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AI HDR Camera")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: error("Could not create the diagnostics report in Downloads.")
    try {
        resolver.openOutputStream(uri)?.use { it.write(report.toByteArray(Charsets.UTF_8)) }
            ?: error("Could not write the diagnostics report.")
        val complete = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        resolver.update(uri, complete, null, null)
        return uri
    } catch (error: Exception) {
        resolver.delete(uri, null, null)
        throw error
    }
}
