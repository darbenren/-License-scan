package com.example.data

import com.example.model.LicenseFieldType
import com.example.model.LicenseFields
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

sealed interface ParseResult {
  data class Success(
    val fields: LicenseFields,
    val sourceType: String,
    val rawContent: String,
  ) : ParseResult

  data class FetchError(
    val message: String,
    val rawContent: String,
  ) : ParseResult

  data class EmptyFields(
    val rawContent: String,
  ) : ParseResult
}

/**
 * Parses license QR payloads prioritizing JSON objects and HTTP/HTTPS links.
 */
class LicenseFieldParser(
  private val httpClient: OkHttpClient = defaultHttpClient(),
) {

  suspend fun parseQrContent(rawContent: String): ParseResult {
    val trimmed = rawContent.trim()
    if (trimmed.isEmpty()) {
      return ParseResult.EmptyFields(rawContent)
    }

    // 1. Prioritize JSON payload
    val jsonFields = extractFromJsonText(trimmed)
    if (jsonFields.hasAnyData) {
      return ParseResult.Success(
        fields = jsonFields,
        sourceType = "JSON",
        rawContent = trimmed,
      )
    }

    // 2. Prioritize HTTP / HTTPS link payload
    if (isHttpUrl(trimmed)) {
      val queryFields = extractFromUrlQuery(trimmed)
      val fetchResult = fetchUrlBody(trimmed)
      return fetchResult.fold(
        onSuccess = { body ->
          val bodyFields = extractFromResponseBody(body)
          val merged = bodyFields.mergeMissingFrom(queryFields)
          if (merged.hasAnyData) {
            ParseResult.Success(
              fields = merged,
              sourceType = "HTTP链接",
              rawContent = trimmed,
            )
          } else {
            ParseResult.EmptyFields(trimmed)
          }
        },
        onFailure = { error ->
          if (queryFields.hasAnyData) {
            ParseResult.Success(
              fields = queryFields,
              sourceType = "链接参数",
              rawContent = trimmed,
            )
          } else {
            ParseResult.FetchError(
              message = error.message ?: "网络请求失败",
              rawContent = trimmed,
            )
          }
        },
      )
    }

    // 3. Plain key-value text fallback (e.g., 企业名称：xxx)
    val plainFields = extractFromPlainText(trimmed)
    return if (plainFields.hasAnyData) {
      ParseResult.Success(
        fields = plainFields,
        sourceType = "文本键值对",
        rawContent = trimmed,
      )
    } else {
      ParseResult.EmptyFields(trimmed)
    }
  }

  fun isHttpUrl(value: String): Boolean {
    return try {
      val uri = URI(value.trim())
      val scheme = uri.scheme?.lowercase()
      (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    } catch (_: Exception) {
      false
    }
  }

  internal fun extractFromRenderedWebSnapshot(snapshotJson: String): Pair<LicenseFields, String> {
    val acc = ExtractedAccumulator()
    var pageText = ""

    try {
      val root = JSONObject(snapshotJson)
      pageText = root.optString("text", "")

      // 1. Check if the rendered page itself displays JSON content
      if (pageText.isNotBlank()) {
        acc.mergeFrom(extractAccumulatorFromJsonText(pageText))
      }

      // 2. Check structured DOM key/value pairs (table rows, dt/dd, label + sibling)
      val pairs = root.optJSONArray("pairs")
      if (pairs != null) {
        for (i in 0 until pairs.length()) {
          val pair = pairs.optJSONArray(i) ?: continue
          if (pair.length() < 2) continue
          val key = pair.optString(0, "").trim()
          val value = pair.optString(1, "").trim()
          if (key.isNotEmpty() && value.isNotEmpty()) {
            acc.applyKeyValue(key, value)
          }
        }
      }

      // 3. Extract from rendered plain text lines (colon, equals, or two-line label/value)
      if (pageText.isNotBlank() && acc.needsMoreData()) {
        acc.mergeFrom(extractAccumulatorFromPlainText(pageText))
      }
    } catch (_: Exception) {
      // Never parse raw malformed JSON wrapper strings as plain text (prevents escaped garbage in clipboard)
      return LicenseFields() to ""
    }

    return acc.fields to pageText
  }

  /**
   * Extracts license fields, expiryDate, and certificateStatus directly from accessibility node
   * lines and adjacent label/value pairs (reusing the same priority rules as webpage extraction).
   */
  internal fun extractFromLinesAndPairs(
    lines: List<String>,
    pairs: List<Pair<String, String>>,
  ): LicenseFields {
    val acc = ExtractedAccumulator()
    for ((key, value) in pairs) {
      acc.applyKeyValue(key, value)
    }
    if (acc.needsMoreData()) {
      val joined = lines.joinToString("\n")
      if (joined.isNotBlank()) {
        acc.mergeFrom(extractAccumulatorFromJsonText(joined))
        acc.mergeFrom(extractAccumulatorFromPlainText(joined))
      }
    }
    // Lower-priority fallback for pages like 企查查 工商信息 that expose 营业期限/经营期限 instead of 有效期
    if (acc.fields.expiryDate.isBlank()) {
      for ((key, value) in pairs) {
        if (isBusinessTermKey(key)) {
          acc.applyExpiry(value, priority = EXPIRY_PRIORITY_BUSINESS_TERM)
          if (acc.fields.expiryDate.isNotBlank()) break
        }
      }
      if (acc.fields.expiryDate.isBlank()) {
        for (i in lines.indices) {
          val cleaned = lines[i].trimEnd(':', '：', '=', ' ', '\t')
          if (isBusinessTermKey(cleaned)) {
            val value = findNextValueLine(lines, i + 1)
            if (value != null) {
              acc.applyExpiry(value, priority = EXPIRY_PRIORITY_BUSINESS_TERM)
              break
            }
          }
        }
      }
    }
    return acc.fields
  }

  internal fun extractFromUrlQuery(url: String): LicenseFields = parseUrlQueryParams(url)

  internal fun extractFromResponseBody(body: String): LicenseFields {
    val trimmed = body.trim()
    if (trimmed.isEmpty()) return LicenseFields()

    val acc = extractAccumulatorFromJsonText(trimmed)

    if (acc.needsMoreData()) {
      acc.mergeFrom(extractAccumulatorFromEmbeddedJsonInHtml(trimmed))
    }

    if (acc.needsMoreData()) {
      acc.mergeFrom(extractAccumulatorFromHtmlTableAndPairs(trimmed))
    }

    if (acc.needsMoreData()) {
      val plainText = stripHtmlToLines(trimmed)
      acc.mergeFrom(extractAccumulatorFromPlainText(plainText))
    }

    return acc.fields
  }

  internal fun extractFromJsonText(text: String): LicenseFields =
    extractAccumulatorFromJsonText(text).fields

  private fun extractAccumulatorFromJsonText(text: String): ExtractedAccumulator {
    val trimmed = text.trim()
    val candidates = mutableListOf<String>()
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
      candidates.add(trimmed)
    } else if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
      candidates.add(trimmed)
    }

    // Handle JSONP wrapper like callback({...})
    if (candidates.isEmpty()) {
      val start = trimmed.indexOf('{')
      val end = trimmed.lastIndexOf('}')
      if (start in 0 until end && trimmed.startsWith("callback", ignoreCase = true)) {
        candidates.add(trimmed.substring(start, end + 1))
      }
    }

    val acc = ExtractedAccumulator()
    for (candidate in candidates) {
      try {
        val parsed =
          if (candidate.startsWith("{")) {
            extractAccumulatorFromJsonObject(JSONObject(candidate))
          } else {
            extractAccumulatorFromJsonArray(JSONArray(candidate))
          }
        acc.mergeFrom(parsed)
      } catch (_: Exception) {
        // Ignore malformed JSON candidate
      }
    }
    return acc
  }

  private fun extractAccumulatorFromJsonObject(
    obj: JSONObject,
    depth: Int = 0,
  ): ExtractedAccumulator {
    if (depth > 5) return ExtractedAccumulator()
    val acc = ExtractedAccumulator()

    val keys = obj.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      val value = obj.opt(key) ?: continue
      when (value) {
        is JSONObject -> {
          acc.mergeFrom(extractAccumulatorFromJsonObject(value, depth + 1))
        }
        is JSONArray -> {
          acc.mergeFrom(extractAccumulatorFromJsonArray(value, depth + 1))
        }
        else -> {
          val strValue = value.toString().trim()
          if (strValue.isNotEmpty() && strValue != "null") {
            acc.applyKeyValue(key, strValue)
          }
        }
      }
    }
    return acc
  }

  private fun extractAccumulatorFromJsonArray(
    array: JSONArray,
    depth: Int = 0,
  ): ExtractedAccumulator {
    if (depth > 5) return ExtractedAccumulator()
    val acc = ExtractedAccumulator()
    for (i in 0 until array.length()) {
      val item = array.opt(i)
      if (item is JSONObject) {
        acc.mergeFrom(extractAccumulatorFromJsonObject(item, depth + 1))
      }
    }
    return acc
  }

  private fun extractAccumulatorFromEmbeddedJsonInHtml(html: String): ExtractedAccumulator {
    val acc = ExtractedAccumulator()
    val scriptJsonRegex =
      Regex("""\{[^{}]*(?:\{[^{}]*\}[^{}]*)*\}""", setOf(RegexOption.DOT_MATCHES_ALL))
    for (match in scriptJsonRegex.findAll(html)) {
      val snippet = match.value
      if (
        snippet.contains("企业名称") ||
          snippet.contains("统一社会信用代码") ||
          snippet.contains("许可证") ||
          snippet.contains("证书状态") ||
          snippet.contains("creditCode", ignoreCase = true) ||
          snippet.contains("licenseNo", ignoreCase = true) ||
          snippet.contains("companyName", ignoreCase = true)
      ) {
        acc.mergeFrom(extractAccumulatorFromJsonText(snippet))
        if (!acc.needsMoreData()) break
      }
    }
    return acc
  }

  private fun extractAccumulatorFromHtmlTableAndPairs(html: String): ExtractedAccumulator {
    val acc = ExtractedAccumulator()
    val cellPairRegex =
      Regex(
        """<(?:th|td|dt|label)[^>]*>(.*?)</(?:th|td|dt|label)>\s*<(?:td|dd|span|div|p)[^>]*>(.*?)</(?:td|dd|span|div|p)>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
      )

    for (match in cellPairRegex.findAll(html)) {
      val rawKey = cleanInlineHtml(match.groupValues[1])
      val rawVal = cleanInlineHtml(match.groupValues[2])
      if (rawKey.isNotEmpty() && rawVal.isNotEmpty()) {
        acc.applyKeyValue(rawKey, rawVal)
      }
    }
    return acc
  }

  internal fun extractFromPlainText(text: String): LicenseFields =
    extractAccumulatorFromPlainText(text).fields

  private fun extractAccumulatorFromPlainText(text: String): ExtractedAccumulator {
    val acc = ExtractedAccumulator()
    val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    val nonEmptyLines = normalized.split("\n").map { it.trim() }.filter { it.isNotEmpty() }

    // 1. Single-line key:value / key：value / key=value parsing
    val segments = normalized.split("\n", ";", "；")
    for (segment in segments) {
      val trimmed = segment.trim()
      if (trimmed.isEmpty()) continue
      val separatorIdx =
        listOf('：', ':', '=').map { trimmed.indexOf(it) }.filter { it > 0 }.minOrNull() ?: continue
      val key = trimmed.substring(0, separatorIdx).trim()
      val value = trimmed.substring(separatorIdx + 1).trim()
      if (value.isNotEmpty()) {
        acc.applyKeyValue(key, value)
      }
    }

    // 2. Two-line label/value parsing common on mobile H5 webpages & Mini Programs
    //    (skips inline UI action tokens like "复制", "展开", "查看", "地图" between label and value)
    if (acc.needsMoreData() && nonEmptyLines.size >= 2) {
      for (i in 0 until nonEmptyLines.size - 1) {
        val cleanedLabel = nonEmptyLines[i].trimEnd(':', '：', '=', ' ', '\t')
        val isKnownLabel =
          matchFieldType(cleanedLabel) != null ||
            isRegisteredAddressFallbackKey(cleanedLabel) ||
            isExpiryKey(cleanedLabel) ||
            isCertificateStatusKey(cleanedLabel)
        if (!isKnownLabel) continue
        val valueLine = findNextValueLine(nonEmptyLines, i + 1)
        if (!valueLine.isNullOrBlank()) {
          acc.applyKeyValue(cleanedLabel, valueLine)
        }
      }
    }

    // 3. Targeted regex scan across full text for inline multi-field blocks
    if (acc.needsMoreData()) {
      val primaryAliases =
        listOf(
          LicenseFieldType.COMPANY_NAME to
            listOf("企业名称", "生产者名称", "经营者名称", "公司名称", "单位名称", "商事主体名称"),
          LicenseFieldType.CREDIT_CODE to listOf("统一社会信用代码", "社会信用代码", "信用代码"),
          LicenseFieldType.LEGAL_PERSON to listOf("法定代表人", "法人代表", "主要负责人", "负责人"),
          LicenseFieldType.LICENSE_NO to listOf("许可证编号", "许可证号"),
          LicenseFieldType.BUSINESS_PLACE to listOf("经营场所", "生产地址", "经营地址", "营业场所"),
        )
      val registeredAddressFallbackLabels = listOf("注册地址", "登记地址")
      val expiryEndLabels =
        listOf("有效日期至", "有效期至", "有效期限至", "有效截止日期", "有效日期止", "有效期止", "有效期限止", "截止日期", "到期日期", "失效日期")
      val expiryGenericLabels = listOf("有效期限", "有效日期", "有效期")
      val certStatusLabels =
        listOf("证书状态", "证照状态", "许可证状态", "许可状态", "登记状态", "经营状态", "企业状态", "主体状态")

      val stopPattern =
        (primaryAliases.flatMap { it.second } +
            registeredAddressFallbackLabels +
            expiryEndLabels +
            expiryGenericLabels +
            EXPIRY_START_LABELS_FOR_REGEX +
            certStatusLabels +
            listOf("住所"))
          .sortedByDescending { it.length }
          .joinToString("|") { Regex.escape(it) }

      for ((type, labels) in primaryAliases) {
        val alreadyHighPriority =
          if (type == LicenseFieldType.BUSINESS_PLACE) acc.businessPlacePriority >= PLACE_PRIORITY_PRIMARY
          else acc.fields.valueFor(type).isNotBlank()
        if (alreadyHighPriority) continue
        for (label in labels) {
          val pattern =
            Regex(
              """${Regex.escape(label)}\s*[:：=]\s*([^\n\r;；]+?)(?=\s+(?:$stopPattern)\s*[:：=]|[\n\r;；]|$)"""
            )
          val value = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
          if (value.isNotEmpty()) {
            if (type == LicenseFieldType.BUSINESS_PLACE) {
              acc.applyBusinessPlace(value, priority = PLACE_PRIORITY_PRIMARY)
            } else {
              acc.applyRegularField(type, value)
            }
            if (type != LicenseFieldType.BUSINESS_PLACE || acc.businessPlacePriority >= PLACE_PRIORITY_PRIMARY) {
              break
            }
          }
        }
      }

      if (acc.businessPlacePriority < PLACE_PRIORITY_FALLBACK) {
        for (label in registeredAddressFallbackLabels) {
          val pattern =
            Regex(
              """${Regex.escape(label)}\s*[:：=]\s*([^\n\r;；]+?)(?=\s+(?:$stopPattern)\s*[:：=]|[\n\r;；]|$)"""
            )
          val value = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
          if (value.isNotEmpty()) {
            acc.applyBusinessPlace(value, priority = PLACE_PRIORITY_FALLBACK)
            break
          }
        }
      }

      // Prioritize explicit end-date labels (有效日期至 / 有效期至) over generic labels; exclude start labels
      if (acc.expiryPriority < EXPIRY_PRIORITY_END_DATE) {
        for (label in expiryEndLabels) {
          val pattern =
            Regex(
              """${Regex.escape(label)}\s*[:：=]?\s*([^\n\r;；]+?)(?=\s+(?:$stopPattern)\s*[:：=]?|[\n\r;；]|$)"""
            )
          val value = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
          if (value.isNotEmpty() && !isUiNoiseToken(value) && !isStopOrFieldLabel(value)) {
            acc.applyExpiry(value, priority = EXPIRY_PRIORITY_END_DATE)
            break
          }
        }
      }
      if (acc.expiryPriority < EXPIRY_PRIORITY_GENERIC) {
        for (label in expiryGenericLabels) {
          val pattern =
            Regex(
              """${Regex.escape(label)}(?!起|自|至|止|开始|起始|截止)\s*[:：=]?\s*([^\n\r;；]+?)(?=\s+(?:$stopPattern)\s*[:：=]?|[\n\r;；]|$)"""
            )
          val value = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
          if (value.isNotEmpty() && !isUiNoiseToken(value) && !isStopOrFieldLabel(value)) {
            acc.applyExpiry(value, priority = EXPIRY_PRIORITY_GENERIC)
            break
          }
        }
      }

      if (acc.fields.certificateStatus.isBlank()) {
        for (label in certStatusLabels) {
          val pattern =
            Regex(
              """${Regex.escape(label)}\s*[:：=]?\s*([^\n\r;；]+?)(?=\s+(?:$stopPattern)\s*[:：=]?|[\n\r;；]|$)"""
            )
          val value = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
          if (value.isNotEmpty() && !isUiNoiseToken(value) && !isStopOrFieldLabel(value)) {
            acc.applyCertificateStatus(value)
            break
          }
        }
      }

      // 4. Fallback for concatenated inline text without colons or spaces
      //    (e.g. "住所...室经营场所...室主体业态餐饮服务经营者")
      if (acc.needsMoreData()) {
        val strictAliases =
          listOf(
            LicenseFieldType.COMPANY_NAME to
              listOf("企业名称", "生产者名称", "经营者名称", "公司名称", "单位名称", "商事主体名称"),
            LicenseFieldType.CREDIT_CODE to listOf("统一社会信用代码", "社会信用代码"),
            LicenseFieldType.LEGAL_PERSON to listOf("法定代表人", "法人代表", "主要负责人", "执行事务合伙人"),
            LicenseFieldType.LICENSE_NO to
              listOf("许可证编号", "许可证号", "许可文件编号", "证书编号", "决定书文号"),
            LicenseFieldType.BUSINESS_PLACE to
              listOf("经营场所", "生产地址", "经营地址", "营业场所"),
          )
        val compactStopPattern =
          INLINE_STOP_LABELS
            .sortedByDescending { it.length }
            .joinToString("|") { Regex.escape(it) }

        for ((type, labels) in strictAliases) {
          val alreadyHighPriority =
            if (type == LicenseFieldType.BUSINESS_PLACE) acc.businessPlacePriority >= PLACE_PRIORITY_PRIMARY
            else acc.fields.valueFor(type).isNotBlank()
          if (alreadyHighPriority) continue
          for (label in labels) {
            val pattern =
              Regex(
                """${Regex.escape(label)}\s*[:：=]?\s*([^\n\r;；]+?)(?=(?:$compactStopPattern)|[\n\r;；]|$)"""
              )
            val candidate = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (candidate.isNotEmpty() && !isUiNoiseToken(candidate) && !isStopOrFieldLabel(candidate)) {
              if (type == LicenseFieldType.BUSINESS_PLACE) {
                acc.applyBusinessPlace(candidate, priority = PLACE_PRIORITY_PRIMARY)
              } else {
                acc.applyRegularField(type, candidate)
              }
              break
            }
          }
        }

        if (acc.businessPlacePriority < PLACE_PRIORITY_FALLBACK) {
          for (label in registeredAddressFallbackLabels) {
            val pattern =
              Regex(
                """${Regex.escape(label)}\s*[:：=]?\s*([^\n\r;；]+?)(?=(?:$compactStopPattern)|[\n\r;；]|$)"""
              )
            val candidate = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (candidate.isNotEmpty() && !isUiNoiseToken(candidate) && !isStopOrFieldLabel(candidate)) {
              acc.applyBusinessPlace(candidate, priority = PLACE_PRIORITY_FALLBACK)
              break
            }
          }
        }

        if (acc.expiryPriority < EXPIRY_PRIORITY_END_DATE) {
          for (label in expiryEndLabels) {
            val pattern =
              Regex(
                """${Regex.escape(label)}\s*[:：=]?\s*([^\n\r;；]+?)(?=(?:$compactStopPattern)|[\n\r;；]|$)"""
              )
            val candidate = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (candidate.isNotEmpty() && !isUiNoiseToken(candidate) && !isStopOrFieldLabel(candidate)) {
              acc.applyExpiry(candidate, priority = EXPIRY_PRIORITY_END_DATE)
              break
            }
          }
        }

        if (acc.expiryPriority < EXPIRY_PRIORITY_GENERIC) {
          for (label in expiryGenericLabels) {
            val pattern =
              Regex(
                """${Regex.escape(label)}(?!起|自|至|止|开始|起始|截止)\s*[:：=]?\s*([^\n\r;；]+?)(?=(?:$compactStopPattern)|[\n\r;；]|$)"""
              )
            val candidate = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (candidate.isNotEmpty() && !isUiNoiseToken(candidate) && !isStopOrFieldLabel(candidate)) {
              acc.applyExpiry(candidate, priority = EXPIRY_PRIORITY_GENERIC)
              break
            }
          }
        }

        if (acc.fields.certificateStatus.isBlank()) {
          for (label in certStatusLabels) {
            val pattern =
              Regex(
                """${Regex.escape(label)}\s*[:：=]?\s*([^\n\r;；]+?)(?=(?:$compactStopPattern)|[\n\r;；]|$)"""
              )
            val candidate = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (candidate.isNotEmpty() && !isUiNoiseToken(candidate) && !isStopOrFieldLabel(candidate)) {
              acc.applyCertificateStatus(candidate)
              break
            }
          }
        }
      }
    }

    return acc
  }

  private fun parseUrlQueryParams(url: String): LicenseFields {
    return try {
      val rawQuery = URI(url).rawQuery ?: return LicenseFields()
      val acc = ExtractedAccumulator()
      for (pair in rawQuery.split("&")) {
        val parts = pair.split("=", limit = 2)
        if (parts.size == 2) {
          val key = smartUrlDecode(parts[0])
          val value = smartUrlDecode(parts[1]).trim()
          if (value.isNotEmpty()) {
            acc.applyKeyValue(key, value)
          }
        }
      }
      acc.fields
    } catch (_: Exception) {
      LicenseFields()
    }
  }

  internal fun smartUrlDecode(raw: String): String {
    val utf8Decoded =
      runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) }.getOrNull()
    if (utf8Decoded != null && !utf8Decoded.contains('\uFFFD')) {
      return utf8Decoded
    }
    return runCatching { URLDecoder.decode(raw, "GB18030") }.getOrDefault(utf8Decoded ?: raw)
  }

  private suspend fun fetchUrlBody(url: String): Result<String> =
    withContext(Dispatchers.IO) {
      runCatching {
        val request =
          Request.Builder()
            .url(url)
            .header(
              "User-Agent",
              "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 LicenseQRScanner/1.0",
            )
            .header("Accept", "application/json, text/html, text/plain;q=0.9, */*;q=0.8")
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
          if (!response.isSuccessful) {
            throw IOException("HTTP ${response.code}")
          }
          val body = response.body ?: throw IOException("响应内容为空")
          val bytes = body.bytes()
          val headerCharset = body.contentType()?.charset()
          decodeResponseBytes(bytes, headerCharset)
        }
      }
    }

  internal fun decodeResponseBytes(bytes: ByteArray, headerCharset: Charset?): String {
    if (bytes.isEmpty()) return ""

    // 1. Respect explicit HTTP Content-Type charset if valid
    if (headerCharset != null) {
      val decoded = decodeStrict(bytes, headerCharset)
      if (decoded != null) return decoded
    }

    // 2. Check HTML <meta charset="..."> or http-equiv Content-Type inside first 2KB ASCII header
    val probe = String(bytes, 0, minOf(bytes.size, 2048), StandardCharsets.ISO_8859_1)
    val metaCharsetName =
      Regex("""charset\s*=\s*["']?([a-zA-Z0-9_\-]+)""", RegexOption.IGNORE_CASE)
        .find(probe)
        ?.groupValues
        ?.getOrNull(1)
    if (!metaCharsetName.isNullOrBlank()) {
      val metaCharset = runCatching { Charset.forName(metaCharsetName) }.getOrNull()
      if (metaCharset != null) {
        val decoded = decodeStrict(bytes, metaCharset)
        if (decoded != null) return decoded
      }
    }

    // 3. Strict UTF-8 check
    val utf8 = decodeStrict(bytes, StandardCharsets.UTF_8)
    if (utf8 != null) return utf8

    // 4. Fallback to GB18030 (superset of GBK and GB2312) for legacy Chinese gov license pages
    val gb18030 = runCatching { Charset.forName("GB18030") }.getOrNull()
    if (gb18030 != null) {
      val gbkText = decodeStrict(bytes, gb18030)
      if (gbkText != null) return gbkText
    }

    return String(bytes, StandardCharsets.UTF_8)
  }

  private fun decodeStrict(bytes: ByteArray, charset: Charset): String? {
    return try {
      charset
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
    } catch (_: Exception) {
      null
    }
  }

  private fun stripHtmlToLines(html: String): String {
    val withoutScripts =
      html
        .replace(Regex("""<script[^>]*>.*?</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), "\n")
        .replace(Regex("""<style[^>]*>.*?</style>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), "\n")
    val withBreaks =
      withoutScripts.replace(
        Regex("""</?(?:br|p|div|tr|li|h[1-6]|dt|dd)[^>]*>""", RegexOption.IGNORE_CASE),
        "\n",
      )
    val stripped = withBreaks.replace(Regex("""<[^>]+>"""), " ")
    return decodeHtmlEntities(stripped)
  }

  private fun cleanInlineHtml(fragment: String): String {
    val stripped = fragment.replace(Regex("""<[^>]+>"""), " ")
    return decodeHtmlEntities(stripped).replace(Regex("""\s+"""), " ").trim()
  }

  internal fun decodeHtmlEntities(text: String): String {
    val named =
      text
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
    // Decode hex numeric HTML entities (e.g. &#x4f01;)
    val hexDecoded =
      Regex("""&#[xX]([0-9a-fA-F]+);""").replace(named) { match ->
        val codePoint = match.groupValues[1].toIntOrNull(16)
        if (codePoint != null && Character.isValidCodePoint(codePoint)) {
          String(Character.toChars(codePoint))
        } else {
          match.value
        }
      }
    // Decode decimal numeric HTML entities (e.g. &#20225;)
    return Regex("""&#([0-9]+);""").replace(hexDecoded) { match ->
      val codePoint = match.groupValues[1].toIntOrNull(10)
      if (codePoint != null && Character.isValidCodePoint(codePoint)) {
        String(Character.toChars(codePoint))
      } else {
        match.value
      }
    }
  }

  internal fun matchFieldType(rawKey: String): LicenseFieldType? {
    val normalized =
      rawKey
        .replace(Regex("""[\s:：=*_\-()（）]+"""), "")
        .lowercase()

    if (normalized.isEmpty()) return null

    // Exact / high-priority checks first (avoid confusing 负责人 with 法定代表人)
    return when {
      normalized in
        setOf(
          "企业名称",
          "生产者名称",
          "生产者",
          "公司名称",
          "单位名称",
          "经营者名称",
          "名称",
          "商事主体名称",
          "entname",
          "companyname",
          "corpname",
          "enterprisename",
          "producername",
          "manufacturername",
          "operatorname",
          "orgname",
          "qymc",
          "sczmc",
          "jyzmc",
        ) -> LicenseFieldType.COMPANY_NAME

      normalized in
        setOf(
          "统一社会信用代码",
          "社会信用代码",
          "信用代码",
          "统一信用代码",
          "creditcode",
          "unifiedsocialcreditcode",
          "uscc",
          "uniscid",
          "tyshxydm",
        ) -> LicenseFieldType.CREDIT_CODE

      normalized in
        setOf(
          "法定代表人",
          "法人代表",
          "法人姓名",
          "法人",
          "执行事务合伙人",
          "负责人",
          "主要负责人",
          "单位负责人",
          "安全负责人",
          "质量负责人",
          "经营负责人",
          "legalperson",
          "legalrep",
          "legalrepresentative",
          "lerep",
          "fddbr",
          "personincharge",
          "principal",
          "leader",
          "manager",
          "chargeperson",
          "fzr",
        ) -> LicenseFieldType.LEGAL_PERSON

      normalized in
        setOf(
          "许可证编号",
          "许可证号",
          "许可编号",
          "许可文件编号",
          "证书编号",
          "决定书文号",
          "证件编号",
          "编号",
          "licenseno",
          "licensenumber",
          "permitno",
          "permitnumber",
          "certno",
          "xkzbh",
        ) -> LicenseFieldType.LICENSE_NO

      normalized in
        setOf(
          "经营场所",
          "生产地址",
          "经营地址",
          "场所",
          "营业场所",
          "企业地址",
          "地址",
          "businessplace",
          "businessaddress",
          "productionaddress",
          "productionplace",
          "address",
          "jycs",
          "scdz",
        ) -> LicenseFieldType.BUSINESS_PLACE

      normalized.contains("统一社会信用代码") || normalized.contains("社会信用代码") ->
        LicenseFieldType.CREDIT_CODE
      normalized.contains("法定代表人") || normalized.contains("负责人") ->
        LicenseFieldType.LEGAL_PERSON
      normalized.contains("许可证编号") || normalized.contains("许可证号") ->
        LicenseFieldType.LICENSE_NO
      normalized.contains("企业名称") ||
        normalized.contains("生产者名称") ||
        normalized.contains("经营者名称") ||
        normalized.contains("公司名称") ->
        LicenseFieldType.COMPANY_NAME
      normalized.contains("住所") || normalized.contains("domicile") -> null
      normalized.contains("经营场所") ||
        normalized.contains("生产地址") ||
        normalized.contains("经营地址") ||
        normalized.contains("营业场所") ->
        LicenseFieldType.BUSINESS_PLACE

      else -> null
    }
  }

  private fun normalizeKey(rawKey: String): String =
    rawKey
      .replace(Regex("""[\s:：=*_\-()（）]+"""), "")
      .lowercase()

  private fun isRegisteredAddressFallbackKey(rawKey: String): Boolean {
    val normalized = normalizeKey(rawKey)
    if (normalized.isEmpty() || normalized.contains("住所") || normalized.contains("domicile")) {
      return false
    }
    return normalized in REGISTERED_ADDRESS_KEYS ||
      normalized.contains("注册地址") ||
      normalized.contains("登记地址")
  }

  private fun cleanFieldValue(raw: String): String {
    return decodeHtmlEntities(raw)
      .replace("\u200B", "")
      .replace("\uFEFF", "")
      .replace('\u00A0', ' ')
      .replace(Regex("""[\r\n\t]+"""), " ")
      .replace(Regex("""\s+"""), " ")
      .trim()
  }

  private fun isExpiryStartKey(rawKey: String): Boolean {
    val normalized = normalizeKey(rawKey)
    if (normalized.isEmpty()) return false
    return normalized in EXPIRY_START_KEYS ||
      normalized.contains("有效日期起") ||
      normalized.contains("有效期起") ||
      normalized.contains("有效期自") ||
      normalized.contains("有效期限起") ||
      normalized.contains("有效期限自") ||
      normalized.contains("有效开始") ||
      normalized.contains("有效起始") ||
      normalized.contains("起始日期") ||
      normalized.contains("开始日期") ||
      normalized.contains("生效日期") ||
      normalized.contains("发证日期")
  }

  private fun isExpiryEndKey(rawKey: String): Boolean {
    val normalized = normalizeKey(rawKey)
    if (normalized.isEmpty() || isExpiryStartKey(normalized)) return false
    return normalized in EXPIRY_END_KEYS ||
      normalized.contains("有效日期至") ||
      normalized.contains("有效期至") ||
      normalized.contains("有效期限至") ||
      normalized.contains("有效日期止") ||
      normalized.contains("有效期止") ||
      normalized.contains("有效期限止") ||
      normalized.contains("有效截止") ||
      normalized.contains("截止日期") ||
      normalized.contains("到期日期") ||
      normalized.contains("失效日期")
  }

  private fun isExpiryKey(rawKey: String): Boolean {
    val normalized = normalizeKey(rawKey)
    if (normalized.isEmpty() || isExpiryStartKey(normalized)) return false
    return isExpiryEndKey(normalized) ||
      normalized in EXPIRY_GENERIC_KEYS ||
      normalized.contains("有效日期") ||
      normalized.contains("有效期") ||
      normalized.contains("有效期限")
  }

  private fun isCertificateStatusKey(rawKey: String): Boolean {
    val normalized = normalizeKey(rawKey)
    if (normalized.isEmpty()) return false
    return normalized in CERTIFICATE_STATUS_KEYS ||
      normalized.contains("证书状态") ||
      normalized.contains("证照状态") ||
      normalized.contains("许可证状态") ||
      normalized.contains("许可状态") ||
      normalized.contains("登记状态") ||
      normalized.contains("经营状态") ||
      normalized.contains("企业状态") ||
      normalized.contains("主体状态")
  }

  private fun isBusinessTermKey(rawKey: String): Boolean {
    val normalized = normalizeKey(rawKey)
    return normalized == "营业期限" || normalized == "经营期限"
  }

  private fun findNextValueLine(lines: List<String>, startIndex: Int): String? {
    val limit = (startIndex + 3).coerceAtMost(lines.size)
    for (j in startIndex until limit) {
      val candidate = lines[j].trim()
      if (candidate.isEmpty()) continue
      if (isUiNoiseToken(candidate)) continue
      if (isStopOrFieldLabel(candidate)) {
        return null
      }
      return candidate
    }
    return null
  }

  private fun isStopOrFieldLabel(text: String): Boolean {
    val compact = normalizeKey(text)
    if (compact.isEmpty()) return false
    return matchFieldType(compact) != null ||
      isRegisteredAddressFallbackKey(compact) ||
      isExpiryStartKey(compact) ||
      isExpiryKey(compact) ||
      isCertificateStatusKey(compact) ||
      isBusinessTermKey(compact) ||
      compact in KNOWN_NON_TARGET_LABELS
  }

  private fun isUiNoiseToken(text: String): Boolean {
    val compact = text.replace(Regex("""[\s:：=*_]+"""), "")
    return compact in UI_NOISE_TOKENS
  }

  private inner class ExtractedAccumulator(
    var fields: LicenseFields = LicenseFields(),
    var expiryPriority: Int = 0,
    var businessPlacePriority: Int = 0,
  ) {
    fun needsMoreData(): Boolean =
      !fields.isAllExtracted ||
        expiryPriority < EXPIRY_PRIORITY_END_DATE ||
        businessPlacePriority < PLACE_PRIORITY_PRIMARY ||
        fields.certificateStatus.isBlank()

    fun applyKeyValue(key: String, value: String) {
      if (isExpiryStartKey(key)) return
      if (isExpiryEndKey(key)) {
        applyExpiry(value, priority = EXPIRY_PRIORITY_END_DATE)
        return
      }
      if (isExpiryKey(key)) {
        applyExpiry(value, priority = EXPIRY_PRIORITY_GENERIC)
        return
      }
      if (isCertificateStatusKey(key)) {
        applyCertificateStatus(value)
        return
      }
      val type = matchFieldType(key)
      if (type == LicenseFieldType.BUSINESS_PLACE) {
        applyBusinessPlace(value, priority = PLACE_PRIORITY_PRIMARY)
        return
      }
      if (type != null) {
        applyRegularField(type, value)
        return
      }
      if (isRegisteredAddressFallbackKey(key)) {
        applyBusinessPlace(value, priority = PLACE_PRIORITY_FALLBACK)
      }
    }

    fun applyExpiry(value: String, priority: Int) {
      if (priority <= expiryPriority && fields.expiryDate.isNotBlank()) return
      val cleaned = cleanFieldValue(value)
      if (cleaned.isEmpty() || isUiNoiseToken(cleaned) || isStopOrFieldLabel(cleaned)) return
      fields = fields.copy(expiryDate = cleaned)
      expiryPriority = priority
    }

    fun applyCertificateStatus(value: String) {
      if (fields.certificateStatus.isNotBlank()) return
      val cleaned = cleanFieldValue(value)
      if (cleaned.isEmpty() || isUiNoiseToken(cleaned) || isStopOrFieldLabel(cleaned)) return
      fields = fields.copy(certificateStatus = cleaned)
    }

    fun applyBusinessPlace(value: String, priority: Int) {
      if (priority <= businessPlacePriority && fields.businessPlace.isNotBlank()) return
      val cleaned = cleanFieldValue(value)
      if (cleaned.isEmpty() || isUiNoiseToken(cleaned) || isStopOrFieldLabel(cleaned)) return
      fields = fields.copy(businessPlace = cleaned)
      businessPlacePriority = priority
    }

    fun applyRegularField(type: LicenseFieldType, value: String) {
      val cleaned = cleanFieldValue(value)
      if (cleaned.isEmpty() || isUiNoiseToken(cleaned) || isStopOrFieldLabel(cleaned)) return
      fields =
        when (type) {
          LicenseFieldType.COMPANY_NAME ->
            if (fields.companyName.isBlank()) fields.copy(companyName = cleaned) else fields
          LicenseFieldType.CREDIT_CODE ->
            if (fields.creditCode.isBlank()) fields.copy(creditCode = cleaned) else fields
          LicenseFieldType.LEGAL_PERSON ->
            if (fields.legalPerson.isBlank()) fields.copy(legalPerson = cleaned) else fields
          LicenseFieldType.LICENSE_NO ->
            if (fields.licenseNo.isBlank()) fields.copy(licenseNo = cleaned) else fields
          LicenseFieldType.BUSINESS_PLACE -> fields
        }
    }

    fun mergeFrom(other: ExtractedAccumulator) {
      fields =
        fields.copy(
          companyName = fields.companyName.ifBlank { other.fields.companyName },
          creditCode = fields.creditCode.ifBlank { other.fields.creditCode },
          legalPerson = fields.legalPerson.ifBlank { other.fields.legalPerson },
          licenseNo = fields.licenseNo.ifBlank { other.fields.licenseNo },
          certificateStatus = fields.certificateStatus.ifBlank { other.fields.certificateStatus },
        )
      if (other.fields.businessPlace.isNotBlank() &&
        (fields.businessPlace.isBlank() || other.businessPlacePriority > businessPlacePriority)
      ) {
        fields = fields.copy(businessPlace = other.fields.businessPlace)
        businessPlacePriority = other.businessPlacePriority
      }
      if (other.fields.expiryDate.isNotBlank() &&
        (fields.expiryDate.isBlank() || other.expiryPriority > expiryPriority)
      ) {
        fields = fields.copy(expiryDate = other.fields.expiryDate)
        expiryPriority = other.expiryPriority
      }
    }
  }

  companion object {
    private const val EXPIRY_PRIORITY_BUSINESS_TERM = 1
    private const val EXPIRY_PRIORITY_GENERIC = 2
    private const val EXPIRY_PRIORITY_END_DATE = 3

    private const val PLACE_PRIORITY_FALLBACK = 1
    private const val PLACE_PRIORITY_PRIMARY = 2

    private val REGISTERED_ADDRESS_KEYS =
      setOf(
        "注册地址",
        "登记地址",
        "registeredaddress",
        "regaddress",
        "zcdz",
      )

    private val EXPIRY_START_KEYS =
      setOf(
        "有效日期起",
        "有效期起",
        "有效期自",
        "有效期限起",
        "有效期限自",
        "有效开始日期",
        "有效起始日期",
        "起始日期",
        "开始日期",
        "生效日期",
        "发证日期",
        "validfrom",
        "startdate",
        "issuedate",
        "yxqq",
        "yxqrqq",
      )

    private val EXPIRY_END_KEYS =
      setOf(
        "有效日期至",
        "有效期至",
        "有效期限至",
        "有效日期止",
        "有效期止",
        "有效期限止",
        "有效截止日期",
        "截止日期",
        "到期日期",
        "失效日期",
        "validto",
        "validuntil",
        "expiredate",
        "expirydate",
        "yxqz",
        "yxqrqz",
      )

    private val EXPIRY_GENERIC_KEYS =
      setOf(
        "有效日期",
        "有效期",
        "有效期限",
        "validity",
        "yxqrq",
        "yxq",
      )

    private val CERTIFICATE_STATUS_KEYS =
      setOf(
        "证书状态",
        "证照状态",
        "许可证状态",
        "许可状态",
        "登记状态",
        "经营状态",
        "企业状态",
        "主体状态",
        "状态",
        "certstatus",
        "certificatestatus",
        "licensestatus",
        "permitstatus",
        "regstatus",
        "status",
        "zt",
        "zszt",
      )

    private val EXPIRY_START_LABELS_FOR_REGEX =
      listOf("有效日期起", "有效期起", "有效期自", "有效期限起", "有效期限自", "有效开始日期", "有效起始日期", "起始日期", "开始日期", "生效日期", "发证日期")

    private val KNOWN_NON_TARGET_LABELS =
      setOf(
        "住所",
        "主体业态",
        "经营项目",
        "食品类别",
        "食品种类",
        "许可项目",
        "许可范围",
        "日常监督管理机构",
        "日常监督管理人员",
        "投诉举报电话",
        "投诉电话",
        "发证机关",
        "发证日期",
        "签发人",
        "打印日期",
        "成立日期",
        "注册资本",
        "实缴资本",
        "核准日期",
        "登记机关",
        "企业类型",
        "组成形式",
        "经营范围",
        "变更日期",
        "营业期限",
        "经营期限",
        "备案编号",
        "备注",
        "类型",
        "电子证照",
      )

    private val INLINE_STOP_LABELS =
      listOf(
        "企业名称",
        "生产者名称",
        "经营者名称",
        "公司名称",
        "单位名称",
        "商事主体名称",
        "统一社会信用代码",
        "社会信用代码",
        "法定代表人",
        "法人代表",
        "主要负责人",
        "执行事务合伙人",
        "许可证编号",
        "许可证号",
        "许可文件编号",
        "证书编号",
        "决定书文号",
        "经营场所",
        "生产地址",
        "经营地址",
        "营业场所",
        "注册地址",
        "登记地址",
        "有效日期至",
        "有效期至",
        "有效期限至",
        "有效日期止",
        "有效期止",
        "有效期限止",
        "有效截止日期",
        "有效期限",
        "有效日期起",
        "有效期起",
        "有效期自",
        "有效期限起",
        "有效期限自",
        "有效开始日期",
        "有效起始日期",
        "有效日期",
        "有效期",
        "截止日期",
        "到期日期",
        "失效日期",
        "起始日期",
        "开始日期",
        "生效日期",
        "证书状态",
        "证照状态",
        "许可证状态",
        "许可状态",
        "登记状态",
        "经营状态",
        "企业状态",
        "主体状态",
        "住所",
        "主体业态",
        "经营项目",
        "食品类别",
        "食品种类",
        "许可项目",
        "许可范围",
        "日常监督管理机构",
        "日常监督管理人员",
        "投诉举报电话",
        "投诉电话",
        "发证机关",
        "发证日期",
        "签发人",
        "打印日期",
        "成立日期",
        "注册资本",
        "实缴资本",
        "核准日期",
        "登记机关",
        "企业类型",
        "组成形式",
        "经营范围",
        "变更日期",
        "营业期限",
        "经营期限",
        "备案编号",
      )

    private val UI_NOISE_TOKENS =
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

    fun defaultHttpClient(): OkHttpClient =
      OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
  }
}
