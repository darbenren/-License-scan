package com.example.overlay

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.data.LicenseExtractionHub
import com.example.data.LicenseFieldParser
import com.example.model.LicenseFields
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Directly reads the UI node tree (including deeply nested WeChat Mini Program WebView nodes,
 * dropdowns, and scrollable content) of the currently opened external app screen when the user
 * taps the floating overlay's bottom button (下), with no OCR required.
 */
class ScreenTextAccessibilityService : AccessibilityService() {

  private val fieldParser = LicenseFieldParser()

  override fun onServiceConnected() {
    super.onServiceConnected()
    instanceRef = WeakReference(this)
    LicenseExtractionHub.setAccessibilityEnabled(true)
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    // On-demand only: screen text is read exclusively when the user taps the bottom overlay button.
  }

  override fun onInterrupt() {
    // No ongoing speech or gesture feedback to interrupt.
  }

  override fun onUnbind(intent: android.content.Intent?): Boolean {
    instanceRef = null
    LicenseExtractionHub.setAccessibilityEnabled(false)
    return super.onUnbind(intent)
  }

  override fun onDestroy() {
    instanceRef = null
    LicenseExtractionHub.setAccessibilityEnabled(false)
    super.onDestroy()
  }

  /**
   * Takes a single on-demand screenshot on Android 11+ (API 30+) with ZERO continuous mirroring
   * or MediaProjection consent popup. Used when tapping the floating overlay top button (扫).
   */
  suspend fun captureOneShotBitmap(): OneShotShotResult {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
      return OneShotShotResult.Error("Android 10 暂不支持单次无障碍截屏，请长按上按钮开启摄像头扫码")
    }
    return suspendCancellableCoroutine { continuation ->
      try {
        takeScreenshot(
          Display.DEFAULT_DISPLAY,
          mainExecutor,
          object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
              val hwBuffer = screenshot.hardwareBuffer
              val softwareBitmap =
                try {
                  val wrapped = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                  val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                  wrapped?.recycle()
                  copy
                } catch (_: Exception) {
                  null
                } finally {
                  runCatching { hwBuffer.close() }
                }

              if (continuation.isActive) {
                if (softwareBitmap != null) {
                  continuation.resume(OneShotShotResult.Success(softwareBitmap))
                } else {
                  continuation.resume(OneShotShotResult.Error("画面读取失败，请重试"))
                }
              } else {
                softwareBitmap?.recycle()
              }
            }

            override fun onFailure(errorCode: Int) {
              val message =
                when (errorCode) {
                  ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "点击过快，请稍候再试"
                  ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "无障碍截屏未授权，请重新开启服务"
                  ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "当前屏幕不可截取"
                  else -> "单次截屏失败（代码 $errorCode）"
                }
              if (continuation.isActive) {
                continuation.resume(OneShotShotResult.Error(message))
              }
            }
          },
        )
      } catch (e: Exception) {
        if (continuation.isActive) {
          continuation.resume(OneShotShotResult.Error(e.message ?: "单次截屏异常"))
        }
      }
    }
  }

  sealed interface OneShotShotResult {
    data class Success(val bitmap: Bitmap) : OneShotShotResult

    data class Error(val message: String) : OneShotShotResult
  }

  /**
   * Extracts license fields and expiryDate from the currently active external window(s),
   * supporting deeply nested Mini Program DOMs (depth up to 180) and fast incremental scrolling.
   */
  suspend fun extractCurrentScreenFields(): ScreenExtractOutput {
    val initialRoots = findExternalWindowRoots()
    if (initialRoots.isEmpty()) {
      return ScreenExtractOutput(
        fields = LicenseFields(),
        scrollSteps = 0,
        hasWindow = false,
        rawLineCount = 0,
        windowPackage = "",
        samplePreview = "",
      )
    }

    val primaryPkg = initialRoots.firstNotNullOfOrNull { it.packageName?.toString() }.orEmpty()
    val accumulatedLines = mutableListOf<String>()
    val uniqueLines = LinkedHashSet<String>()
    val seenPairs = LinkedHashSet<Pair<String, String>>()

    fun collectSnapshot(): LicenseFields {
      val roots = findExternalWindowRoots().ifEmpty { initialRoots }
      val visitedCounter = IntArray(1)
      val snapshotLines = mutableListOf<String>()
      val snapshotPairs = LinkedHashSet<Pair<String, String>>()
      for (root in roots) {
        runCatching { root.refresh() }
        collectNodeTree(root, snapshotLines, snapshotPairs, depth = 0, visitedCounter = visitedCounter)
      }
      mergeOverlappingLines(accumulatedLines, snapshotLines)
      uniqueLines.addAll(snapshotLines)
      seenPairs.addAll(snapshotPairs)

      val snapshotFields =
        fieldParser.extractFromLinesAndPairs(
          lines = snapshotLines,
          pairs = snapshotPairs.toList(),
        )
      val combinedFields =
        fieldParser.extractFromLinesAndPairs(
          lines = accumulatedLines,
          pairs = seenPairs.toList(),
        )
      return snapshotFields.mergeMissingFrom(combinedFields)
    }

    var fields = collectSnapshot()
    var lastUniqueCount = uniqueLines.size
    var scrollCount = 0

    // Scroll only if some fields are still missing and we actually found a scrollable container
    if (!fields.isAllExtracted || fields.expiryDate.isBlank() || fields.certificateStatus.isBlank()) {
      for (step in 0 until MAX_SCROLL_STEPS) {
        val freshRoots = findExternalWindowRoots()
        val scrollable =
          freshRoots.firstNotNullOfOrNull { findPrimaryScrollableNode(it) } ?: break
        val scrolled = scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        if (!scrolled) break

        scrollCount++
        delay(SCROLL_SETTLE_MS)
        val updated = collectSnapshot()
        fields = fields.mergeMissingFrom(updated)

        if (fields.isAllExtracted &&
          fields.expiryDate.isNotBlank() &&
          fields.certificateStatus.isNotBlank()
        ) {
          break
        }
        if (uniqueLines.size == lastUniqueCount) {
          break
        }
        lastUniqueCount = uniqueLines.size
      }
    }

    val preview =
      uniqueLines
        .take(12)
        .joinToString(" / ")
        .take(120)

    return ScreenExtractOutput(
      fields = fields,
      scrollSteps = scrollCount,
      hasWindow = true,
      rawLineCount = uniqueLines.size,
      windowPackage = primaryPkg,
      samplePreview = preview,
    )
  }

  private fun mergeOverlappingLines(
    accumulated: MutableList<String>,
    snapshot: List<String>,
  ) {
    if (snapshot.isEmpty()) return
    if (accumulated.isEmpty()) {
      accumulated.addAll(snapshot)
      return
    }
    if (accumulated == snapshot) return

    val maxOverlap = minOf(accumulated.size, snapshot.size)
    var overlap = 0
    for (len in maxOverlap downTo 1) {
      var matches = true
      for (i in 0 until len) {
        if (accumulated[accumulated.size - len + i] != snapshot[i]) {
          matches = false
          break
        }
      }
      if (matches) {
        overlap = len
        break
      }
    }
    if (overlap > 0) {
      for (i in overlap until snapshot.size) {
        accumulated.add(snapshot[i])
      }
      return
    }

    val headerProbeLimit = minOf(12, snapshot.size)
    var bestMatchStart = -1
    var bestMatchLen = 0
    val tailStart = (accumulated.size - 80).coerceAtLeast(0)
    for (snapStart in 0 until headerProbeLimit) {
      for (accIdx in tailStart until accumulated.size) {
        var len = 0
        while (accIdx + len < accumulated.size &&
          snapStart + len < snapshot.size &&
          accumulated[accIdx + len] == snapshot[snapStart + len]
        ) {
          len++
        }
        if (len >= 2 && len > bestMatchLen && accIdx + len >= accumulated.size - 6) {
          bestMatchLen = len
          bestMatchStart = snapStart + len
        }
      }
    }
    if (bestMatchStart in 0 until snapshot.size) {
      for (i in bestMatchStart until snapshot.size) {
        accumulated.add(snapshot[i])
      }
      return
    }

    accumulated.addAll(snapshot)
  }

  private fun findExternalWindowRoots(): List<AccessibilityNodeInfo> {
    val ownPkg = packageName
    val candidates = mutableListOf<AccessibilityNodeInfo>()

    // 1. Check rootInActiveWindow first (fastest & usually the Mini Program WebView host)
    val activeRoot = rootInActiveWindow
    if (activeRoot != null && isExternalAppPackage(activeRoot.packageName?.toString(), ownPkg)) {
      candidates.add(activeRoot)
    }

    // 2. Also include other non-system external TYPE_APPLICATION windows (critical for WeChat
    //    Mini Programs running in :appbrand processes or split/popup containers)
    val externalWindows =
      windows
        ?.filter { window ->
          window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
            window.root != null &&
            isExternalAppPackage(window.root?.packageName?.toString(), ownPkg)
        }
        ?.sortedWith(compareByDescending<AccessibilityWindowInfo> { it.isActive }.thenByDescending { it.layer })
        .orEmpty()

    for (window in externalWindows) {
      val root = window.root ?: continue
      if (candidates.none { it.windowId == root.windowId }) {
        candidates.add(root)
      }
    }

    return candidates
  }

  private fun isExternalAppPackage(pkg: String?, ownPkg: String): Boolean {
    if (pkg.isNullOrBlank()) return false
    if (pkg == ownPkg) return false
    if (pkg == "com.android.systemui") return false
    return true
  }

  private fun collectNodeTree(
    node: AccessibilityNodeInfo?,
    lines: MutableList<String>,
    pairs: LinkedHashSet<Pair<String, String>>,
    depth: Int,
    visitedCounter: IntArray,
  ) {
    if (node == null || depth > MAX_TREE_DEPTH || visitedCounter[0] >= MAX_TOTAL_NODES) return
    visitedCounter[0]++

    val nodeText = cleanNodeText(node.text)
    val contentDesc = cleanNodeText(node.contentDescription)
    val stateDesc =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        cleanNodeText(node.stateDescription)
      } else {
        ""
      }

    // Keep text and distinct contentDescription (some Mini Program nodes put value in desc)
    if (nodeText.isNotEmpty()) {
      lines.add(nodeText)
    }
    if (contentDesc.isNotEmpty() && contentDesc != nodeText) {
      lines.add(contentDesc)
    }
    if (nodeText.isEmpty() && contentDesc.isEmpty() && stateDesc.isNotEmpty()) {
      lines.add(stateDesc)
    }

    val childCount = node.childCount
    // Inspect adjacent child columns for key/value rows (including rows with trailing "复制" icon)
    if (childCount in 2..4) {
      val childTexts =
        (0 until childCount)
          .map { extractFirstMeaningfulText(node.getChild(it)) }
          .filter { it.isNotEmpty() && !isUiActionNoise(it) }
      if (childTexts.size == 2 && childTexts[0].length <= 24) {
        pairs.add(childTexts[0] to childTexts[1])
      }
    } else if (childCount >= 4 && childCount % 2 == 0) {
      for (i in 0 until childCount step 2) {
        val leftText = extractFirstMeaningfulText(node.getChild(i))
        val rightText = extractFirstMeaningfulText(node.getChild(i + 1))
        if (leftText.isNotEmpty() &&
          rightText.isNotEmpty() &&
          leftText.length <= 24 &&
          !isUiActionNoise(leftText) &&
          !isUiActionNoise(rightText)
        ) {
          pairs.add(leftText to rightText)
        }
      }
    }

    for (i in 0 until childCount) {
      if (visitedCounter[0] >= MAX_TOTAL_NODES) break
      val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
      collectNodeTree(child, lines, pairs, depth + 1, visitedCounter)
    }
  }

  private fun extractFirstMeaningfulText(node: AccessibilityNodeInfo?, depth: Int = 0): String {
    if (node == null || depth > 6) return ""
    val direct = cleanNodeText(node.text).ifEmpty { cleanNodeText(node.contentDescription) }
    if (direct.isNotEmpty()) return direct
    val limit = node.childCount.coerceAtMost(4)
    for (i in 0 until limit) {
      val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
      val nested = extractFirstMeaningfulText(child, depth + 1)
      if (nested.isNotEmpty()) return nested
    }
    return ""
  }

  private fun findPrimaryScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    var best: AccessibilityNodeInfo? = null
    val queue = ArrayDeque<AccessibilityNodeInfo>()
    queue.add(root)
    var visited = 0
    while (queue.isNotEmpty() && visited < MAX_SCROLL_SEARCH_NODES) {
      val current = queue.removeFirst()
      visited++
      val className = current.className?.toString().orEmpty()
      val canScrollForward =
        current.isScrollable ||
          current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
      if (canScrollForward) {
        if (className.contains("WebView", ignoreCase = true) ||
          className.contains("X5", ignoreCase = true) ||
          className.contains("ScrollView", ignoreCase = true) ||
          className.contains("RecyclerView", ignoreCase = true) ||
          className.contains("ListView", ignoreCase = true)
        ) {
          return current
        }
        if (best == null) best = current
      }
      val count = current.childCount
      for (i in 0 until count) {
        runCatching { current.getChild(i) }.getOrNull()?.let(queue::addLast)
      }
    }
    return best
  }

  private fun isUiActionNoise(text: String): Boolean {
    val compact = text.replace(Regex("""\s+"""), "")
    return compact in ACTION_NOISE_TOKENS
  }

  private fun cleanNodeText(raw: CharSequence?): String {
    if (raw == null) return ""
    return raw
      .toString()
      .replace("\u200B", "")
      .replace("\uFEFF", "")
      .replace('\u00A0', ' ')
      .trim()
  }

  data class ScreenExtractOutput(
    val fields: LicenseFields,
    val scrollSteps: Int,
    val hasWindow: Boolean,
    val rawLineCount: Int,
    val windowPackage: String,
    val samplePreview: String,
  )

  companion object {
    // WeChat Mini Programs (X5/Chromium) commonly nest 60-120+ wrapper Views
    private const val MAX_TREE_DEPTH = 180
    private const val MAX_TOTAL_NODES = 6_000
    private const val MAX_SCROLL_STEPS = 8
    private const val MAX_SCROLL_SEARCH_NODES = 2_500
    private const val SCROLL_SETTLE_MS = 220L

    private val ACTION_NOISE_TOKENS =
      setOf(
        "复制",
        "复制代码",
        "复制地址",
        "点击复制",
        "已复制",
        "查看",
        "展开",
        "收起",
        "详情",
        "更多",
        "附近",
        "地图",
        "导航",
        "纠错",
        "对比",
        "收藏",
        ">",
        ">>",
        "›",
      )

    @Volatile
    private var instanceRef: WeakReference<ScreenTextAccessibilityService>? = null

    fun getInstance(): ScreenTextAccessibilityService? = instanceRef?.get()

    fun isServiceEnabled(context: Context): Boolean {
      if (getInstance() != null) return true
      val expected = ComponentName(context, ScreenTextAccessibilityService::class.java)
      val enabledServices =
        Settings.Secure.getString(
          context.contentResolver,
          Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
      val splitter = TextUtils.SimpleStringSplitter(':')
      splitter.setString(enabledServices)
      while (splitter.hasNext()) {
        val component = ComponentName.unflattenFromString(splitter.next())
        if (component == expected) {
          return true
        }
      }
      return false
    }
  }
}
