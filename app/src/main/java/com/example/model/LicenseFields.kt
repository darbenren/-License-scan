package com.example.model

import java.time.LocalDate

enum class LicenseFieldType(val order: Int, val label: String) {
  COMPANY_NAME(0, "企业名称"),
  CREDIT_CODE(1, "统一社会信用代码"),
  LEGAL_PERSON(2, "法定代表人"),
  LICENSE_NO(3, "许可证编号"),
  BUSINESS_PLACE(4, "经营场所"),
}

sealed interface ExpiryCheckStatus {
  data class Expired(val endDate: LocalDate) : ExpiryCheckStatus

  data class Valid(val endDate: LocalDate) : ExpiryCheckStatus

  data object LongTerm : ExpiryCheckStatus

  data object Unknown : ExpiryCheckStatus

  data object Missing : ExpiryCheckStatus
}

sealed interface CertificateCheckStatus {
  data class Abnormal(val rawText: String) : CertificateCheckStatus

  data class Normal(val rawText: String) : CertificateCheckStatus

  data class Other(val rawText: String) : CertificateCheckStatus

  data object Missing : CertificateCheckStatus
}

data class LicenseFieldItem(
  val type: LicenseFieldType,
  val value: String,
) {
  val label: String
    get() = type.label

  val orderNumber: Int
    get() = type.order + 1

  val isBlank: Boolean
    get() = value.isBlank()
}

data class LicenseFields(
  val companyName: String = "",
  val creditCode: String = "",
  val legalPerson: String = "",
  val licenseNo: String = "",
  val businessPlace: String = "",
  // Checked against system date only; intentionally excluded from orderedItems() and clipboard copy
  val expiryDate: String = "",
  // Checked for abnormal certificate status only; excluded from orderedItems() and clipboard copy
  val certificateStatus: String = "",
) {
  fun orderedItems(): List<LicenseFieldItem> =
    listOf(
      LicenseFieldItem(LicenseFieldType.COMPANY_NAME, companyName.trim()),
      LicenseFieldItem(LicenseFieldType.CREDIT_CODE, creditCode.trim()),
      LicenseFieldItem(LicenseFieldType.LEGAL_PERSON, legalPerson.trim()),
      LicenseFieldItem(LicenseFieldType.LICENSE_NO, licenseNo.trim()),
      LicenseFieldItem(LicenseFieldType.BUSINESS_PLACE, businessPlace.trim()),
    )

  val extractedCount: Int
    get() = orderedItems().count { it.value.isNotBlank() }

  val isAllExtracted: Boolean
    get() = extractedCount == 5

  val hasAnyField: Boolean
    get() = extractedCount > 0

  val hasAnyData: Boolean
    get() = hasAnyField || expiryDate.isNotBlank() || certificateStatus.isNotBlank()

  fun checkExpiryStatus(today: LocalDate = LocalDate.now()): ExpiryCheckStatus {
    val raw = expiryDate.trim()
    if (raw.isEmpty()) return ExpiryCheckStatus.Missing
    if (raw.contains("长期") || raw.contains("永久") || raw.contains("无固定期限")) {
      return ExpiryCheckStatus.LongTerm
    }
    val endDate = parseExpiryEndDate(raw) ?: return ExpiryCheckStatus.Unknown
    return if (endDate.isBefore(today)) {
      ExpiryCheckStatus.Expired(endDate)
    } else {
      ExpiryCheckStatus.Valid(endDate)
    }
  }

  fun checkCertificateStatus(): CertificateCheckStatus {
    val raw = certificateStatus.trim()
    if (raw.isEmpty()) return CertificateCheckStatus.Missing
    val lower = raw.lowercase()
    if (ABNORMAL_STATUS_KEYWORDS.any { lower.contains(it) }) {
      return CertificateCheckStatus.Abnormal(raw)
    }
    if (NORMAL_STATUS_KEYWORDS.any { lower.contains(it) }) {
      return CertificateCheckStatus.Normal(raw)
    }
    return CertificateCheckStatus.Other(raw)
  }

  fun hasVerificationAlert(today: LocalDate = LocalDate.now()): Boolean =
    checkExpiryStatus(today) is ExpiryCheckStatus.Expired ||
      checkCertificateStatus() is CertificateCheckStatus.Abnormal

  fun valueFor(type: LicenseFieldType): String =
    when (type) {
      LicenseFieldType.COMPANY_NAME -> companyName
      LicenseFieldType.CREDIT_CODE -> creditCode
      LicenseFieldType.LEGAL_PERSON -> legalPerson
      LicenseFieldType.LICENSE_NO -> licenseNo
      LicenseFieldType.BUSINESS_PLACE -> businessPlace
    }

  fun mergeMissingFrom(fallback: LicenseFields): LicenseFields =
    LicenseFields(
      companyName = companyName.ifBlank { fallback.companyName },
      creditCode = creditCode.ifBlank { fallback.creditCode },
      legalPerson = legalPerson.ifBlank { fallback.legalPerson },
      licenseNo = licenseNo.ifBlank { fallback.licenseNo },
      businessPlace = businessPlace.ifBlank { fallback.businessPlace },
      expiryDate = expiryDate.ifBlank { fallback.expiryDate },
      certificateStatus = certificateStatus.ifBlank { fallback.certificateStatus },
    )

  companion object {
    private val ABNORMAL_STATUS_KEYWORDS =
      listOf(
        "注销",
        "吊销",
        "撤销",
        "撤回",
        "作废",
        "失效",
        "无效",
        "过期",
        "临期",
        "即将过期",
        "冻结",
        "停业",
        "停产",
        "歇业",
        "暂停",
        "暂扣",
        "异常",
        "非正常",
        "终止",
        "清算",
        "除名",
        "迁出",
        "列入",
        "责令",
        "expired",
        "invalid",
        "revoked",
        "cancelled",
        "canceled",
        "suspended",
        "abnormal",
        "terminated",
        "inactive",
      )

    private val NORMAL_STATUS_KEYWORDS =
      listOf(
        "有效",
        "正常",
        "存续",
        "在业",
        "在营",
        "开业",
        "valid",
        "active",
        "normal",
      )

    private val DATE_SEPARATOR_REGEX =
      Regex("""(\d{4})\s*[年\-/.]\s*(\d{1,2})\s*[月\-/.]\s*(\d{1,2})\s*日?""")
    private val COMPACT_DATE_REGEX = Regex("""(?<!\d)(20\d{2})(\d{2})(\d{2})(?!\d)""")

    /**
     * Extracts the expiration (end) date from single dates or ranges like
     * "2021年05月01日至2026年04月30日" or "2021-05-01 ~ 2026-04-30".
     */
    fun parseExpiryEndDate(raw: String): LocalDate? {
      val delimitedMatches =
        DATE_SEPARATOR_REGEX
          .findAll(raw)
          .mapNotNull { match ->
            val y = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val m = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val d = match.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            runCatching { LocalDate.of(y, m, d) }.getOrNull()
          }
          .toList()
      if (delimitedMatches.isNotEmpty()) {
        return delimitedMatches.last()
      }

      val compactMatches =
        COMPACT_DATE_REGEX
          .findAll(raw)
          .mapNotNull { match ->
            val y = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val m = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val d = match.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            runCatching { LocalDate.of(y, m, d) }.getOrNull()
          }
          .toList()
      return compactMatches.lastOrNull()
    }
  }
}
