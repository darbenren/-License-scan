package com.example.overlay

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.data.LicenseExtractionHub
import com.example.data.LicenseFieldParser
import com.example.model.LicenseFields
import java.lang.ref.WeakReference
import kotlinx.coroutines.delay

/**
 * Directly reads the UI node tree (including WebView DOM nodes, dropdowns, and scrollable content)
 * of the currently opened external app screen when the user taps the floating overlay's bottom
 * button (下), with no OCR required.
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
   * Extracts license fields and expiryDate from the currently active external window (including
   * off-screen WebView nodes exposed in the accessibility tree and optional fast scroll passes
   * if fields are still missing).
   */
  suspend fun extractCurrentScreenFields(): ScreenExtractOutput {
    val targetRoot = findExternalWindowRoot()
      ?: return ScreenExtractOutput(LicenseFields(), 0, hasWindow = false)

    val seenLines = LinkedHashSet<String>()
    val seenPairs = LinkedHashSet<Pair<String, String>>()

    fun collectSnapshot(): LicenseFields {
      val root = findExternalWindowRoot() ?: targetRoot
      collectNodeTree(root, seenLines, seenPairs, depth = 0)
      return fieldParser.extractFromLinesAndPairs(
        lines = seenLines.toList(),
        pairs = seenPairs.toList(),
      )
    }

    var fields = collectSnapshot()
    var lastLineCount = seenLines.size
    var scrollCount = 0

    // If all 5 copyable fields + expiryDate are already present (common when WebView exposes full
    // DOM nodes directly), return immediately without scrolling.
    if (!fields.isAllExtracted || fields.expiryDate.isBlank()) {
      for (step in 0 until MAX_SCROLL_STEPS) {
        val freshRoot = findExternalWindowRoot() ?: break
        val scrollable = findPrimaryScrollableNode(freshRoot) ?: break
        val scrolled = scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        if (!scrolled) break

        scrollCount++
        delay(SCROLL_SETTLE_MS)
        val updated = collectSnapshot()
        if (updated.extractedCount > fields.extractedCount ||
          (fields.expiryDate.isBlank() && updated.expiryDate.isNotBlank())
        ) {
          fields = updated
        }

        // Stop as soon as all target fields and expiryDate are extracted
        if (fields.isAllExtracted && fields.expiryDate.isNotBlank()) {
          break
        }
        // Stop when scrolling produced no new text (reached bottom of page)
        if (seenLines.size == lastLineCount) {
          break
        }
        lastLineCount = seenLines.size
      }
    }

    return ScreenExtractOutput(
      fields = fields,
      scrollSteps = scrollCount,
      hasWindow = true,
    )
  }

  private fun findExternalWindowRoot(): AccessibilityNodeInfo? {
    val ownPkg = packageName
    val activeRoot = rootInActiveWindow
    if (activeRoot != null && activeRoot.packageName?.toString() != ownPkg) {
      return activeRoot
    }

    // Fallback: inspect interactive windows list and pick the topmost non-system, non-self app window
    val appWindow =
      windows
        ?.sortedByDescending { it.layer }
        ?.firstOrNull { window ->
          val root = window.root ?: return@firstOrNull false
          val pkg = root.packageName?.toString().orEmpty()
          window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
            pkg.isNotEmpty() &&
            pkg != ownPkg
        }
    return appWindow?.root
  }

  private fun collectNodeTree(
    node: AccessibilityNodeInfo?,
    lines: LinkedHashSet<String>,
    pairs: LinkedHashSet<Pair<String, String>>,
    depth: Int,
  ) {
    if (node == null || depth > MAX_TREE_DEPTH) return

    val nodeText = cleanNodeText(node.text)
    val contentDesc = cleanNodeText(node.contentDescription)

    if (nodeText.isNotEmpty()) {
      lines.add(nodeText)
    } else if (contentDesc.isNotEmpty()) {
      lines.add(contentDesc)
    }

    // Also inspect sibling key/value layout rows (e.g. LinearLayout/TableRow with 2 text columns)
    val childCount = node.childCount
    if (childCount == 2) {
      val left = node.getChild(0)
      val right = node.getChild(1)
      val leftText = extractFirstMeaningfulText(left)
      val rightText = extractFirstMeaningfulText(right)
      if (leftText.isNotEmpty() && rightText.isNotEmpty() && leftText.length <= 24) {
        pairs.add(leftText to rightText)
      }
    } else if (childCount >= 4 && childCount % 2 == 0) {
      for (i in 0 until childCount step 2) {
        val leftText = extractFirstMeaningfulText(node.getChild(i))
        val rightText = extractFirstMeaningfulText(node.getChild(i + 1))
        if (leftText.isNotEmpty() && rightText.isNotEmpty() && leftText.length <= 24) {
          pairs.add(leftText to rightText)
        }
      }
    }

    for (i in 0 until childCount) {
      val child = node.getChild(i) ?: continue
      collectNodeTree(child, lines, pairs, depth + 1)
    }
  }

  private fun extractFirstMeaningfulText(node: AccessibilityNodeInfo?): String {
    if (node == null) return ""
    val direct = cleanNodeText(node.text).ifEmpty { cleanNodeText(node.contentDescription) }
    if (direct.isNotEmpty()) return direct
    for (i in 0 until node.childCount.coerceAtMost(4)) {
      val nested = extractFirstMeaningfulText(node.getChild(i))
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
        // Strongly prefer WebView / ScrollView / RecyclerView containers
        if (className.contains("WebView", ignoreCase = true) ||
          className.contains("ScrollView", ignoreCase = true) ||
          className.contains("RecyclerView", ignoreCase = true)
        ) {
          return current
        }
        if (best == null) best = current
      }
      for (i in 0 until current.childCount) {
        current.getChild(i)?.let(queue::addLast)
      }
    }
    return best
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
  )

  companion object {
    private const val MAX_TREE_DEPTH = 48
    private const val MAX_SCROLL_STEPS = 8
    private const val MAX_SCROLL_SEARCH_NODES = 400
    private const val SCROLL_SETTLE_MS = 200L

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
