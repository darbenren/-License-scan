package com.example.overlay

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.example.MainActivity
import com.example.data.HeadlessWebPageExtractor
import com.example.data.LicenseExtractionHub
import com.example.data.LicenseFieldParser
import com.example.data.WebExtractResult
import com.example.model.LicenseFieldComparator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Tiny translucent Activity triggered by the floating overlay's bottom button (下).
 *
 * On Android 10+, only a focused Activity can read the system clipboard. This helper checks
 * whether the clipboard contains an external webpage URL or structured license text (ignoring
 * fields auto-copied by this app), extracts full DOM/dropdown fields without OCR or
 * AccessibilityService, compares them against the top button result, copies differing copyable
 * fields once, and triggers a red flash on mismatch. Otherwise it opens MainActivity's in-app
 * webpage/text comparison sheet.
 */
class ClipboardCompareActivity : Activity() {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val fieldParser = LicenseFieldParser()
  private val webPageExtractor = HeadlessWebPageExtractor(fieldParser)
  private var hasStartedCheck = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (!hasFocus || hasStartedCheck) return
    hasStartedCheck = true
    handleClipboardCompare()
  }

  private fun handleClipboardCompare() {
    val topFields = LicenseExtractionHub.state.value.lastTopFields
    if (topFields == null || !topFields.hasAnyData) {
      Toast.makeText(this, "请先点击上按钮扫码提取基准内容", Toast.LENGTH_SHORT).show()
      finishNoAnim()
      return
    }

    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = clipboard.primaryClip
    val rawText =
      if (clip != null && clip.itemCount > 0 && !LicenseExtractionHub.isAppOwnClip(clip)) {
        clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()
      } else {
        ""
      }

    if (rawText.isEmpty()) {
      openInAppCompareSheet("请粘贴/分享要对比的网页链接或文本，或直接在内置浏览器中打开核验")
      finishNoAnim()
      return
    }

    scope.launch {
      try {
        val (bottomFields, sourceLabel) =
          if (fieldParser.isHttpUrl(rawText)) {
            when (val extracted = webPageExtractor.extractFromUrl(this@ClipboardCompareActivity, rawText)) {
              is WebExtractResult.Extracted -> {
                val merged = extracted.fields.mergeMissingFrom(fieldParser.extractFromUrlQuery(rawText))
                merged to "剪贴板网页DOM"
              }
              is WebExtractResult.Failed -> {
                fieldParser.extractFromUrlQuery(rawText) to "链接参数"
              }
            }
          } else {
            fieldParser.extractFromPlainText(rawText)
              .mergeMissingFrom(fieldParser.extractFromResponseBody(rawText)) to "剪贴板文本"
          }

        if (!bottomFields.hasAnyData) {
          openInAppCompareSheet("未从当前剪贴板提取到证照字段，请在内置核验页粘贴或打开网页对比")
          return@launch
        }

        val comparison = LicenseFieldComparator.compare(topFields, bottomFields, sourceLabel)
        LicenseExtractionHub.recordComparison(comparison)

        if (comparison.isConsistent) {
          Toast.makeText(this@ClipboardCompareActivity, "核验一致，未执行复制", Toast.LENGTH_SHORT).show()
        } else {
          val copyPairs = comparison.copyableDiffs.map { it.label to it.bottomValue }
          if (copyPairs.isNotEmpty()) {
            Toast.makeText(
              this@ClipboardCompareActivity,
              "发现 ${comparison.diffs.size} 项不一致，已复制不同项",
              Toast.LENGTH_SHORT,
            ).show()
            LicenseExtractionHub.copyPairsSequentially(this@ClipboardCompareActivity, copyPairs)
          } else {
            Toast.makeText(
              this@ClipboardCompareActivity,
              "发现有效日期不一致（仅核验不复制）",
              Toast.LENGTH_SHORT,
            ).show()
          }
        }
      } finally {
        finishNoAnim()
      }
    }
  }

  private fun openInAppCompareSheet(hintToast: String) {
    Toast.makeText(this, hintToast, Toast.LENGTH_SHORT).show()
    LicenseExtractionHub.requestOpenCompareSheet()
    val intent =
      Intent(this, MainActivity::class.java).apply {
        flags =
          Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
      }
    startActivity(intent)
  }

  private fun finishNoAnim() {
    finish()
    @Suppress("DEPRECATION")
    overridePendingTransition(0, 0)
  }

  override fun onDestroy() {
    super.onDestroy()
    scope.cancel()
  }
}
