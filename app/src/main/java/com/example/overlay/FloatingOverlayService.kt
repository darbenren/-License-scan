package com.example.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.HeadlessWebPageExtractor
import com.example.data.LicenseExtractionHub
import com.example.data.LicenseFieldParser
import com.example.data.OverlayFlashTarget
import com.example.data.ParseResult
import com.example.data.QrCodeScanner
import com.example.data.WebExtractResult
import com.example.model.ExpiryCheckStatus
import com.example.model.LicenseFieldComparator
import com.example.model.LicenseFields
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 3-button floating overlay powered by SYSTEM_ALERT_WINDOW, MediaProjection, and
 * ScreenTextAccessibilityService (enabled by explicit user confirmation).
 *
 * - Top button (上): captures current screen frame, scans QR code offline, loads webpage in
 *   background, extracts 5 copyable fields + expiry date, auto-copies fields sequentially,
 *   and flashes red if expiry date is expired.
 * - Middle button (中): opens / brings MainActivity to foreground.
 * - Bottom button (下): directly reads the currently opened screen's UI node tree (including
 *   WebView nodes and scrollable content) via ScreenTextAccessibilityService, extracts the
 *   5 copyable fields + expiry date, compares against the top button result, copies differing
 *   copyable fields once, and flashes red when inconsistent.
 */
class FloatingOverlayService : Service() {

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val fieldParser = LicenseFieldParser()
  private val webPageExtractor = HeadlessWebPageExtractor(fieldParser)
  private val qrCodeScanner = QrCodeScanner()

  private var windowManager: WindowManager? = null
  private var overlayRoot: LinearLayout? = null
  private var topButton: LinearLayout? = null
  private var middleButton: LinearLayout? = null
  private var bottomButton: LinearLayout? = null
  private var layoutParams: WindowManager.LayoutParams? = null

  private var mediaProjection: MediaProjection? = null
  private var virtualDisplay: VirtualDisplay? = null
  private var imageReader: ImageReader? = null
  private var captureThread: HandlerThread? = null
  private var captureHandler: Handler? = null
  private var screenWidth = 1080
  private var screenHeight = 1920
  private var screenDensity = 320

  private var topFlashJob: Job? = null
  private var bottomFlashJob: Job? = null
  private var isScanning = false
  private var isComparing = false

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    createNotificationChannel()
    observeHubEvents()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopSelf()
        return START_NOT_STICKY
      }
      ACTION_START -> {
        if (!Settings.canDrawOverlays(this)) {
          showToast("请先授予“显示在其他应用上层”权限")
          stopSelf()
          return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData: Intent? =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
          } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
          }

        // Foreground service type MUST be promoted before obtaining MediaProjection on Android 14+
        startOverlayForeground()

        if (resultCode == Activity.RESULT_OK && resultData != null) {
          initMediaProjection(resultCode, resultData)
        } else {
          showToast("未授予屏幕捕获权限，上按钮扫码功能不可用")
        }

        if (overlayRoot == null) {
          showOverlayView()
        }
        LicenseExtractionHub.setOverlayRunning(true)
      }
    }
    return START_NOT_STICKY
  }

  private fun startOverlayForeground() {
    val notification = buildNotification()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  private fun createNotificationChannel() {
    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val channel =
      NotificationChannel(
        CHANNEL_ID,
        getString(R.string.overlay_notification_channel),
        NotificationManager.IMPORTANCE_LOW,
      )
    manager.createNotificationChannel(channel)
  }

  private fun buildNotification(): Notification {
    val openIntent =
      Intent(this, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
      }
    val openPending =
      PendingIntent.getActivity(
        this,
        0,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val stopIntent = Intent(this, FloatingOverlayService::class.java).apply { action = ACTION_STOP }
    val stopPending =
      PendingIntent.getService(
        this,
        1,
        stopIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_overlay_scan)
      .setContentTitle(getString(R.string.overlay_notification_title))
      .setContentText(getString(R.string.overlay_notification_text))
      .setContentIntent(openPending)
      .setOngoing(true)
      .addAction(0, getString(R.string.overlay_action_stop), stopPending)
      .build()
  }

  private fun observeHubEvents() {
    serviceScope.launch {
      LicenseExtractionHub.flashEvents.collect { event ->
        if (event.isErrorRed) {
          when (event.target) {
            OverlayFlashTarget.TOP -> flashButtonRed(topButton, isTop = true)
            OverlayFlashTarget.BOTTOM -> flashButtonRed(bottomButton, isTop = false)
          }
        }
      }
    }
    serviceScope.launch {
      LicenseExtractionHub.state.collectLatest { state ->
        // Keep subtle red indicator when pinned (expired top / inconsistent bottom)
        if (topFlashJob?.isActive != true) {
          topButton?.background =
            buildButtonDrawable(
              fillColor = if (state.topButtonRedPinned) COLOR_RED_PINNED else COLOR_TOP_BG,
              strokeColor = if (state.topButtonRedPinned) COLOR_RED_BRIGHT else Color.TRANSPARENT,
              strokeWidthDp = if (state.topButtonRedPinned) 2f else 0f,
            )
        }
        if (bottomFlashJob?.isActive != true) {
          bottomButton?.background =
            buildButtonDrawable(
              fillColor = if (state.bottomButtonRedPinned) COLOR_RED_PINNED else COLOR_BOTTOM_BG,
              strokeColor =
                if (state.bottomButtonRedPinned) COLOR_RED_BRIGHT else Color.TRANSPARENT,
              strokeWidthDp = if (state.bottomButtonRedPinned) 2f else 0f,
            )
        }
      }
    }
  }

  private fun initMediaProjection(resultCode: Int, data: Intent) {
    releaseMediaProjection()
    updateScreenMetrics()

    val thread = HandlerThread("LicenseQrCapture").apply { start() }
    captureThread = thread
    captureHandler = Handler(thread.looper)

    val projectionManager =
      getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    val projection = projectionManager.getMediaProjection(resultCode, data) ?: return
    mediaProjection = projection

    projection.registerCallback(
      object : MediaProjection.Callback() {
        override fun onStop() {
          serviceScope.launch {
            releaseMediaProjection()
            showToast("屏幕捕获已停止，如需再次扫码请重新开启浮窗")
          }
        }
      },
      Handler(Looper.getMainLooper()),
    )

    val reader =
      ImageReader.newInstance(
        screenWidth.coerceAtLeast(360),
        screenHeight.coerceAtLeast(640),
        PixelFormat.RGBA_8888,
        2,
      )
    imageReader = reader

    virtualDisplay =
      projection.createVirtualDisplay(
        "LicenseQrScreenCapture",
        screenWidth.coerceAtLeast(360),
        screenHeight.coerceAtLeast(640),
        screenDensity.coerceAtLeast(1),
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
        reader.surface,
        null,
        captureHandler,
      )
  }

  private fun updateScreenMetrics() {
    val wm = windowManager ?: return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val bounds = wm.currentWindowMetrics.bounds
      screenWidth = bounds.width()
      screenHeight = bounds.height()
      screenDensity = resources.displayMetrics.densityDpi
    } else {
      val metrics = DisplayMetrics()
      @Suppress("DEPRECATION")
      wm.defaultDisplay.getRealMetrics(metrics)
      screenWidth = metrics.widthPixels
      screenHeight = metrics.heightPixels
      screenDensity = metrics.densityDpi
    }
  }

  private fun showOverlayView() {
    val container =
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(6), dp(8), dp(6), dp(8))
        background =
          GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(28).toFloat()
            setColor(Color.parseColor("#E6101B2D"))
            setStroke(dp(1), Color.parseColor("#44FFFFFF"))
          }
        elevation = dp(10).toFloat()
      }

    val topBtn =
      createCapsuleButton(
        iconRes = R.drawable.ic_overlay_scan,
        label = getString(R.string.overlay_btn_top),
        bgColor = COLOR_TOP_BG,
        contentDesc = getString(R.string.cd_overlay_top),
      )
    val midBtn =
      createCapsuleButton(
        iconRes = R.drawable.ic_overlay_home,
        label = getString(R.string.overlay_btn_middle),
        bgColor = COLOR_MID_BG,
        contentDesc = getString(R.string.cd_overlay_middle),
      )
    val botBtn =
      createCapsuleButton(
        iconRes = R.drawable.ic_overlay_compare,
        label = getString(R.string.overlay_btn_bottom),
        bgColor = COLOR_BOTTOM_BG,
        contentDesc = getString(R.string.cd_overlay_bottom),
      )
    val resetBtn =
      createCapsuleButton(
        iconRes = R.drawable.ic_overlay_reset,
        label = getString(R.string.overlay_btn_reset),
        bgColor = COLOR_RESET_BG,
        contentDesc = getString(R.string.cd_overlay_reset),
      )

    val spacer1 = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(1), dp(6)) }
    val spacer2 = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(1), dp(6)) }
    val spacer3 = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(1), dp(6)) }

    container.addView(topBtn)
    container.addView(spacer1)
    container.addView(midBtn)
    container.addView(spacer2)
    container.addView(botBtn)
    container.addView(spacer3)
    container.addView(resetBtn)

    val params =
      WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
          WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
      ).apply {
        gravity = Gravity.TOP or Gravity.END
        x = dp(10)
        y = dp(220)
      }

    attachDraggableTouchListener(container, topBtn) { onTopButtonClick() }
    attachDraggableTouchListener(container, midBtn) { onMiddleButtonClick() }
    attachDraggableTouchListener(container, botBtn) { onBottomButtonClick() }
    attachDraggableTouchListener(container, resetBtn) { onResetButtonClick() }

    overlayRoot = container
    topButton = topBtn
    middleButton = midBtn
    bottomButton = botBtn
    layoutParams = params

    runCatching { windowManager?.addView(container, params) }
      .onFailure {
        showToast("浮窗创建失败，请检查悬浮窗权限")
        stopSelf()
      }
  }

  private fun createCapsuleButton(
    iconRes: Int,
    label: String,
    bgColor: Int,
    contentDesc: String,
  ): LinearLayout {
    return LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER
      layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
      background = buildButtonDrawable(bgColor, Color.TRANSPARENT, 0f)
      contentDescription = contentDesc
      isClickable = true
      isFocusable = false

      val icon =
        ImageView(this@FloatingOverlayService).apply {
          setImageResource(iconRes)
          layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
          importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
      val text =
        TextView(this@FloatingOverlayService).apply {
          this.text = label
          setTextColor(Color.WHITE)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
          gravity = Gravity.CENTER
          importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
      addView(icon)
      addView(text)
    }
  }

  private fun buildButtonDrawable(
    fillColor: Int,
    strokeColor: Int,
    strokeWidthDp: Float,
  ): GradientDrawable =
    GradientDrawable().apply {
      shape = GradientDrawable.OVAL
      setColor(fillColor)
      if (strokeWidthDp > 0f) {
        setStroke(dp(strokeWidthDp.toInt().coerceAtLeast(1)), strokeColor)
      }
    }

  private fun attachDraggableTouchListener(
    root: View,
    target: View,
    onClick: () -> Unit,
  ) {
    val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
    var downX = 0f
    var downY = 0f
    var startParamX = 0
    var startParamY = 0
    var dragging = false

    target.setOnTouchListener { view, event ->
      val params = layoutParams ?: return@setOnTouchListener false
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          downX = event.rawX
          downY = event.rawY
          startParamX = params.x
          startParamY = params.y
          dragging = false
          view.alpha = 0.82f
          true
        }
        MotionEvent.ACTION_MOVE -> {
          val dx = event.rawX - downX
          val dy = event.rawY - downY
          if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
            dragging = true
          }
          if (dragging) {
            // Gravity is END|TOP so moving finger right decreases x offset
            params.x = (startParamX - dx.toInt()).coerceAtLeast(0)
            params.y = (startParamY + dy.toInt()).coerceAtLeast(dp(24))
            runCatching { windowManager?.updateViewLayout(root, params) }
          }
          true
        }
        MotionEvent.ACTION_UP -> {
          view.alpha = 1f
          if (!dragging) {
            view.performClick()
            onClick()
          }
          true
        }
        MotionEvent.ACTION_CANCEL -> {
          view.alpha = 1f
          true
        }
        else -> false
      }
    }
  }

  private fun onTopButtonClick() {
    if (isScanning) return
    val reader = imageReader
    if (mediaProjection == null || reader == null) {
      showToast("屏幕捕获未就绪，请回到软件重新开启浮窗")
      onMiddleButtonClick()
      return
    }

    isScanning = true
    LicenseExtractionHub.setOverlayStatus("正在截取屏幕并识别二维码…")
    serviceScope.launch {
      try {
        // Hide overlay briefly so it never occludes a QR code near the screen edge
        overlayRoot?.visibility = View.INVISIBLE
        delay(120)
        val bitmap = withContext(Dispatchers.IO) { captureLatestBitmap(reader) }
        overlayRoot?.visibility = View.VISIBLE

        if (bitmap == null) {
          showToast("屏幕截取失败，请重试")
          return@launch
        }

        val qrContent =
          try {
            qrCodeScanner.scanBitmap(bitmap)
          } finally {
            bitmap.recycle()
          }

        if (qrContent.isNullOrBlank()) {
          showToast("二维码识别失败")
          LicenseExtractionHub.setOverlayStatus("二维码识别失败")
          return@launch
        }

        val parseResult = extractFromQrPayload(qrContent)
        when (parseResult) {
          is ParseResult.Success -> {
            val fields = parseResult.fields
            val isExpired = fields.checkExpiryStatus() is ExpiryCheckStatus.Expired
            LicenseExtractionHub.recordTopExtraction(
              fields = fields,
              rawQr = parseResult.rawContent,
              sourceType = parseResult.sourceType,
              isExpired = isExpired,
            )
            val copyPairs =
              fields.orderedItems().filter { !it.isBlank }.map { it.label to it.value }
            if (isExpired) {
              showToast("有效日期已过期！正在复制 ${copyPairs.size} 项字段")
            } else if (copyPairs.isNotEmpty()) {
              showToast("已提取，正在自动复制 ${copyPairs.size} 项字段")
            } else {
              showToast("已提取有效日期（未过期，无需复制）")
            }
            if (copyPairs.isNotEmpty()) {
              LicenseExtractionHub.copyPairsSequentially(this@FloatingOverlayService, copyPairs)
              showToast("已完成 ${copyPairs.size} 项字段自动复制")
            }
            LicenseExtractionHub.setOverlayStatus(
              if (isExpired) "上按钮：有效日期已过期" else "上按钮：已完成提取复制"
            )
          }
          is ParseResult.FetchError -> {
            showToast("网页提取失败：${parseResult.message}")
            LicenseExtractionHub.setOverlayStatus("网页提取失败：${parseResult.message}")
          }
          is ParseResult.EmptyFields -> {
            showToast("已识别二维码，但未提取到目标字段")
            LicenseExtractionHub.setOverlayStatus("未提取到目标字段")
          }
        }
      } finally {
        overlayRoot?.visibility = View.VISIBLE
        isScanning = false
      }
    }
  }

  private suspend fun extractFromQrPayload(qrContent: String): ParseResult {
    return if (fieldParser.isHttpUrl(qrContent)) {
      val queryFields = fieldParser.extractFromUrlQuery(qrContent)
      when (val webResult = webPageExtractor.extractFromUrl(this, qrContent)) {
        is WebExtractResult.Extracted -> {
          val merged = webResult.fields.mergeMissingFrom(queryFields)
          if (merged.hasAnyData) {
            ParseResult.Success(
              fields = merged,
              sourceType = "浮窗网页提取",
              rawContent = qrContent,
            )
          } else {
            fieldParser.parseQrContent(qrContent)
          }
        }
        is WebExtractResult.Failed -> {
          val fallback = fieldParser.parseQrContent(qrContent)
          if (fallback is ParseResult.Success) {
            fallback
          } else {
            ParseResult.FetchError(webResult.message, qrContent)
          }
        }
      }
    } else {
      fieldParser.parseQrContent(qrContent)
    }
  }

  private fun captureLatestBitmap(reader: ImageReader): Bitmap? {
    var image: Image? = null
    for (attempt in 0 until 8) {
      val latest = runCatching { reader.acquireLatestImage() }.getOrNull()
      if (latest != null) {
        image = latest
        break
      }
      Thread.sleep(60)
    }
    val captured = image ?: return null
    return try {
      val plane = captured.planes[0]
      val buffer = plane.buffer
      val pixelStride = plane.pixelStride
      val rowStride = plane.rowStride
      val rowPadding = rowStride - pixelStride * captured.width
      val bitmap =
        Bitmap.createBitmap(
          captured.width + rowPadding / pixelStride,
          captured.height,
          Bitmap.Config.ARGB_8888,
        )
      bitmap.copyPixelsFromBuffer(buffer)
      if (bitmap.width != captured.width) {
        Bitmap.createBitmap(bitmap, 0, 0, captured.width, captured.height).also {
          bitmap.recycle()
        }
      } else {
        bitmap
      }
    } catch (_: Exception) {
      null
    } finally {
      captured.close()
    }
  }

  private fun onMiddleButtonClick() {
    val intent =
      Intent(this, MainActivity::class.java).apply {
        flags =
          Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
      }
    startActivity(intent)
  }

  private fun onBottomButtonClick() {
    if (isComparing) return

    val service = ScreenTextAccessibilityService.getInstance()
    if (service == null) {
      showToast("请先开启“证照扫码”无障碍服务以读取当前屏幕界面")
      val settingsIntent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
      runCatching { startActivity(settingsIntent) }
      return
    }

    val topFields = LicenseExtractionHub.state.value.lastTopFields?.takeIf { it.hasAnyData }
    val shouldCompare = topFields != null

    isComparing = true
    LicenseExtractionHub.setOverlayStatus(
      if (shouldCompare) "正在读取当前屏幕界面文字并核验…"
      else "正在读取当前屏幕界面文字并提取复制…"
    )
    serviceScope.launch {
      try {
        val output = service.extractCurrentScreenFields()
        if (!output.hasWindow) {
          showToast("未检测到可读取的外部界面")
          LicenseExtractionHub.setOverlayStatus("未检测到可读取的外部界面")
          return@launch
        }

        val bottomFields = output.fields
        if (!bottomFields.hasAnyData) {
          val msg =
            when {
              output.rawLineCount == 0 && output.windowPackage == "com.tencent.mm" ->
                "未从微信读取到文字节点（该小程序可能未向系统开放无障碍文字树），建议复制内容后用“网页/文本对比”"
              output.rawLineCount == 0 ->
                "当前界面未开放任何可读取文字节点（${output.windowPackage.ifBlank { "未知应用" }}）"
              else ->
                "已读到 ${output.rawLineCount} 条文字，但未匹配到证照字段"
            }
          val statusMsg =
            if (output.rawLineCount > 0 && output.samplePreview.isNotBlank()) {
              "$msg · 预览：${output.samplePreview}"
            } else {
              msg
            }
          showToast(msg)
          LicenseExtractionHub.setOverlayStatus(statusMsg)
          return@launch
        }

        val sourceDesc =
          if (output.scrollSteps > 0) "屏幕界面节点（含下拉 ${output.scrollSteps} 屏）"
          else "屏幕界面节点"

        if (!shouldCompare) {
          val isExpired = bottomFields.checkExpiryStatus() is ExpiryCheckStatus.Expired
          LicenseExtractionHub.recordBottomDirectExtraction(
            fields = bottomFields,
            sourceType = sourceDesc,
            isExpired = isExpired,
          )
          val copyPairs =
            bottomFields.orderedItems().filter { !it.isBlank }.map { it.label to it.value }
          if (isExpired) {
            showToast("有效日期已过期！正在复制 ${copyPairs.size} 项字段")
          } else if (copyPairs.isNotEmpty()) {
            showToast("已提取，正在自动复制 ${copyPairs.size} 项字段")
          } else {
            showToast("已提取有效日期（未过期，无需复制）")
          }
          if (copyPairs.isNotEmpty()) {
            LicenseExtractionHub.copyPairsSequentially(this@FloatingOverlayService, copyPairs)
            showToast("已完成 ${copyPairs.size} 项字段自动复制")
          }
          LicenseExtractionHub.setOverlayStatus(
            if (isExpired) "下按钮直接提取：有效日期已过期" else "下按钮直接提取：已完成复制"
          )
          return@launch
        }

        val comparison = LicenseFieldComparator.compare(topFields, bottomFields, sourceDesc)
        LicenseExtractionHub.recordComparison(comparison)

        if (comparison.isConsistent) {
          showToast("核验一致，未执行复制")
          LicenseExtractionHub.setOverlayStatus("下按钮：核验一致")
        } else {
          val copyPairs = comparison.copyableDiffs.map { it.label to it.bottomValue }
          if (copyPairs.isNotEmpty()) {
            showToast("发现 ${comparison.diffs.size} 项不一致，正在复制不同项")
            LicenseExtractionHub.copyPairsSequentially(this@FloatingOverlayService, copyPairs)
            showToast("已将 ${copyPairs.size} 项不同字段复制到剪贴板")
          } else {
            showToast("发现有效日期不一致（仅核验不复制）")
          }
          LicenseExtractionHub.setOverlayStatus("下按钮：发现 ${comparison.diffs.size} 项不一致")
        }
      } catch (e: Exception) {
        showToast("读取当前界面失败，请重试")
        LicenseExtractionHub.setOverlayStatus("下按钮读取失败：${e.message ?: "未知错误"}")
      } finally {
        isComparing = false
      }
    }
  }

  private fun onResetButtonClick() {
    topFlashJob?.cancel()
    bottomFlashJob?.cancel()
    topButton?.background = buildButtonDrawable(COLOR_TOP_BG, Color.TRANSPARENT, 0f)
    bottomButton?.background = buildButtonDrawable(COLOR_BOTTOM_BG, Color.TRANSPARENT, 0f)
    LicenseExtractionHub.resetVerificationState()
    showToast("已清除上下按钮状态")
  }

  private fun flashButtonRed(button: LinearLayout?, isTop: Boolean) {
    val target = button ?: return
    val currentJob = if (isTop) topFlashJob else bottomFlashJob
    currentJob?.cancel()

    val baseFill = if (isTop) COLOR_TOP_BG else COLOR_BOTTOM_BG
    val job =
      serviceScope.launch {
        repeat(4) {
          target.background = buildButtonDrawable(COLOR_RED_BRIGHT, Color.WHITE, 2f)
          delay(200)
          target.background = buildButtonDrawable(baseFill, COLOR_RED_BRIGHT, 2f)
          delay(180)
        }
        val state = LicenseExtractionHub.state.value
        val pinned = if (isTop) state.topButtonRedPinned else state.bottomButtonRedPinned
        target.background =
          buildButtonDrawable(
            fillColor = if (pinned) COLOR_RED_PINNED else baseFill,
            strokeColor = if (pinned) COLOR_RED_BRIGHT else Color.TRANSPARENT,
            strokeWidthDp = if (pinned) 2f else 0f,
          )
      }

    if (isTop) topFlashJob = job else bottomFlashJob = job
  }

  private fun showToast(message: String) {
    Handler(Looper.getMainLooper()).post {
      Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }
  }

  private fun releaseMediaProjection() {
    runCatching { virtualDisplay?.release() }
    virtualDisplay = null
    runCatching { imageReader?.close() }
    imageReader = null
    runCatching { mediaProjection?.stop() }
    mediaProjection = null
    runCatching { captureThread?.quitSafely() }
    captureThread = null
    captureHandler = null
  }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics,
      )
      .toInt()

  override fun onDestroy() {
    super.onDestroy()
    topFlashJob?.cancel()
    bottomFlashJob?.cancel()
    serviceScope.cancel()
    releaseMediaProjection()
    overlayRoot?.let { runCatching { windowManager?.removeView(it) } }
    overlayRoot = null
    qrCodeScanner.close()
    LicenseExtractionHub.setOverlayRunning(false)
  }

  companion object {
    const val ACTION_START = "com.example.overlay.ACTION_START"
    const val ACTION_STOP = "com.example.overlay.ACTION_STOP"
    const val EXTRA_RESULT_CODE = "extra_result_code"
    const val EXTRA_RESULT_DATA = "extra_result_data"

    private const val CHANNEL_ID = "license_qr_overlay_channel"
    private const val NOTIFICATION_ID = 10042

    private val COLOR_TOP_BG = Color.parseColor("#0F4C81")
    private val COLOR_MID_BG = Color.parseColor("#2E3A4E")
    private val COLOR_BOTTOM_BG = Color.parseColor("#00796B")
    private val COLOR_RESET_BG = Color.parseColor("#455A64")
    private val COLOR_RED_BRIGHT = Color.parseColor("#FF1744")
    private val COLOR_RED_PINNED = Color.parseColor("#C62828")

    fun start(context: Context, resultCode: Int, data: Intent) {
      val intent =
        Intent(context, FloatingOverlayService::class.java).apply {
          action = ACTION_START
          putExtra(EXTRA_RESULT_CODE, resultCode)
          putExtra(EXTRA_RESULT_DATA, data)
        }
      ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, FloatingOverlayService::class.java))
    }
  }
}
