package com.example.data

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.example.model.LicenseComparisonResult
import com.example.model.LicenseFields
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class OverlayFlashTarget {
  TOP,
  BOTTOM,
}

enum class OverlayFlashKind {
  ERROR_RED,
  SUCCESS_GREEN,
}

data class OverlayFlashEvent(
  val target: OverlayFlashTarget,
  val isErrorRed: Boolean,
  val kind: OverlayFlashKind =
    if (isErrorRed) OverlayFlashKind.ERROR_RED else OverlayFlashKind.SUCCESS_GREEN,
  val timestampMs: Long = System.currentTimeMillis(),
)

data class SharedVerificationState(
  val isOverlayRunning: Boolean = false,
  val isAccessibilityEnabled: Boolean = false,
  val lastTopFields: LicenseFields? = null,
  val lastBottomDirectFields: LicenseFields? = null,
  val lastTopRawQr: String? = null,
  val lastTopSourceType: String? = null,
  val lastTopExpired: Boolean = false,
  val lastComparison: LicenseComparisonResult? = null,
  val topButtonRedPinned: Boolean = false,
  val bottomButtonRedPinned: Boolean = false,
  val bottomButtonGreenPinned: Boolean = false,
  val pendingOpenCompareNonce: Long = 0L,
  val pendingSharedText: String? = null,
  val pendingSharedNonce: Long = 0L,
  val lastOverlayStatus: String? = null,
  val resetNonce: Long = 0L,
)

/**
 * Process-local state hub shared between MainActivity/ViewModel, FloatingOverlayService,
 * and ClipboardCompareActivity so top-button scans and bottom-button comparisons stay in sync.
 */
object LicenseExtractionHub {

  const val CLIP_LABEL_PREFIX = "证照字段:"
  const val DEFAULT_CLIPBOARD_INTERVAL_MS = 350L

  private val _state = MutableStateFlow(SharedVerificationState())
  val state: StateFlow<SharedVerificationState> = _state.asStateFlow()

  private val _flashEvents = MutableSharedFlow<OverlayFlashEvent>(extraBufferCapacity = 8)
  val flashEvents: SharedFlow<OverlayFlashEvent> = _flashEvents.asSharedFlow()

  private val _cameraQrEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
  val cameraQrEvents: SharedFlow<String> = _cameraQrEvents.asSharedFlow()

  fun dispatchCameraQrResult(qrContent: String) {
    val trimmed = qrContent.trim()
    if (trimmed.isNotEmpty()) {
      _cameraQrEvents.tryEmit(trimmed)
    }
  }

  fun setOverlayRunning(running: Boolean) {
    _state.update {
      it.copy(
        isOverlayRunning = running,
        lastOverlayStatus = if (!running) null else it.lastOverlayStatus,
      )
    }
  }

  fun setAccessibilityEnabled(enabled: Boolean) {
    _state.update { it.copy(isAccessibilityEnabled = enabled) }
  }

  fun setOverlayStatus(status: String?) {
    _state.update { it.copy(lastOverlayStatus = status) }
  }

  fun recordTopExtraction(
    fields: LicenseFields,
    rawQr: String?,
    sourceType: String?,
    isExpired: Boolean,
  ) {
    _state.update {
      it.copy(
        lastTopFields = fields,
        lastBottomDirectFields = null,
        lastTopRawQr = rawQr,
        lastTopSourceType = sourceType,
        lastTopExpired = isExpired,
        topButtonRedPinned = isExpired,
        lastComparison = null,
        bottomButtonRedPinned = false,
        bottomButtonGreenPinned = false,
      )
    }
    if (isExpired) {
      _flashEvents.tryEmit(OverlayFlashEvent(OverlayFlashTarget.TOP, isErrorRed = true))
    }
  }

  fun recordBottomDirectExtraction(
    fields: LicenseFields,
    sourceType: String,
    isExpired: Boolean,
  ) {
    _state.update {
      it.copy(
        lastBottomDirectFields = fields,
        lastTopSourceType = sourceType,
        lastComparison = null,
        bottomButtonRedPinned = isExpired,
        bottomButtonGreenPinned = false,
      )
    }
    if (isExpired) {
      _flashEvents.tryEmit(OverlayFlashEvent(OverlayFlashTarget.BOTTOM, isErrorRed = true))
    }
  }

  fun recordComparison(result: LicenseComparisonResult) {
    val hasDiff = !result.isConsistent
    _state.update {
      it.copy(
        lastComparison = result,
        bottomButtonRedPinned = hasDiff,
        bottomButtonGreenPinned = !hasDiff,
      )
    }
    if (hasDiff) {
      _flashEvents.tryEmit(
        OverlayFlashEvent(
          target = OverlayFlashTarget.BOTTOM,
          isErrorRed = true,
          kind = OverlayFlashKind.ERROR_RED,
        )
      )
    } else {
      _flashEvents.tryEmit(
        OverlayFlashEvent(
          target = OverlayFlashTarget.BOTTOM,
          isErrorRed = false,
          kind = OverlayFlashKind.SUCCESS_GREEN,
        )
      )
    }
  }

  fun clearComparison() {
    _state.update {
      it.copy(
        lastComparison = null,
        bottomButtonRedPinned = false,
        bottomButtonGreenPinned = false,
      )
    }
  }

  fun resetVerificationState() {
    _state.update {
      it.copy(
        lastTopFields = null,
        lastBottomDirectFields = null,
        lastTopRawQr = null,
        lastTopSourceType = null,
        lastTopExpired = false,
        lastComparison = null,
        topButtonRedPinned = false,
        bottomButtonRedPinned = false,
        bottomButtonGreenPinned = false,
        lastOverlayStatus = null,
        resetNonce = System.currentTimeMillis(),
      )
    }
  }

  fun requestOpenCompareSheet() {
    _state.update { it.copy(pendingOpenCompareNonce = System.currentTimeMillis()) }
  }

  fun consumeOpenCompareSheet() {
    _state.update { it.copy(pendingOpenCompareNonce = 0L) }
  }

  fun enqueueSharedText(text: String) {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return
    _state.update {
      it.copy(
        pendingSharedText = trimmed,
        pendingSharedNonce = System.currentTimeMillis(),
      )
    }
  }

  fun consumeSharedText() {
    _state.update { it.copy(pendingSharedText = null, pendingSharedNonce = 0L) }
  }

  fun writeFieldToClipboard(context: Context, label: String, value: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText("$CLIP_LABEL_PREFIX$label", value)
    clipboard.setPrimaryClip(clip)
  }

  fun isAppOwnClip(clip: ClipData?): Boolean {
    val label = clip?.description?.label?.toString() ?: return false
    return label.startsWith(CLIP_LABEL_PREFIX)
  }

  suspend fun copyPairsSequentially(
    context: Context,
    pairs: List<Pair<String, String>>,
    intervalMs: Long = DEFAULT_CLIPBOARD_INTERVAL_MS,
  ) {
    val valid = pairs.filter { it.second.isNotBlank() }
    for ((index, pair) in valid.withIndex()) {
      writeFieldToClipboard(context, pair.first, pair.second)
      if (index < valid.lastIndex) {
        delay(intervalMs)
      }
    }
  }
}
