package com.example.model

/**
 * Represents a single field difference between the top-button (QR) extraction
 * and the bottom-button (screen/webpage text) extraction.
 */
data class FieldDiff(
  val label: String,
  val topValue: String,
  val bottomValue: String,
  val isExpiryDate: Boolean = false,
  val isCertificateStatus: Boolean = false,
) {
  val isVerificationOnly: Boolean
    get() = isExpiryDate || isCertificateStatus
}

data class LicenseComparisonResult(
  val topFields: LicenseFields,
  val bottomFields: LicenseFields,
  val diffs: List<FieldDiff>,
  val sourceLabel: String,
  val comparedAtMs: Long = System.currentTimeMillis(),
) {
  val isConsistent: Boolean
    get() = diffs.isEmpty()

  // Expiry date and certificate status are checked for differences (triggers red flash) but never copied
  val copyableDiffs: List<FieldDiff>
    get() = diffs.filter { !it.isVerificationOnly && it.bottomValue.isNotBlank() }
}

/**
 * Compares the 5 copyable license fields plus expiryDate and certificateStatus between
 * the top-button scan result and the bottom-button DOM/text extraction result.
 */
object LicenseFieldComparator {

  fun compare(
    top: LicenseFields,
    bottom: LicenseFields,
    sourceLabel: String = "屏幕文本",
  ): LicenseComparisonResult {
    val diffs = mutableListOf<FieldDiff>()

    for (type in LicenseFieldType.entries) {
      val topVal = top.valueFor(type).trim()
      val bottomVal = bottom.valueFor(type).trim()
      if (bottomVal.isNotBlank() && normalizeText(topVal) != normalizeText(bottomVal)) {
        diffs +=
          FieldDiff(
            label = type.label,
            topValue = topVal,
            bottomValue = bottomVal,
            isExpiryDate = false,
          )
      }
    }

    val topExpiry = top.expiryDate.trim()
    val bottomExpiry = bottom.expiryDate.trim()
    if (bottomExpiry.isNotBlank() && !isSameExpiryDate(topExpiry, bottomExpiry)) {
      diffs +=
        FieldDiff(
          label = "有效日期",
          topValue = topExpiry,
          bottomValue = bottomExpiry,
          isExpiryDate = true,
        )
    }

    val topStatus = top.certificateStatus.trim()
    val bottomStatus = bottom.certificateStatus.trim()
    if (bottomStatus.isNotBlank() && normalizeText(topStatus) != normalizeText(bottomStatus)) {
      diffs +=
        FieldDiff(
          label = "证书状态",
          topValue = topStatus,
          bottomValue = bottomStatus,
          isCertificateStatus = true,
        )
    }

    return LicenseComparisonResult(
      topFields = top,
      bottomFields = bottom,
      diffs = diffs,
      sourceLabel = sourceLabel,
    )
  }

  private fun isSameExpiryDate(topRaw: String, bottomRaw: String): Boolean {
    if (topRaw.isBlank()) return false
    val normTop = normalizeText(topRaw)
    val normBottom = normalizeText(bottomRaw)
    if (normTop == normBottom) return true

    val topLongTerm = isLongTerm(normTop)
    val bottomLongTerm = isLongTerm(normBottom)
    if (topLongTerm && bottomLongTerm) return true

    val topEnd = LicenseFields.parseExpiryEndDate(topRaw)
    val bottomEnd = LicenseFields.parseExpiryEndDate(bottomRaw)
    if (topEnd != null && bottomEnd != null) {
      return topEnd == bottomEnd
    }
    return false
  }

  private fun isLongTerm(normalized: String): Boolean =
    normalized.contains("长期") || normalized.contains("永久") || normalized.contains("无固定期限")

  internal fun normalizeText(value: String): String =
    value
      .replace("\u200B", "")
      .replace("\uFEFF", "")
      .replace('\u00A0', ' ')
      .replace('\u3000', ' ')
      .replace(Regex("""\s+"""), "")
      .replace("（", "(")
      .replace("）", ")")
      .replace("：", ":")
      .trim()
}
