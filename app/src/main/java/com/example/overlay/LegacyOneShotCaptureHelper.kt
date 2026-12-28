package com.example.overlay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Low-power Android 10 (API 29) one-shot screen capture helper.
 *
 * Keeps a single authorized [MediaProjection] session alive while the floating overlay is running
 * so the system consent dialog is shown only once per overlay session, while creating and
 * releasing [VirtualDisplay] and [ImageReader] strictly per tap for a single frame (no standby
 * mirroring or continuous CPU/GPU capture).
 */
class LegacyOneShotCaptureHelper(context: Context) {

  private val appContext = context.applicationContext
  private val projectionManager =
    appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
  private val mainHandler = Handler(Looper.getMainLooper())

  @Volatile
  private var mediaProjection: MediaProjection? = null

  private val projectionCallback =
    object : MediaProjection.Callback() {
      override fun onStop() {
        mediaProjection = null
      }
    }

  val isReady: Boolean
    get() = mediaProjection != null

  fun initSession(resultCode: Int, data: Intent): Boolean {
    releaseAll()
    val projection =
      runCatching { projectionManager.getMediaProjection(resultCode, data) }.getOrNull()
        ?: return false
    projection.registerCallback(projectionCallback, mainHandler)
    mediaProjection = projection
    return true
  }

  @Suppress("DEPRECATION")
  suspend fun captureOneFrame(windowManager: WindowManager?): Bitmap? {
    val projection = mediaProjection ?: return null
    val metrics = DisplayMetrics()
    val wm = windowManager ?: (appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
    runCatching { wm.defaultDisplay.getRealMetrics(metrics) }
      .onFailure { metrics.setTo(appContext.resources.displayMetrics) }

    val width = metrics.widthPixels
    val height = metrics.heightPixels
    val density = metrics.densityDpi
    if (width <= 0 || height <= 0) return null

    val handlerThread = HandlerThread("legacy_oneshot_capture").apply { start() }
    val captureHandler = Handler(handlerThread.looper)
    var imageReader: ImageReader? = null
    var virtualDisplay: VirtualDisplay? = null

    try {
      imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
      val activeReader = imageReader

      val bitmap =
        withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
          suspendCancellableCoroutine<Bitmap?> { continuation ->
            val finished = AtomicBoolean(false)

            activeReader.setOnImageAvailableListener(
              { reader ->
                if (finished.get()) return@setOnImageAvailableListener
                val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                val extractedBitmap =
                  try {
                    val plane = image.planes.firstOrNull()
                    if (plane == null) {
                      null
                    } else {
                      val buffer = plane.buffer
                      val pixelStride = plane.pixelStride
                      val rowStride = plane.rowStride
                      val rowPadding = rowStride - pixelStride * width
                      val paddedWidth = width + (rowPadding / pixelStride).coerceAtLeast(0)

                      val paddedBitmap =
                        Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                      paddedBitmap.copyPixelsFromBuffer(buffer)

                      if (paddedWidth != width) {
                        val cropped = Bitmap.createBitmap(paddedBitmap, 0, 0, width, height)
                        paddedBitmap.recycle()
                        cropped
                      } else {
                        paddedBitmap
                      }
                    }
                  } catch (_: Exception) {
                    null
                  } finally {
                    runCatching { image.close() }
                  }

                if (extractedBitmap == null) return@setOnImageAvailableListener

                if (finished.compareAndSet(false, true) && continuation.isActive) {
                  continuation.resume(extractedBitmap)
                } else {
                  extractedBitmap?.recycle()
                }
              },
              captureHandler,
            )

            try {
              virtualDisplay =
                projection.createVirtualDisplay(
                  VIRTUAL_DISPLAY_NAME,
                  width,
                  height,
                  density,
                  DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                  activeReader.surface,
                  null,
                  captureHandler,
                )
            } catch (_: SecurityException) {
              // Session revoked by OS; force re-authorization on next tap
              releaseAll()
              if (finished.compareAndSet(false, true) && continuation.isActive) {
                continuation.resume(null)
              }
            } catch (_: IllegalStateException) {
              releaseAll()
              if (finished.compareAndSet(false, true) && continuation.isActive) {
                continuation.resume(null)
              }
            }

            continuation.invokeOnCancellation {
              finished.set(true)
              runCatching { activeReader.setOnImageAvailableListener(null, null) }
            }
          }
        }
      return bitmap
    } finally {
      runCatching { imageReader?.setOnImageAvailableListener(null, null) }
      runCatching { virtualDisplay?.release() }
      runCatching { imageReader?.close() }
      runCatching { handlerThread.quitSafely() }
    }
  }

  fun releaseAll() {
    val current = mediaProjection
    mediaProjection = null
    if (current != null) {
      runCatching { current.unregisterCallback(projectionCallback) }
      runCatching { current.stop() }
    }
  }

  companion object {
    private const val VIRTUAL_DISPLAY_NAME = "license_qr_oneshot"
    private const val CAPTURE_TIMEOUT_MS = 2_500L
  }
}
