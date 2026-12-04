package com.arif.goku.vision

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

data class CameraLookRequest(
    val isFrontCamera: Boolean,
    val query: String
)

/**
 * Phase 9 Live Camera Vision & Object Finder engine powered by CameraX.
 *
 * Supports:
 * - Safe runtime `Manifest.permission.CAMERA` verification.
 * - Live `PreviewView` + `ImageCapture` lifecycle binding for Front or Back lens.
 * - Rotation-corrected, memory-safe JPEG frame compression for multimodal Gemini Vision.
 */
class CameraVisionEngine(context: Context) {

    private val appContext = context.applicationContext
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile
    private var activeProvider: ProcessCameraProvider? = null

    @Volatile
    private var activeImageCapture: ImageCapture? = null

    @Volatile
    private var activeLensIsFront: Boolean = false

    private val bindGeneration = AtomicLong(0L)

    fun hasCameraPermission(): Boolean {
        return try {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun hasCameraHardware(isFrontCamera: Boolean): Boolean {
        return try {
            val pm = appContext.packageManager
            if (isFrontCamera) {
                pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)
            } else {
                pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
            }
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * Binds CameraX Preview + ImageCapture to [lifecycleOwner] and renders into [previewView].
     * Always unbinds previous use cases safely and wraps all provider calls in `try-catch`.
     */
    fun bindPreview(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        useFrontCamera: Boolean,
        onStatus: (ready: Boolean, message: String) -> Unit
    ) {
        if (!hasCameraPermission()) {
            onStatus(false, "Camera permission granted nahi hai.")
            return
        }
        val gen = bindGeneration.incrementAndGet()
        activeImageCapture = null

        try {
            val providerFuture = ProcessCameraProvider.getInstance(appContext)
            providerFuture.addListener(
                {
                    if (gen != bindGeneration.get() ||
                        lifecycleOwner.lifecycle.currentState == Lifecycle.State.DESTROYED ||
                        captureExecutor.isShutdown
                    ) {
                        return@addListener
                    }
                    try {
                        val provider = providerFuture.get()
                        activeProvider = provider
                        provider.unbindAll()

                        val selector = selectCamera(provider, useFrontCamera)
                        val preview = Preview.Builder()
                            .build()
                            .also { it.surfaceProvider = previewView.surfaceProvider }

                        val imageCapture = ImageCapture.Builder()
                            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                            .build()

                        provider.bindToLifecycle(
                            lifecycleOwner,
                            selector,
                            preview,
                            imageCapture
                        )
                        activeImageCapture = imageCapture
                        activeLensIsFront = useFrontCamera
                        onStatus(
                            true,
                            if (useFrontCamera) "Front camera active hai." else "Back camera active hai."
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        activeImageCapture = null
                        onStatus(false, "Camera start nahi ho paya: ${t.message ?: "unknown error"}")
                    }
                },
                ContextCompat.getMainExecutor(appContext)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            onStatus(false, "CameraX unavailable: ${t.message ?: "error"}")
        }
    }

    private fun selectCamera(provider: ProcessCameraProvider, preferFront: Boolean): CameraSelector {
        val preferred = if (preferFront) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }
        return try {
            if (provider.hasCamera(preferred)) {
                preferred
            } else {
                val fallback = if (preferFront) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                if (provider.hasCamera(fallback)) fallback else preferred
            }
        } catch (_: Throwable) {
            preferred
        }
    }

    /**
     * Captures a single frame from the currently bound CameraX `ImageCapture` and returns
     * compressed JPEG bytes resized to at most [maxWidth] pixels.
     */
    suspend fun captureCompressedFrame(
        maxWidth: Int = 960,
        quality: Int = 74
    ): Result<ByteArray> {
        if (!hasCameraPermission()) {
            return Result.failure(SecurityException("Camera permission required."))
        }
        if (captureExecutor.isShutdown) {
            return Result.failure(IllegalStateException("Camera engine shut down."))
        }
        val imageCapture = activeImageCapture ?: return Result.failure(
            IllegalStateException("Camera preview abhi ready nahi hai. Thodi der baad Capture dabayein.")
        )

        val proxy: ImageProxy? = try {
            withTimeoutOrNull(5_000L) {
                suspendCancellableCoroutine { cont ->
                    try {
                        imageCapture.takePicture(
                            captureExecutor,
                            object : ImageCapture.OnImageCapturedCallback() {
                                override fun onCaptureSuccess(image: ImageProxy) {
                                    if (cont.isActive) {
                                        cont.resume(image)
                                    } else {
                                        try {
                                            image.close()
                                        } catch (_: Throwable) {
                                        }
                                    }
                                }

                                override fun onError(exception: ImageCaptureException) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            }
                        )
                    } catch (_: Throwable) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return Result.failure(t)
        }

        if (proxy == null) {
            return Result.failure(IllegalStateException("Camera frame capture timeout ya fail ho gaya."))
        }

        return withContext(Dispatchers.Default) {
            try {
                val bytes = imageProxyToCompressedJpeg(
                    image = proxy,
                    maxWidth = maxWidth,
                    quality = quality
                )
                if (bytes != null && bytes.isNotEmpty()) {
                    Result.success(bytes)
                } else {
                    Result.failure(IllegalStateException("Captured frame empty tha."))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                try {
                    proxy.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun unbindAll() {
        bindGeneration.incrementAndGet()
        activeImageCapture = null
        try {
            activeProvider?.unbindAll()
        } catch (_: Throwable) {
        }
    }

    fun shutdown() {
        unbindAll()
        try {
            captureExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
    }

    companion object {
        fun imageProxyToCompressedJpeg(
            image: ImageProxy,
            maxWidth: Int = 960,
            quality: Int = 74
        ): ByteArray? {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            buffer.rewind()
            val rawBytes = ByteArray(buffer.remaining())
            buffer.get(rawBytes)
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null

            return try {
                val rotation = image.imageInfo.rotationDegrees
                val oriented = if (rotation != 0) {
                    val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                    Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                } else {
                    decoded
                }
                if (oriented !== decoded) decoded.recycle()

                compressBitmapToJpegBytes(oriented, maxWidth = maxWidth, quality = quality)
            } catch (t: Throwable) {
                try {
                    decoded.recycle()
                } catch (_: Throwable) {
                }
                null
            }
        }

        fun compressBitmapToJpegBytes(
            bitmap: Bitmap,
            maxWidth: Int = 960,
            quality: Int = 74
        ): ByteArray {
            val scaled = if (bitmap.width > maxWidth && bitmap.width > 0) {
                val ratio = maxWidth.toFloat() / bitmap.width.toFloat()
                val targetHeight = (bitmap.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, maxWidth, targetHeight, true)
            } else {
                bitmap
            }
            return try {
                val baos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(45, 92), baos)
                baos.toByteArray()
            } finally {
                if (scaled !== bitmap) {
                    try {
                        scaled.recycle()
                    } catch (_: Throwable) {
                    }
                }
                try {
                    bitmap.recycle()
                } catch (_: Throwable) {
                }
            }
        }

        fun parseCameraLookCommand(rawInput: String): CameraLookRequest? {
            val trimmed = rawInput.trim()
            val lower = trimmed.lowercase()
            if (lower.isEmpty()) return null

            val mentionsCamera = lower.contains("camera") ||
                lower.contains("कैमरा") ||
                lower.contains("selfie cam")
            val wantsLookOrFind = lower.contains("kya dikh") ||
                lower.contains("kya hai") ||
                lower.contains("dekho") ||
                lower.contains("dekh ke") ||
                lower.contains("batao") ||
                lower.contains("dhund") ||
                lower.contains("dhoond") ||
                lower.contains("find") ||
                lower.contains("look") ||
                lower.contains("scan") ||
                lower.contains("chashma") ||
                lower.contains("bottle") ||
                lower.contains("identify") ||
                lower.contains("check") ||
                lower.contains("on kar") ||
                lower.contains("chalu")

            val explicitCameraVisionPhrase = (mentionsCamera && wantsLookOrFind) ||
                lower.contains("front camera on") ||
                lower.contains("back camera on") ||
                lower.contains("camera vision") ||
                lower.contains("find my ")

            if (!explicitCameraVisionPhrase) return null

            val isFront = lower.contains("front") ||
                lower.contains("selfie") ||
                lower.contains("samne wala") ||
                lower.contains("फ्रंट")
            return CameraLookRequest(
                isFrontCamera = isFront,
                query = trimmed
            )
        }
    }
}
