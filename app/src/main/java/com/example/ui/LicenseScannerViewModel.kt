package com.example.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.example.data.HeadlessWebPageExtractor
import com.example.data.LicenseFieldParser
import com.example.data.ParseResult
import com.example.data.PhotoStorageHelper
import com.example.data.QrCodeScanner
import com.example.data.TempPhotoHandle
import com.example.data.WebExtractResult
import java.io.File
import com.example.model.LicenseFieldItem
import com.example.model.LicenseFields
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed interface ProcessingStage {
  data object Idle : ProcessingStage

  data object SavingPhoto : ProcessingStage

  data object ScanningQr : ProcessingStage

  data object FetchingUrl : ProcessingStage
}

data class ScannerUiState(
  val stage: ProcessingStage = ProcessingStage.Idle,
  val previewBitmap: Bitmap? = null,
  val savedToGallery: Boolean = false,
  val galleryUri: Uri? = null,
  val rawQrContent: String? = null,
  val sourceType: String? = null,
  val fields: LicenseFields = LicenseFields(),
  val hasResult: Boolean = false,
  val isCycling: Boolean = false,
  val activeFieldIndex: Int = -1,
  val cycleProgress: Float = 0f,
  val dialogMessage: String? = null,
  val warningBanner: String? = null,
) {
  val isBusy: Boolean
    get() = stage != ProcessingStage.Idle

  val orderedItems: List<LicenseFieldItem>
    get() = fields.orderedItems()

  val activeFieldItem: LicenseFieldItem?
    get() = orderedItems.getOrNull(activeFieldIndex)
}

sealed interface ScannerEvent {
  data class ShowToast(val message: String) : ScannerEvent
}

class LicenseScannerViewModel(
  application: Application,
  private val savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {

  private val qrCodeScanner = QrCodeScanner()
  private val fieldParser = LicenseFieldParser()
  private val webPageExtractor = HeadlessWebPageExtractor(fieldParser)
  private val clipboardManager =
    application.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

  private val _uiState = MutableStateFlow(ScannerUiState())
  val uiState: StateFlow<ScannerUiState> = _uiState.asStateFlow()

  private val _events = MutableSharedFlow<ScannerEvent>(extraBufferCapacity = 4)
  val events: SharedFlow<ScannerEvent> = _events.asSharedFlow()

  private var pendingCapture: TempPhotoHandle? = null
  private var cycleJob: Job? = null
  private var scanJob: Job? = null

  fun prepareCameraCapture(): Uri {
    PhotoStorageHelper.deleteQuietly(resolvePendingCapture()?.file)
    val handle = PhotoStorageHelper.createTempPhotoHandle(getApplication())
    pendingCapture = handle
    savedStateHandle[KEY_PENDING_CAPTURE_PATH] = handle.file.absolutePath
    return handle.uri
  }

  fun onCameraCaptureResult(success: Boolean) {
    val handle = resolvePendingCapture()
    pendingCapture = null
    savedStateHandle[KEY_PENDING_CAPTURE_PATH] = null
    if (handle == null) return
    if (!success) {
      PhotoStorageHelper.deleteQuietly(handle.file)
      return
    }
    processCapturedPhoto(handle)
  }

  private fun resolvePendingCapture(): TempPhotoHandle? {
    pendingCapture?.let { return it }
    val path = savedStateHandle.get<String>(KEY_PENDING_CAPTURE_PATH) ?: return null
    val file = File(path)
    if (!file.exists()) return null
    val context = getApplication<Application>()
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    return TempPhotoHandle(file = file, uri = uri)
  }

  fun onGalleryPhotoSelected(uri: Uri) {
    stopClipboardCycle()
    scanJob?.cancel()
    scanJob =
      viewModelScope.launch {
        val context = getApplication<Application>()
        _uiState.update {
          it.copy(
            stage = ProcessingStage.ScanningQr,
            savedToGallery = false,
            galleryUri = uri,
            rawQrContent = null,
            sourceType = null,
            fields = LicenseFields(),
            hasResult = false,
            activeFieldIndex = -1,
            cycleProgress = 0f,
            dialogMessage = null,
            warningBanner = null,
          )
        }

        val preview = PhotoStorageHelper.decodeOrientedBitmap(context, uri, 900)
        _uiState.update { it.copy(previewBitmap = preview) }

        scanAndParse(uri)
      }
  }

  private fun processCapturedPhoto(handle: TempPhotoHandle) {
    stopClipboardCycle()
    scanJob?.cancel()
    scanJob =
      viewModelScope.launch {
        val context = getApplication<Application>()
        _uiState.update {
          it.copy(
            stage = ProcessingStage.SavingPhoto,
            savedToGallery = false,
            galleryUri = null,
            rawQrContent = null,
            sourceType = null,
            fields = LicenseFields(),
            hasResult = false,
            activeFieldIndex = -1,
            cycleProgress = 0f,
            dialogMessage = null,
            warningBanner = null,
          )
        }

        // Save original full-resolution bytes to system gallery via MediaStore (Android 10+)
        val saveResult = PhotoStorageHelper.saveOriginalToGallery(context, handle.file)
        val savedUri = saveResult.getOrNull()
        val scanTargetUri = savedUri ?: handle.uri

        val preview = PhotoStorageHelper.decodeOrientedBitmap(context, scanTargetUri, 900)

        if (savedUri != null) {
          _uiState.update {
            it.copy(
              savedToGallery = true,
              galleryUri = savedUri,
              previewBitmap = preview,
              stage = ProcessingStage.ScanningQr,
            )
          }
        } else {
          _uiState.update {
            it.copy(
              savedToGallery = false,
              previewBitmap = preview,
              warningBanner = "原图保存到系统相册失败",
              stage = ProcessingStage.ScanningQr,
            )
          }
        }

        try {
          scanAndParse(scanTargetUri)
        } finally {
          // Delete temporary cache file once saved in gallery (or after scanning if save failed)
          PhotoStorageHelper.deleteQuietly(handle.file)
        }
      }
  }

  private suspend fun scanAndParse(imageUri: Uri) {
    val context = getApplication<Application>()
    val qrContent = qrCodeScanner.scanQrCode(context, imageUri)

    if (qrContent.isNullOrBlank()) {
      _uiState.update {
        it.copy(
          stage = ProcessingStage.Idle,
          dialogMessage = QR_SCAN_FAILED_MESSAGE,
        )
      }
      _events.tryEmit(ScannerEvent.ShowToast(QR_SCAN_FAILED_MESSAGE))
      return
    }

    val isUrl = fieldParser.isHttpUrl(qrContent)
    _uiState.update {
      it.copy(
        rawQrContent = qrContent,
        stage = if (isUrl) ProcessingStage.FetchingUrl else ProcessingStage.ScanningQr,
      )
    }

    val parseResult =
      if (isUrl) {
        // Load the webpage invisibly in a background WebView so JS/AJAX pages render completely
        val queryFields = fieldParser.extractFromUrlQuery(qrContent)
        when (val webResult = webPageExtractor.extractFromUrl(context, qrContent)) {
          is WebExtractResult.Extracted -> {
            val merged = webResult.fields.mergeMissingFrom(queryFields)
            if (merged.hasAnyField) {
              ParseResult.Success(
                fields = merged,
                sourceType = "后台网页提取",
                rawContent = qrContent,
              )
            } else {
              // Fallback to direct HTTP request (e.g. non-HTML JSON endpoint or blocked WebView asset)
              fieldParser.parseQrContent(qrContent)
            }
          }
          is WebExtractResult.Failed -> {
            // Fallback to direct OkHttp request before surfacing error
            val httpFallback = fieldParser.parseQrContent(qrContent)
            if (httpFallback is ParseResult.Success) {
              httpFallback
            } else {
              ParseResult.FetchError(
                message = webResult.message,
                rawContent = qrContent,
              )
            }
          }
        }
      } else {
        fieldParser.parseQrContent(qrContent)
      }

    when (parseResult) {
      is ParseResult.Success -> {
        _uiState.update {
          it.copy(
            stage = ProcessingStage.Idle,
            fields = parseResult.fields,
            sourceType = parseResult.sourceType,
            rawQrContent = parseResult.rawContent,
            hasResult = true,
            warningBanner = null,
          )
        }
        // Automatically start the 2-second clipboard cycle when all 6 fields are extracted
        if (parseResult.fields.isAllExtracted) {
          startClipboardCycle(startIndex = 0)
        }
      }
      is ParseResult.FetchError -> {
        _uiState.update {
          it.copy(
            stage = ProcessingStage.Idle,
            rawQrContent = parseResult.rawContent,
            warningBanner = "网页提取失败：${parseResult.message}",
          )
        }
      }
      is ParseResult.EmptyFields -> {
        _uiState.update {
          it.copy(
            stage = ProcessingStage.Idle,
            rawQrContent = parseResult.rawContent,
            warningBanner = "已在后台打开二维码网页，但未从中提取到目标字段",
          )
        }
      }
    }
  }

  fun startClipboardCycle(startIndex: Int = _uiState.value.activeFieldIndex.coerceAtLeast(0)) {
    val items = _uiState.value.orderedItems
    if (items.none { !it.isBlank }) return

    cycleJob?.cancel()
    val validIndices = items.indices.filter { !items[it].isBlank }
    if (validIndices.isEmpty()) return

    val initialPos =
      validIndices.indexOf(startIndex).takeIf { it >= 0 } ?: 0

    cycleJob =
      viewModelScope.launch {
        _uiState.update { it.copy(isCycling = true) }
        var pos = initialPos
        while (isActive) {
          val index = validIndices[pos]
          val item = items[index]
          writeToClipboard(item.label, item.value)
          _uiState.update {
            it.copy(
              activeFieldIndex = index,
              cycleProgress = 0f,
              isCycling = true,
            )
          }

          val steps = 20
          val stepDelay = CLIPBOARD_INTERVAL_MS / steps
          for (step in 1..steps) {
            delay(stepDelay)
            _uiState.update { it.copy(cycleProgress = step.toFloat() / steps.toFloat()) }
          }

          pos = (pos + 1) % validIndices.size
        }
      }
  }

  fun pauseClipboardCycle() {
    cycleJob?.cancel()
    cycleJob = null
    _uiState.update { it.copy(isCycling = false, cycleProgress = 0f) }
  }

  fun stopClipboardCycle() {
    cycleJob?.cancel()
    cycleJob = null
    _uiState.update { it.copy(isCycling = false, activeFieldIndex = -1, cycleProgress = 0f) }
  }

  fun toggleClipboardCycle() {
    if (_uiState.value.isCycling) {
      pauseClipboardCycle()
    } else {
      val nextStart = if (_uiState.value.activeFieldIndex >= 0) _uiState.value.activeFieldIndex else 0
      startClipboardCycle(nextStart)
    }
  }

  fun restartClipboardCycle() {
    startClipboardCycle(startIndex = 0)
  }

  fun advanceToNextField() {
    val items = _uiState.value.orderedItems
    val validIndices = items.indices.filter { !items[it].isBlank }
    if (validIndices.isEmpty()) return
    val currentPos = validIndices.indexOf(_uiState.value.activeFieldIndex)
    val nextIndex = validIndices[(currentPos + 1) % validIndices.size]
    if (_uiState.value.isCycling) {
      startClipboardCycle(nextIndex)
    } else {
      val item = items[nextIndex]
      writeToClipboard(item.label, item.value)
      _uiState.update { it.copy(activeFieldIndex = nextIndex, cycleProgress = 0f) }
      _events.tryEmit(ScannerEvent.ShowToast("已复制：${item.label}"))
    }
  }

  fun copySingleField(item: LicenseFieldItem) {
    if (item.isBlank) return
    writeToClipboard(item.label, item.value)
    _uiState.update { it.copy(activeFieldIndex = item.type.order, cycleProgress = 0f) }
    _events.tryEmit(ScannerEvent.ShowToast("已复制：${item.label}"))
    if (_uiState.value.isCycling) {
      startClipboardCycle(item.type.order)
    }
  }

  fun dismissDialog() {
    _uiState.update { it.copy(dialogMessage = null) }
  }

  fun dismissWarningBanner() {
    _uiState.update { it.copy(warningBanner = null) }
  }

  fun showMessage(message: String) {
    _uiState.update { it.copy(dialogMessage = message) }
  }

  private fun writeToClipboard(label: String, value: String) {
    val clip = ClipData.newPlainText(label, value)
    clipboardManager.setPrimaryClip(clip)
  }

  override fun onCleared() {
    super.onCleared()
    cycleJob?.cancel()
    scanJob?.cancel()
    PhotoStorageHelper.deleteQuietly(pendingCapture?.file)
    qrCodeScanner.close()
  }

  companion object {
    const val CLIPBOARD_INTERVAL_MS = 2000L
    const val QR_SCAN_FAILED_MESSAGE = "二维码识别失败"
    private const val KEY_PENDING_CAPTURE_PATH = "pending_capture_path"
  }
}
