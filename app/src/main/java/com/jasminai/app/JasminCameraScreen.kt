package com.jasminai.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.ImageView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlin.math.abs

@Composable
internal fun JasminCameraScreen(
    onClose: () -> Unit
) {
    val context = LocalContext.current
    var cameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var useFrontCamera by remember { mutableStateOf(false) }
    var pickedImage by remember { mutableStateOf<android.net.Uri?>(null) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { cameraPermission = it }

    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { pickedImage = it }

    LaunchedEffect(Unit) {
        if (!cameraPermission) cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (cameraPermission) {
            JasminCameraPreview(
                useFrontCamera = useFrontCamera,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Column(
                Modifier.align(Alignment.Center).padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Camera permission is needed for Jasmin Vision.", color = Color.White)
                Spacer(Modifier.height(12.dp))
                Text(
                    "ALLOW CAMERA",
                    color = Color.White,
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0xFF30343A))
                        .clickable { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) }
                        .padding(horizontal = 20.dp, vertical = 12.dp)
                )
            }
        }

        if (pickedImage != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize().background(Color.Black),
                factory = { ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER } },
                update = { it.setImageURI(pickedImage) }
            )
        }

        Row(
            Modifier.fillMaxWidth().align(Alignment.TopStart)
                .padding(start = 18.dp, top = 20.dp, end = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                Modifier.clip(RoundedCornerShape(22.dp))
                    .background(Color(0xD91B1D21))
                    .border(1.dp, Color(0xFF666C74), RoundedCornerShape(22.dp))
                    .padding(horizontal = 15.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(Color(0xFFBFC8D1)))
                Spacer(Modifier.width(9.dp))
                Text("Jasmin is watching", color = Color.White, fontSize = 13.sp)
            }
        }

        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 54.dp, vertical = 26.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            CameraRoundButton("▧") { galleryLauncher.launch("image/*") }
            Box(
                Modifier.size(76.dp).clip(CircleShape)
                    .background(Color(0xFFE11D32))
                    .border(2.dp, Color(0xFFFF8B96), CircleShape)
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center
            ) {
                Text("×", color = Color.White, fontSize = 42.sp)
            }
            CameraRoundButton("⟳") { useFrontCamera = !useFrontCamera }
        }
    }
}

@Composable
private fun CameraRoundButton(
    icon: String,
    onClick: () -> Unit
) {
    Box(
        Modifier.size(58.dp).clip(CircleShape)
            .background(Brush.radialGradient(listOf(Color(0xFF383C43), Color(0xFF15171B))))
            .border(1.dp, Color(0xFF747B84), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(icon, color = Color.White, fontSize = 25.sp)
    }
}

@Composable
private fun JasminCameraPreview(
    useFrontCamera: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var textureView by remember { mutableStateOf<TextureView?>(null) }

    AndroidView(
        modifier = modifier.background(Color.Black),
        factory = { ctx ->
            TextureView(ctx).also { textureView = it }
        },
        update = { textureView = it }
    )

    DisposableEffect(textureView, useFrontCamera) {
        val view = textureView
        if (view == null) {
            onDispose { }
        } else {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val thread = HandlerThread("JasminCameraPreview").apply { start() }
            val handler = Handler(thread.looper)
            var device: CameraDevice? = null
            var session: CameraCaptureSession? = null
            var isClosed = false
            var activePreviewSize: Size? = null

            // TextureView stretches its buffer to the view bounds by default.
            // Use a centered crop to preserve the camera image's natural proportions.
            fun updatePreviewTransform() {
                val previewSize = activePreviewSize ?: return
                if (view.width <= 0 || view.height <= 0) return
                val viewRatio = view.width.toFloat() / view.height.toFloat()
                val bufferRatio = previewSize.width.toFloat() / previewSize.height.toFloat()
                val scaleX = maxOf(1f, bufferRatio / viewRatio)
                val scaleY = maxOf(1f, viewRatio / bufferRatio)
                val transform = Matrix().apply {
                    setScale(scaleX, scaleY, view.width / 2f, view.height / 2f)
                }
                view.setTransform(transform)
            }

            fun startCamera() {
                if (isClosed || !view.isAvailable) return
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return

                try {
                    val cameraId = manager.cameraIdList.firstOrNull { id ->
                        val facing = manager.getCameraCharacteristics(id)
                            .get(CameraCharacteristics.LENS_FACING)
                        if (useFrontCamera) facing == CameraCharacteristics.LENS_FACING_FRONT
                        else facing == CameraCharacteristics.LENS_FACING_BACK
                    } ?: return

                    val chars = manager.getCameraCharacteristics(cameraId)
                    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val choices = map?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
                    val size = choices.minByOrNull {
                        abs(it.width.toFloat() / it.height - 9f / 16f) * 1000f +
                            abs(it.width * it.height - 1280 * 720).toFloat() / 100000f
                    } ?: Size(720, 1280)
                    activePreviewSize = size
                    updatePreviewTransform()

                    view.surfaceTexture?.setDefaultBufferSize(size.width, size.height)
                    manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (isClosed) {
                                camera.close()
                                return
                            }
                            device = camera
                            val texture = view.surfaceTexture ?: return
                            texture.setDefaultBufferSize(size.width, size.height)
                            val surface = Surface(texture)
                            try {
                                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(surface)
                                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                }
                                camera.createCaptureSession(
                                    listOf(surface),
                                    object : CameraCaptureSession.StateCallback() {
                                        override fun onConfigured(created: CameraCaptureSession) {
                                            if (isClosed) {
                                                created.close()
                                                surface.release()
                                                return
                                            }
                                            session = created
                                            try {
                                                created.setRepeatingRequest(request.build(), null, handler)
                                            } catch (_: Exception) {
                                                created.close()
                                            }
                                        }

                                        override fun onConfigureFailed(created: CameraCaptureSession) {
                                            created.close()
                                            surface.release()
                                        }
                                    },
                                    handler
                                )
                            } catch (_: Exception) {
                                surface.release()
                            }
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            device = null
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            camera.close()
                            device = null
                        }
                    }, handler)
                } catch (_: SecurityException) {
                } catch (_: Exception) {
                }
            }

            val listener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    startCamera()
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    updatePreviewTransform()
                }
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }

            view.surfaceTextureListener = listener
            if (view.isAvailable) startCamera()

            onDispose {
                isClosed = true
                view.surfaceTextureListener = null
                try { session?.stopRepeating() } catch (_: Exception) { }
                try { session?.close() } catch (_: Exception) { }
                try { device?.close() } catch (_: Exception) { }
                thread.quitSafely()
            }
        }
    }
}
