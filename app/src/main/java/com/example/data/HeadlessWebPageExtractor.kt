package com.example.data

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.model.LicenseFields
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

sealed interface WebExtractResult {
  data class Extracted(
    val fields: LicenseFields,
    val pageText: String,
    val finalUrl: String,
  ) : WebExtractResult

  data class Failed(
    val message: String,
  ) : WebExtractResult
}

/**
 * Loads an HTTP/HTTPS license webpage invisibly in the background using an off-screen WebView,
 * blocks non-text heavy assets for speed, waits for JS/AJAX content to render, and extracts the
 * target fields directly from the rendered DOM/text.
 */
class HeadlessWebPageExtractor(
  private val fieldParser: LicenseFieldParser,
) {

  suspend fun extractFromUrl(
    context: Context,
    url: String,
    timeoutMs: Long = DEFAULT_TIMEOUT_MS,
  ): WebExtractResult {
    val webViewRef = AtomicReference<WebView?>(null)
    val pageFinished = AtomicBoolean(false)
    val pageFinishedAtMs = AtomicReference(0L)
    val mainFrameError = AtomicReference<String?>(null)
    val httpErrorCode = AtomicInteger(0)
    val lastUrl = AtomicReference(url)
    val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    return try {
      withContext(Dispatchers.Main) {
        val webView = createConfiguredWebView(context.applicationContext)
        webViewRef.set(webView)
        webView.webViewClient =
          object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
              view: WebView?,
              request: WebResourceRequest?,
            ): Boolean {
              val targetUri = request?.url ?: return true
              return !isAllowedScheme(targetUri)
            }

            override fun shouldInterceptRequest(
              view: WebView?,
              request: WebResourceRequest?,
            ): WebResourceResponse? {
              val reqUri = request?.url ?: return null
              val path = reqUri.path?.lowercase().orEmpty()
              // Skip heavy images, fonts, and media so license text renders much faster
              if (BLOCKED_EXTENSIONS.any { path.endsWith(it) }) {
                return WebResourceResponse(
                  "text/plain",
                  "UTF-8",
                  ByteArrayInputStream(ByteArray(0)),
                )
              }
              return null
            }

            override fun onPageFinished(view: WebView?, finishedUrl: String?) {
              if (!finishedUrl.isNullOrBlank()) {
                lastUrl.set(finishedUrl)
              }
              pageFinished.set(true)
              if (pageFinishedAtMs.get() == 0L) {
                pageFinishedAtMs.set(System.currentTimeMillis())
              }
              wakeSignal.trySend(Unit)
            }

            override fun onReceivedError(
              view: WebView?,
              request: WebResourceRequest?,
              error: WebResourceError?,
            ) {
              if (request?.isForMainFrame == true) {
                val desc = error?.description?.toString()?.takeIf { it.isNotBlank() } ?: "网页加载失败"
                mainFrameError.set(desc)
                wakeSignal.trySend(Unit)
              }
            }

            override fun onReceivedHttpError(
              view: WebView?,
              request: WebResourceRequest?,
              errorResponse: WebResourceResponse?,
            ) {
              if (request?.isForMainFrame == true) {
                val status = errorResponse?.statusCode ?: 0
                if (status >= 400) {
                  httpErrorCode.set(status)
                  wakeSignal.trySend(Unit)
                }
              }
            }
          }
        webView.loadUrl(url)
      }

      val startTime = System.currentTimeMillis()
      var bestFields = LicenseFields()
      var bestText = ""
      var lastExtractedCount = 0
      var lastChangeAtMs = startTime
      var lastRawSnapshot = ""

      while (System.currentTimeMillis() - startTime < timeoutMs) {
        withTimeoutOrNull(POLL_INTERVAL_MS) { wakeSignal.receive() }

        val elapsed = System.currentTimeMillis() - startTime
        val errorText = mainFrameError.get()
        if (errorText != null && !bestFields.hasAnyField && elapsed >= ERROR_GRACE_MS) {
          return WebExtractResult.Failed(errorText)
        }

        val status = httpErrorCode.get()
        if (status >= 400 && !bestFields.hasAnyField && pageFinished.get()) {
          return WebExtractResult.Failed("HTTP $status")
        }

        val snapshot = withContext(Dispatchers.Main) {
          val wv = webViewRef.get() ?: return@withContext null
          evaluateDomSnapshot(wv)
        }

        if (!snapshot.isNullOrBlank() && snapshot != lastRawSnapshot) {
          lastRawSnapshot = snapshot
          val (fields, text) = fieldParser.extractFromRenderedWebSnapshot(snapshot)
          if (fields.extractedCount > bestFields.extractedCount) {
            bestFields = fields
            bestText = text
            lastExtractedCount = fields.extractedCount
            lastChangeAtMs = System.currentTimeMillis()
          } else if (bestText.isBlank() && text.isNotBlank()) {
            bestText = text
          }

          // All 6 fields extracted -> finish immediately
          if (bestFields.isAllExtracted) {
            return WebExtractResult.Extracted(
              fields = bestFields,
              pageText = bestText,
              finalUrl = lastUrl.get(),
            )
          }
        }

        val now = System.currentTimeMillis()
        val finishedAt = pageFinishedAtMs.get()
        val settledAfterFinish = finishedAt > 0L && (now - finishedAt) >= POST_FINISH_WAIT_MS
        val fieldsStable = lastExtractedCount > 0 && (now - lastChangeAtMs) >= STABILIZE_WAIT_MS

        if (settledAfterFinish && fieldsStable) {
          return WebExtractResult.Extracted(
            fields = bestFields,
            pageText = bestText,
            finalUrl = lastUrl.get(),
          )
        }
      }

      if (bestFields.hasAnyField) {
        WebExtractResult.Extracted(
          fields = bestFields,
          pageText = bestText,
          finalUrl = lastUrl.get(),
        )
      } else {
        val err = mainFrameError.get()
        if (err != null) {
          WebExtractResult.Failed(err)
        } else {
          WebExtractResult.Extracted(
            fields = LicenseFields(),
            pageText = bestText,
            finalUrl = lastUrl.get(),
          )
        }
      }
    } catch (e: Exception) {
      WebExtractResult.Failed(e.message ?: "后台网页解析失败")
    } finally {
      wakeSignal.close()
      withContext(Dispatchers.Main) {
        webViewRef.getAndSet(null)?.let { wv ->
          runCatching {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.clearHistory()
            wv.removeAllViews()
            wv.destroy()
          }
        }
      }
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createConfiguredWebView(context: Context): WebView {
    return WebView(context).apply {
      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        defaultTextEncodingName = "UTF-8"
        loadsImagesAutomatically = false
        blockNetworkImage = true
        cacheMode = WebSettings.LOAD_DEFAULT
        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        allowFileAccess = false
        allowContentAccess = false
        setSupportMultipleWindows(false)
        javaScriptCanOpenWindowsAutomatically = false
        useWideViewPort = true
        loadWithOverviewMode = true
      }
      layout(0, 0, 1080, 1920)
    }
  }

  /** Extracts full DOM text and dropdown/form pairs from an already-displayed WebView. */
  suspend fun extractFromLiveWebView(webView: WebView): Pair<LicenseFields, String> {
    val snapshot =
      withContext(Dispatchers.Main) {
        evaluateDomSnapshot(webView)
      }
    return if (!snapshot.isNullOrBlank()) {
      fieldParser.extractFromRenderedWebSnapshot(snapshot)
    } else {
      LicenseFields() to ""
    }
  }

  private suspend fun evaluateDomSnapshot(webView: WebView): String? =
    suspendCancellableCoroutine { continuation ->
      webView.evaluateJavascript(EXTRACTION_SCRIPT) { rawResult ->
        if (!continuation.isActive) return@evaluateJavascript
        if (rawResult.isNullOrBlank() || rawResult == "null") {
          continuation.resume(null)
          return@evaluateJavascript
        }
        val normalized = normalizeEvaluatedJson(rawResult)
        continuation.resume(normalized)
      }
    }

  private fun normalizeEvaluatedJson(rawResult: String): String? {
    val trimmed = rawResult.trim()
    if (trimmed.isEmpty() || trimmed == "null") return null
    // When JS returns an object directly, evaluateJavascript returns a single valid JSON object string
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
      return trimmed
    }
    // Compatibility fallback if a WebView version wraps the result as a JSON string literal
    if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
      return try {
        val unwrapped = JSONObject("{\"v\":$trimmed}").optString("v", "")
        unwrapped.takeIf { it.trim().startsWith("{") }
      } catch (_: Exception) {
        null
      }
    }
    return null
  }

  private fun isAllowedScheme(uri: Uri): Boolean {
    val scheme = uri.scheme?.lowercase()
    return scheme == "http" || scheme == "https"
  }

  companion object {
    private const val DEFAULT_TIMEOUT_MS = 6_000L
    private const val POLL_INTERVAL_MS = 120L
    private const val ERROR_GRACE_MS = 400L
    private const val POST_FINISH_WAIT_MS = 400L
    private const val STABILIZE_WAIT_MS = 500L

    private val BLOCKED_EXTENSIONS =
      listOf(
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico",
        ".woff", ".woff2", ".ttf", ".otf",
        ".mp4", ".mp3", ".webm", ".avi", ".mov", ".aac", ".ogg", ".wav",
        ".map", ".pdf", ".zip",
      )

    private val EXTRACTION_SCRIPT =
      """
      (function() {
        try {
          var texts = [];
          var pairs = [];

          function collectFromDoc(doc) {
            if (!doc || !doc.body) return;
            var bodyText = doc.body.innerText || doc.body.textContent || "";
            if (bodyText.trim().length > 0) {
              texts.push(bodyText);
            }
            var rows = doc.querySelectorAll("tr");
            for (var i = 0; i < rows.length; i++) {
              var cells = rows[i].querySelectorAll("th, td");
              if (cells.length >= 2) {
                for (var j = 0; j + 1 < cells.length; j += 2) {
                  var k = (cells[j].innerText || "").trim();
                  var v = (cells[j + 1].innerText || "").trim();
                  if (k && v) pairs.push([k, v]);
                }
              }
            }
            var dts = doc.querySelectorAll("dt");
            for (var m = 0; m < dts.length; m++) {
              var dd = dts[m].nextElementSibling;
              if (dd && dd.tagName && dd.tagName.toLowerCase() === "dd") {
                var dk = (dts[m].innerText || "").trim();
                var dv = (dd.innerText || "").trim();
                if (dk && dv) pairs.push([dk, dv]);
              }
            }
            var labels = doc.querySelectorAll("label, .label, [class*='label'], [class*='title']");
            for (var n = 0; n < labels.length; n++) {
              var next = labels[n].nextElementSibling;
              if (next) {
                var lk = (labels[n].innerText || labels[n].textContent || "").trim();
                var lv = (next.innerText || next.textContent || "").trim();
                if (lk && lv && lk.length <= 20 && lv.length <= 200) {
                  pairs.push([lk, lv]);
                }
              }
            }
            var selects = doc.querySelectorAll("select");
            for (var s = 0; s < selects.length; s++) {
              var sel = selects[s];
              var selectedText = "";
              if (sel.selectedIndex >= 0 && sel.options && sel.options[sel.selectedIndex]) {
                selectedText = (sel.options[sel.selectedIndex].text || sel.value || "").trim();
              }
              if (selectedText) {
                var sk = findControlLabel(doc, sel);
                if (sk) {
                  pairs.push([sk, selectedText]);
                  texts.push(sk + "：" + selectedText);
                } else {
                  texts.push(selectedText);
                }
              }
            }
            var inputs = doc.querySelectorAll("input:not([type='hidden']):not([type='password']):not([type='checkbox']):not([type='radio']), textarea");
            for (var p = 0; p < inputs.length; p++) {
              var inp = inputs[p];
              var iv = (inp.value || "").trim();
              if (iv) {
                var ik = findControlLabel(doc, inp);
                if (ik) {
                  pairs.push([ik, iv]);
                }
              }
            }
            var details = doc.querySelectorAll("details");
            for (var d = 0; d < details.length; d++) {
              var dText = (details[d].textContent || "").trim();
              if (dText) texts.push(dText);
            }
          }

          function findControlLabel(doc, el) {
            if (!el) return "";
            if (el.id) {
              var lbl = doc.querySelector("label[for='" + el.id.replace(/'/g, "\\'") + "']");
              if (lbl) {
                var lt = (lbl.innerText || lbl.textContent || "").trim();
                if (lt) return lt;
              }
            }
            var prev = el.previousElementSibling;
            if (prev) {
              var pt = (prev.innerText || prev.textContent || "").trim();
              if (pt && pt.length <= 24) return pt;
            }
            var td = el.closest && el.closest("td");
            if (td && td.previousElementSibling) {
              var tht = (td.previousElementSibling.innerText || td.previousElementSibling.textContent || "").trim();
              if (tht && tht.length <= 24) return tht;
            }
            return (el.getAttribute("aria-label") || el.getAttribute("placeholder") || el.name || "").trim();
          }

          collectFromDoc(document);
          var iframes = document.querySelectorAll("iframe");
          for (var f = 0; f < iframes.length; f++) {
            try {
              var idoc = iframes[f].contentDocument || iframes[f].contentWindow.document;
              collectFromDoc(idoc);
            } catch (e) {}
          }

          // Return a plain JS object so Chromium serializes it once to clean UTF-8 JSON (avoiding double-encoding)
          return {
            text: texts.join("\n"),
            pairs: pairs
          };
        } catch (err) {
          return null;
        }
      })();
      """.trimIndent()
  }
}
