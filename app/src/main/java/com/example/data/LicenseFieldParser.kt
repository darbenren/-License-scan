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
    var result = LicenseFields()
    var pageText = ""

    try {
      val root = JSONObject(snapshotJson)
      pageText = root.optString("text", "")

      // 1. Check if the rendered page itself displays JSON content
      if (pageText.isNotBlank()) {
        result = result.mergeMissingFrom(extractFromJsonText(pageText))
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
            result = result.applyKeyValue(key, value)
          }
        }
      }

      // 3. Extract from rendered plain text lines (colon, equals, or two-line label/value)
      if ((!result.isAllExtracted || result.expiryDate.isBlank()) && pageText.isNotBlank()) {
        result = result.mergeMissingFrom(extractFromPlainText(pageText))
      }
    } catch (_: Exception) {
      // Never parse raw malformed JSON wrapper strings as plain text (prevents escaped garbage in clipboard)
      return LicenseFields() to ""
    }

    return result to pageText
  }

  /**
   * Extracts license fields and expiryDate directly from accessibility node lines and
   * adjacent label/value pairs (reusing the same rules as webpage snapshot extraction).
   */
  internal fun extractFromLinesAndPairs(
    lines: List<String>,
    pairs: List<Pair<String, String>>,
  ): LicenseFields {
    var result = LicenseFields()
    for ((key, value) in pairs) {
      result = result.applyKeyValue(key, value)
    }
    if (!result.isAllExtracted || result.expiryDate.isBlank()) {
      val joined = lines.joinToString("\n")
      if (joined.isNotBlank()) {
        result = result.mergeMissingFrom(extractFromJsonText(joined))
        result = result.mergeMissingFrom(extractFromPlainText(joined))
      }
    }
    // Lower-priority fallback for pages like 企查查 工商信息 that expose 营业期限/经营期限 instead of 有效期
    if (result.expiryDate.isBlank()) {
      for ((key, value) in pairs) {
        if (isBusinessTermKey(key)) {
          result = result.withExpiryIfBlank(value)
          if (result.expiryDate.isNotBlank()) break
        }
      }
      if (result.expiryDate.isBlank()) {
        for (i in lines.indices) {
          val cleaned = lines[i].trimEnd(':', '：', '=', ' ', '\t')
          if (isBusinessTermKey(cleaned)) {
            val value = findNextValueLine(lines, i + 1)
            if (value != null) {
              result = result.withExpiryIfBlank(value)
              break
            }
          }
        }
      }
    }
    return result
  }

  internal fun extractFromUrlQuery(url: String): LicenseFields = parseUrlQueryParams(url)

  internal fun extractFromResponseBody(body: String): LicenseFields {
    val trimmed = body.trim()
    if (trimmed.isEmpty()) return LicenseFields()

    val directJson = extractFromJsonText(trimmed)
    var result = directJson

    if (!result.isAllExtracted) {
      val embeddedJson = extractFromEmbeddedJsonInHtml(trimmed)
      result = result.mergeMissingFrom(embeddedJson)
    }

    if (!result.isAllExtracted) {
      val htmlTableFields = extractFromHtmlTableAndPairs(trimmed)
      result = result.mergeMissingFrom(htmlTableFields)
    }

    if (!result.isAllExtracted) {
      val plainText = stripHtmlToLines(trimmed)
      val textFields = extractFromPlainText(plainText)
      result = result.mergeMissingFrom(textFields)
    }

    return result
  }

  internal fun extractFromJsonText(text: String): LicenseFields {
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

    var result = LicenseFields()
    for (candidate in candidates) {
      try {
        val parsed =
          if (candidate.startsWith("{")) {
            extractFromJsonObject(JSONObject(candidate))
          } else {
            extractFromJsonArray(JSONArray(candidate))
          }
        result = result.mergeMissingFrom(parsed)
      } catch (_: Exception) {
        // Ignore malformed JSON candidate
      }
    }
    return result
  }

  private fun extractFromJsonObject(obj: JSONObject, depth: Int = 0): LicenseFields {
    if (depth > 5) return LicenseFields()
    var fields = LicenseFields()

    val keys = obj.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      val value = obj.opt(key) ?: continue
      when (value) {
        is JSONObject -> {
          fields = fields.mergeMissingFrom(extractFromJsonObject(value, depth + 1))
        }
        is JSONArray -> {
          fields = fields.mergeMissingFrom(extractFromJsonArray(value, depth + 1))
        }
        else -> {
          val strValue = value.toString().trim()
          if (strValue.isNotEmpty() && strValue != "null") {
            fields = fields.applyKeyValue(key, strValue)
          }
        }
      }
    }
    return fields
  }

  private fun extractFromJsonArray(array: JSONArray, depth: Int = 0): LicenseFields {
    if (depth > 5) return LicenseFields()
    var fields = LicenseFields()
    for (i in 0 until array.length()) {
      val item = array.opt(i)
      if (item is JSONObject) {
        fields = fields.mergeMissingFrom(extractFromJsonObject(item, depth + 1))
      }
    }
    return fields
  }

  private fun extractFromEmbeddedJsonInHtml(html: String): LicenseFields {
    var result = LicenseFields()
    val scriptJsonRegex =
      Regex("""\{[^{}]*(?:\{[^{}]*\}[^{}]*)*\}""", setOf(RegexOption.DOT_MATCHES_ALL))
    for (match in scriptJsonRegex.findAll(html)) {
      val snippet = match.value
      if (
        snippet.contains("企业名称") ||
          snippet.contains("统一社会信用代码") ||
          snippet.contains("许可证") ||
          snippet.contains("creditCode", ignoreCase = true) ||
          snippet.contains("licenseNo", ignoreCase = true) ||
          snippet.contains("companyName", ignoreCase = true)
      ) {
        result = result.mergeMissingFrom(extractFromJsonText(snippet))
        if (result.isAllExtracted) break
      }
    }
    return result
  }

  private fun extractFromHtmlTableAndPairs(html: String): LicenseFields {
    var result = LicenseFields()
    val cellPairRegex =
      Regex(
        """<(?:th|td|dt|label)[^>]*>(.*?)</(?:th|td|dt|label)>\s*<(?:td|dd|span|div|p)[^>]*>(.*?)</(?:td|dd|span|div|p)>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
      )

    for (match in cellPairRegex.findAll(html)) {
      val rawKey = cleanInlineHtml(match.groupValues[1])
      val rawVal = cleanInlineHtml(match.groupValues[2])
      if (rawKey.isNotEmpty() && rawVal.isNotEmpty()) {
        result = result.applyKeyValue(rawKey, rawVal)
      }
    }
    return result
  }

  internal fun extractFromPlainText(text: String): LicenseFields {
    var result = LicenseFields()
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
        result = result.applyKeyValue(key, value)
      }
    }

    // 2. Two-line label/value parsing common on mobile H5 webpages & Mini Programs
    //    (skips inline UI action tokens like "复制", "展开", "查看", "地图" between label and value)
    if ((!result.isAllExtracted || result.expiryDate.isBlank()) && nonEmptyLines.size >= 2) {
      for (i in 0 until nonEmptyLines.size - 1) {
        val cleanedLabel = nonEmptyLines[i].trimEnd(':', '：', '=', ' ', '\t')
        val isKnownLabel = matchFieldType(cleanedLabel) != null || isExpiryKey(cleanedLabel)
        if (!isKnownLabel) continue
        val valueLine = findNextValueLine(nonEmptyLines, i + 1)
        if (!valueLine.isNullOrBlank()) {
          result = result.applyKeyValue(cleanedLabel, valueLine)
        }
      }
    }

    // 3. Targeted regex scan across full text for inline multi-field blocks
    if (!result.isAllExtracted || result.expiryDate.isBlank()) {
      val allAliases =
        listOf(
          LicenseFieldType.COMPANY_NAME to listOf("企业名称", "生产者名称", "经营者名称", "公司名称", "单位名称", "商事主体名称"),
          LicenseFieldType.CREDIT_CODE to listOf("统一社会信用代码", "社会信用代码", "信用代码"),
          LicenseFieldType.LEGAL_PERSON to listOf("法定代表人", "法人代表", "主要负责人", "负责人"),
          LicenseFieldType.LICENSE_NO to listOf("许可证编号", "许可证号"),
          LicenseFieldType.BUSINESS_PLACE to listOf("经营场所", "生产地址", "经营地址", "注册地址"),
        )
      val expiryLabels = listOf("有效截止日期", "有效期限", "有效期至", "有效日期", "有效期", "截止日期", "到期日期", "失效日期")
      val stopPattern =
        (allAliases.flatMap { it.second } + expiryLabels + listOf("住所"))
          .sortedByDescending { it.length }
          .joinToString("|")
      for ((type, labels) in allAliases) {
        if (result.valueFor(type).isNotBlank()) continue
        for (label in labels) {
          val pattern =
            Regex(
              """$label\s*[:：=]\s*([^\n\r;；]+?)(?=\s+(?:$stopPattern)\s*[:：=]|[\n\r;；]|$)"""
            )
          val value = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
          if (value.isNotEmpty()) {
            result = result.withIfBlank(type, value)
            break
          }
        }
      }
      if (result.expiryDate.isBlank()) {
        for (label in expiryLabels) {
          val pattern =
            Regex(
              """$label\s*[:：=]?\s*([^\n\r;；]+?)(?=\s+(?:$stopPattern)\s*[:：=]?|[\n\r;；]|$)"""
            )
          val value = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
          if (value.isNotEmpty() && !isUiNoiseToken(value) && !isStopOrFieldLabel(value)) {
            result = result.withExpiryIfBlank(value)
            break
          }
        }
      }

      // 4. Fallback for concatenated inline text without colons or spaces
      //    (e.g. "住所...室经营场所...室主体业态餐饮服务经营者")
      if (!result.isAllExtracted || result.expiryDate.isBlank()) {
        val strictAliases =
          listOf(
            LicenseFieldType.COMPANY_NAME to
              listOf("企业名称", "生产者名称", "经营者名称", "公司名称", "单位名称", "商事主体名称"),
            LicenseFieldType.CREDIT_CODE to listOf("统一社会信用代码", "社会信用代码"),
            LicenseFieldType.LEGAL_PERSON to listOf("法定代表人", "法人代表", "主要负责人", "执行事务合伙人"),
            LicenseFieldType.LICENSE_NO to
              listOf("许可证编号", "许可证号", "许可文件编号", "证书编号", "决定书文号"),
            LicenseFieldType.BUSINESS_PLACE to
              listOf("经营场所", "生产地址", "经营地址", "营业场所", "注册地址"),
          )
        val compactStopPattern =
          INLINE_STOP_LABELS
            .sortedByDescending { it.length }
            .joinToString("|") { Regex.escape(it) }

        for ((type, labels) in strictAliases) {
          if (result.valueFor(type).isNotBlank()) continue
          for (label in labels) {
            val pattern =
              Regex(
                """${Regex.escape(label)}\s*[:：=]?\s*([^\n\r;；]+?)(?=(?:$compactStopPattern)|[\n\r;；]|$)"""
              )
            val candidate = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (candidate.isNotEmpty() && !isUiNoiseToken(candidate) && !isStopOrFieldLabel(candidate)) {
              result = result.withIfBlank(type, candidate)
              break
            }
          }
        }

        if (result.expiryDate.isBlank()) {
          for (label in expiryLabels) {
            val pattern =
              Regex(
                """${Regex.escape(label)}\s*[:：=]?\s*([^\n\r;；]+?)(?=(?:$compactStopPattern)|[\n\r;；]|$)"""
              )
            val candidate = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (candidate.isNotEmpty() && !isUiNoiseToken(candidate) && !isStopOrFieldLabel(candidate)) {
              result = result.withExpiryIfBlank(candidate)
              break
            }
          }
        }
      }
    }

    return result
  }

  private fun parseUrlQueryParams(url: String): LicenseFields {
    return try {
      val rawQuery = URI(url).rawQuery ?: return LicenseFields()
      var result = LicenseFields()
      for (pair in rawQuery.split("&")) {
        val parts = pair.split("=", limit = 2)
        if (parts.size == 2) {
          val key = smartUrlDecode(parts[0])
          val value = smartUrlDecode(parts[1]).trim()
          if (value.isNotEmpty()) {
            result = result.applyKeyValue(key, value)
          }
        }
      }
      result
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
          "注册地址",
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
        normalized.contains("经营地址") ->
        LicenseFieldType.BUSINESS_PLACE

      else -> null
    }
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

  private fun isExpiryKey(rawKey: String): Boolean {
    val normalized =
      rawKey
        .replace(Regex("""[\s:：=*_\-()（）]+"""), "")
        .lowercase()
    if (normalized.isEmpty()) return false
    return normalized in
      setOf(
        "有效日期",
        "有效期至",
        "有效期",
        "有效期限",
        "有效截止日期",
        "截止日期",
        "到期日期",
        "失效日期",
        "validto",
        "validuntil",
        "expiredate",
        "expirydate",
        "validity",
        "yxqz",
        "yxqrq",
        "yxq",
      ) ||
      normalized.contains("有效日期") ||
      normalized.contains("有效期至") ||
      normalized.contains("有效期限") ||
      normalized.contains("有效期") ||
      normalized.contains("有效截止")
  }

  private fun isBusinessTermKey(rawKey: String): Boolean {
    val normalized =
      rawKey
        .replace(Regex("""[\s:：=*_\-()（）]+"""), "")
        .lowercase()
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
    val compact =
      text
        .trimEnd(':', '：', '=', ' ', '\t')
        .replace(Regex("""[\s:：=*_\-()（）]+"""), "")
        .lowercase()
    if (compact.isEmpty()) return false
    return matchFieldType(compact) != null ||
      isExpiryKey(compact) ||
      isBusinessTermKey(compact) ||
      compact in KNOWN_NON_TARGET_LABELS
  }

  private fun isUiNoiseToken(text: String): Boolean {
    val compact = text.replace(Regex("""[\s:：=*_]+"""), "")
    return compact in UI_NOISE_TOKENS
  }

  private fun LicenseFields.applyKeyValue(key: String, value: String): LicenseFields {
    if (isExpiryKey(key)) {
      return withExpiryIfBlank(value)
    }
    val type = matchFieldType(key) ?: return this
    return withIfBlank(type, value)
  }

  private fun LicenseFields.withExpiryIfBlank(value: String): LicenseFields {
    val cleaned = cleanFieldValue(value)
    if (cleaned.isEmpty() || isUiNoiseToken(cleaned) || isStopOrFieldLabel(cleaned)) return this
    return if (expiryDate.isBlank()) copy(expiryDate = cleaned) else this
  }

  private fun LicenseFields.withIfBlank(type: LicenseFieldType, value: String): LicenseFields {
    val cleaned = cleanFieldValue(value)
    if (cleaned.isEmpty() || isUiNoiseToken(cleaned) || isStopOrFieldLabel(cleaned)) return this
    return when (type) {
      LicenseFieldType.COMPANY_NAME -> if (companyName.isBlank()) copy(companyName = cleaned) else this
      LicenseFieldType.CREDIT_CODE -> if (creditCode.isBlank()) copy(creditCode = cleaned) else this
      LicenseFieldType.LEGAL_PERSON -> if (legalPerson.isBlank()) copy(legalPerson = cleaned) else this
      LicenseFieldType.LICENSE_NO -> if (licenseNo.isBlank()) copy(licenseNo = cleaned) else this
      LicenseFieldType.BUSINESS_PLACE ->
        if (businessPlace.isBlank()) copy(businessPlace = cleaned) else this
    }
  }

  companion object {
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
        "登记状态",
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
        "有效截止日期",
        "有效期限",
        "有效期至",
        "有效日期",
        "有效期",
        "截止日期",
        "到期日期",
        "失效日期",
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
        "登记状态",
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
