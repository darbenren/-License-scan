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
import android.webkit.WebSettings
import android.webkit.WebView
import java.io.File
import com.example.data.LicenseExtractionHub
import com.example.model.ExpiryCheckStatus
import com.example.model.LicenseComparisonResult
import com.example.model.LicenseFieldComparator
import com.example.model.LicenseFieldItem
import com.example.model.LicenseFields
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
  val isAutoCopying: Boolean = false,
  val isAutoCopyFinished: Boolean = false,
  val activeFieldIndex: Int = -1,
  val currentCopyStep: Int = 0,
  val totalCopySteps: Int = 0,
  val dialogMessage: String? = null,
  val warningBanner: String? = null,
  val isComparing: Boolean = false,
  val isOverlayRunning: Boolean = false,
  val overlayStatus: String? = null,
  val comparisonResult: LicenseComparisonResult? = null,
  val showCompareSheet: Boolean = false,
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

  init {
    // Warm up Chromium WebView engine in background once so first URL QR scan skips cold start
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { WebSettings.getDefaultUserAgent(getApplication()) }
    }
    // Keep MainScreen synchronized with FloatingOverlayService and ACTION_SEND share intents
    viewModelScope.launch {
      var lastResetNonce = LicenseExtractionHub.state.value.resetNonce
      LicenseExtractionHub.state.collect { hub ->
        if (hub.resetNonce != lastResetNonce) {
          lastResetNonce = hub.resetNonce
          stopClipboardCycle()
          _uiState.update { current ->
            current.copy(
              fields = LicenseFields(),
              rawQrContent = null,
              sourceType = null,
              hasResult = false,
              comparisonResult = null,
              overlayStatus = null,
              warningBanner = null,
              dialogMessage = null,
              isOverlayRunning = hub.isOverlayRunning,
            )
          }
          return@collect
        }
        _uiState.update { current ->
          val hubFields = hub.lastTopFields ?: hub.lastBottomDirectFields
          val shouldSyncFields =
            hubFields != null &&
              hubFields.hasAnyData &&
              (hubFields != current.fields ||
                hub.lastTopRawQr != current.rawQrContent)
          current.copy(
            isOverlayRunning = hub.isOverlayRunning,
            overlayStatus = hub.lastOverlayStatus,
            comparisonResult = hub.lastComparison,
            fields = if (shouldSyncFields) hubFields else current.fields,
            rawQrContent = if (shouldSyncFields) hub.lastTopRawQr else current.rawQrContent,
            sourceType = if (shouldSyncFields) hub.lastTopSourceType else current.sourceType,
            hasResult = if (shouldSyncFields) true else current.hasResult,
          )
        }
        if (hub.pendingOpenCompareNonce > 0L) {
          LicenseExtractionHub.consumeOpenCompareSheet()
          _uiState.update { it.copy(showCompareSheet = true) }
        }
        val shared = hub.pendingSharedText
        if (!shared.isNullOrBlank() && hub.pendingSharedNonce > 0L) {
          LicenseExtractionHub.consumeSharedText()
          compareWithInput(shared)
        }
      }
    }
  }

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
            dialogMessage = null,
            warningBanner = null,
          )
        }

        val previewDeferred = async {
          PhotoStorageHelper.decodeOrientedThumbnail(context, uri, maxDimension = 256)
        }
        scanAndParse(uri, fileHint = null)
        val preview = previewDeferred.await()
        _uiState.update { it.copy(previewBitmap = preview) }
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
            stage = ProcessingStage.ScanningQr,
            savedToGallery = false,
            galleryUri = null,
            rawQrContent = null,
            sourceType = null,
            fields = LicenseFields(),
            hasResult = false,
            activeFieldIndex = -1,
            dialogMessage = null,
            warningBanner = null,
          )
        }

        // Run lossless gallery save, tiny thumbnail decode, and QR scanning in parallel on local cache file
        val saveDeferred = async {
          PhotoStorageHelper.saveOriginalToGallery(context, handle.file)
        }
        val previewDeferred = async {
          PhotoStorageHelper.decodeOrientedThumbnail(context, handle.uri, handle.file, maxDimension = 256)
        }

        // Attach preview as soon as ready without blocking QR scan
        launch {
          val preview = previewDeferred.await()
          if (preview != null) {
            _uiState.update { it.copy(previewBitmap = preview) }
          }
        }

        try {
          scanAndParse(handle.uri, fileHint = handle.file)
        } finally {
          withContext(NonCancellable) {
            previewDeferred.join()
            val saveResult = saveDeferred.await()
            val savedUri = saveResult.getOrNull()
            _uiState.update {
              it.copy(
                savedToGallery = savedUri != null,
                galleryUri = savedUri,
                warningBanner = if (savedUri == null) "原图保存到系统相册失败" else it.warningBanner,
              )
            }
            // Delete temporary cache file only after gallery save and preview decode finish
            PhotoStorageHelper.deleteQuietly(handle.file)
          }
        }
      }
  }

  private suspend fun scanAndParse(imageUri: Uri, fileHint: File?) {
    val context = getApplication<Application>()
    val qrContent = qrCodeScanner.scanQrCode(context, imageUri, fileHint)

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
            if (merged.hasAnyData) {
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
        val isExpired = parseResult.fields.checkExpiryStatus() is ExpiryCheckStatus.Expired
        LicenseExtractionHub.recordTopExtraction(
          fields = parseResult.fields,
          rawQr = parseResult.rawContent,
          sourceType = parseResult.sourceType,
          isExpired = isExpired,
        )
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
        // Automatically start single-pass sequential clipboard copy as soon as any target field is extracted
        if (parseResult.fields.hasAnyField) {
          startSinglePassAutoCopy()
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

  private fun startSinglePassAutoCopy() {
    val items = _uiState.value.orderedItems
    val validIndices = items.indices.filter { !items[it].isBlank }
    if (validIndices.isEmpty()) return

    cycleJob?.cancel()
    cycleJob =
      viewModelScope.launch {
        _uiState.update {
          it.copy(
            isAutoCopying = true,
            isAutoCopyFinished = false,
            totalCopySteps = validIndices.size,
            currentCopyStep = 0,
          )
        }

        for ((pos, fieldIndex) in validIndices.withIndex()) {
          if (!isActive) return@launch
          val item = items[fieldIndex]
          writeToClipboard(item.label, item.value)
          _uiState.update {
            it.copy(
              activeFieldIndex = fieldIndex,
              currentCopyStep = pos + 1,
              totalCopySteps = validIndices.size,
              isAutoCopying = true,
              isAutoCopyFinished = false,
            )
          }

          // Wait directly between items without per-frame progress updates
          if (pos < validIndices.lastIndex) {
            delay(CLIPBOARD_INTERVAL_MS)
          }
        }

        _uiState.update {
          it.copy(
            isAutoCopying = false,
            isAutoCopyFinished = true,
          )
        }
      }
  }

  private fun stopClipboardCycle() {
    cycleJob?.cancel()
    cycleJob = null
    _uiState.update {
      it.copy(
        isAutoCopying = false,
        isAutoCopyFinished = false,
        activeFieldIndex = -1,
        currentCopyStep = 0,
        totalCopySteps = 0,
      )
    }
  }

  fun copySingleField(item: LicenseFieldItem) {
    if (item.isBlank) return
    // Manual tap stops any in-progress auto copy so it won't overwrite the user's choice
    cycleJob?.cancel()
    cycleJob = null
    writeToClipboard(item.label, item.value)
    _uiState.update {
      it.copy(
        activeFieldIndex = item.type.order,
        isAutoCopying = false,
      )
    }
    _events.tryEmit(ScannerEvent.ShowToast("已复制：${item.label}"))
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

  fun openCompareSheet() {
    _uiState.update { it.copy(showCompareSheet = true) }
  }

  fun dismissCompareSheet() {
    _uiState.update { it.copy(showCompareSheet = false) }
  }

  fun clearComparison() {
    LicenseExtractionHub.clearComparison()
  }

  fun resetVerificationState() {
    LicenseExtractionHub.resetVerificationState()
    _events.tryEmit(ScannerEvent.ShowToast("已清除上下按钮状态"))
  }

  fun compareWithInput(rawInput: String) {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty()) return
    val topFields = _uiState.value.fields.takeIf { it.hasAnyData } ?: LicenseExtractionHub.state.value.lastTopFields
    if (topFields == null || !topFields.hasAnyData) {
      _events.tryEmit(ScannerEvent.ShowToast("请先扫描二维码提取基准内容"))
      return
    }
    _uiState.update { it.copy(showCompareSheet = false, isComparing = true) }
    viewModelScope.launch {
      try {
        val context = getApplication<Application>()
        val (bottomFields, sourceLabel) =
          if (fieldParser.isHttpUrl(trimmed)) {
            when (val webResult = webPageExtractor.extractFromUrl(context, trimmed)) {
              is WebExtractResult.Extracted -> {
                webResult.fields.mergeMissingFrom(fieldParser.extractFromUrlQuery(trimmed)) to "网页DOM与下拉项"
              }
              is WebExtractResult.Failed -> {
                fieldParser.extractFromUrlQuery(trimmed) to "链接参数"
              }
            }
          } else {
            fieldParser.extractFromPlainText(trimmed)
              .mergeMissingFrom(fieldParser.extractFromResponseBody(trimmed)) to "粘贴/分享文本"
          }
        applyComparisonResult(topFields, bottomFields, sourceLabel)
      } finally {
        _uiState.update { it.copy(isComparing = false) }
      }
    }
  }

  fun compareWithWebView(webView: WebView) {
    val topFields = _uiState.value.fields.takeIf { it.hasAnyData } ?: LicenseExtractionHub.state.value.lastTopFields
    if (topFields == null || !topFields.hasAnyData) {
      _events.tryEmit(ScannerEvent.ShowToast("请先扫描二维码提取基准内容"))
      return
    }
    _uiState.update { it.copy(isComparing = true) }
    viewModelScope.launch {
      try {
        val (bottomFields, _) = webPageExtractor.extractFromLiveWebView(webView)
        _uiState.update { it.copy(showCompareSheet = false) }
        applyComparisonResult(topFields, bottomFields, "内置网页全量DOM")
      } finally {
        _uiState.update { it.copy(isComparing = false) }
      }
    }
  }

  private suspend fun applyComparisonResult(
    topFields: LicenseFields,
    bottomFields: LicenseFields,
    sourceLabel: String,
  ) {
    if (!bottomFields.hasAnyData) {
      _events.tryEmit(ScannerEvent.ShowToast("未从中提取到可对比的证照字段"))
      return
    }
    val comparison = LicenseFieldComparator.compare(topFields, bottomFields, sourceLabel)
    LicenseExtractionHub.recordComparison(comparison)
    if (comparison.isConsistent) {
      _events.tryEmit(ScannerEvent.ShowToast("核验一致，未执行复制"))
    } else {
      val copyPairs = comparison.copyableDiffs.map { it.label to it.bottomValue }
      if (copyPairs.isNotEmpty()) {
        _events.tryEmit(ScannerEvent.ShowToast("发现 ${comparison.diffs.size} 项不一致，已复制不同项"))
        LicenseExtractionHub.copyPairsSequentially(getApplication(), copyPairs)
      } else {
        _events.tryEmit(ScannerEvent.ShowToast("发现有效日期不一致（仅核验不复制）"))
      }
    }
  }

  private fun writeToClipboard(label: String, value: String) {
    LicenseExtractionHub.writeFieldToClipboard(getApplication(), label, value)
  }

  override fun onCleared() {
    super.onCleared()
    cycleJob?.cancel()
    scanJob?.cancel()
    PhotoStorageHelper.deleteQuietly(pendingCapture?.file)
    qrCodeScanner.close()
  }

  companion object {
    const val CLIPBOARD_INTERVAL_MS = 350L
    const val QR_SCAN_FAILED_MESSAGE = "二维码识别失败"
    private const val KEY_PENDING_CAPTURE_PATH = "pending_capture_path"
  }
}
