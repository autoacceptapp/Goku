package com.arif.goku.adb

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

data class VirtualDisplayConfig(
    val width: Int = DEFAULT_WIDTH,
    val height: Int = DEFAULT_HEIGHT,
    val dpi: Int = DEFAULT_DPI,
    val name: String = VIRTUAL_DISPLAY_NAME
) {
    companion object {
        const val DEFAULT_WIDTH = 720
        const val DEFAULT_HEIGHT = 1280
        const val DEFAULT_DPI = 320
        const val VIRTUAL_DISPLAY_NAME = "GokuVirtualDisplay"
    }
}

interface VirtualDisplaySession : AutoCloseable {
    val displayId: Int
    val width: Int
    val height: Int
    override fun close()
}

private class AndroidVirtualDisplaySession(
    private val virtualDisplay: VirtualDisplay,
    private val imageReader: ImageReader,
    override val displayId: Int,
    override val width: Int,
    override val height: Int
) : VirtualDisplaySession {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { virtualDisplay.release() }
            runCatching { imageReader.close() }
        }
    }
}

/**
 * Phase 10 Headless Virtual Display Controller.
 *
 * Creates an off-screen `VirtualDisplay` backed by an `ImageReader` surface (`720x1280`, 320 dpi),
 * launches apps & injects display-scoped ADB input (`am start --display <id>`, `input -d <id> tap`),
 * and guarantees clean release of both `VirtualDisplay` and `ImageReader` inside `finally` blocks.
 */
class VirtualDisplayController(
    private val context: Context,
    private val adbManager: LocalAdbManager,
    private val customSessionFactory: ((VirtualDisplayConfig) -> Result<VirtualDisplaySession>)? = null
) {
    private val appContext = context.applicationContext

    private val _activeDisplayId = MutableStateFlow<Int?>(null)
    val activeDisplayId: StateFlow<Int?> = _activeDisplayId.asStateFlow()

    fun createSession(config: VirtualDisplayConfig = VirtualDisplayConfig()): Result<VirtualDisplaySession> {
        customSessionFactory?.let { factory ->
            return factory(config)
        }

        val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            ?: return Result.failure(IllegalStateException("DisplayManager service unavailable on this device."))

        val imageReader = try {
            ImageReader.newInstance(
                config.width.coerceAtLeast(320),
                config.height.coerceAtLeast(480),
                PixelFormat.RGBA_8888,
                2
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return Result.failure(IllegalStateException("Failed to allocate VirtualDisplay ImageReader: ${e.message}", e))
        }

        var virtualDisplay: VirtualDisplay? = null
        return try {
            virtualDisplay = displayManager.createVirtualDisplay(
                config.name,
                config.width.coerceAtLeast(320),
                config.height.coerceAtLeast(480),
                config.dpi.coerceIn(120, 640),
                imageReader.surface,
                0
            )
            val created = virtualDisplay
                ?: throw IllegalStateException("OEM ROM returned null VirtualDisplay.")
            val displayId = created.display?.displayId ?: -1
            if (displayId <= 0) {
                throw IllegalStateException("VirtualDisplay returned invalid displayId=$displayId.")
            }

            Result.success(
                AndroidVirtualDisplaySession(
                    virtualDisplay = created,
                    imageReader = imageReader,
                    displayId = displayId,
                    width = config.width.coerceAtLeast(320),
                    height = config.height.coerceAtLeast(480)
                )
            )
        } catch (ce: CancellationException) {
            runCatching { virtualDisplay?.release() }
            runCatching { imageReader.close() }
            throw ce
        } catch (sec: SecurityException) {
            runCatching { virtualDisplay?.release() }
            runCatching { imageReader.close() }
            Result.failure(
                SecurityException("OEM ROM blocked VirtualDisplay creation: ${sec.message}", sec)
            )
        } catch (e: Exception) {
            runCatching { virtualDisplay?.release() }
            runCatching { imageReader.close() }
            Result.failure(
                IllegalStateException("VirtualDisplay creation failed: ${e.message}", e)
            )
        }
    }

    /**
     * Runs [block] inside an active `VirtualDisplaySession` and always releases
     * `VirtualDisplay` + `ImageReader` in `finally`.
     */
    suspend fun <T> withVirtualDisplaySession(
        config: VirtualDisplayConfig = VirtualDisplayConfig(),
        block: suspend (VirtualDisplaySession) -> T
    ): Result<T> {
        val session = createSession(config).getOrElse { err ->
            return Result.failure(err)
        }
        _activeDisplayId.value = session.displayId
        return try {
            Result.success(block(session))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            _activeDisplayId.value = null
            runCatching { session.close() }
        }
    }

    suspend fun launchApp(session: VirtualDisplaySession, packageName: String): Result<String> {
        return adbManager.launchAppOnVirtualDisplay(packageName, session.displayId)
    }

    suspend fun tap(session: VirtualDisplaySession, x: Int, y: Int): Result<String> {
        return adbManager.inputTapOnDisplay(session.displayId, x, y)
    }

    suspend fun typeText(session: VirtualDisplaySession, text: String): Result<String> {
        return adbManager.inputTextOnDisplay(session.displayId, text)
    }

    suspend fun swipe(
        session: VirtualDisplaySession,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int = 280
    ): Result<String> {
        return adbManager.inputSwipeOnDisplay(session.displayId, x1, y1, x2, y2, durationMs)
    }

    suspend fun runShell(session: VirtualDisplaySession, command: String): Result<String> {
        return adbManager.runShellCommandOnDisplay(session.displayId, command)
    }
}
