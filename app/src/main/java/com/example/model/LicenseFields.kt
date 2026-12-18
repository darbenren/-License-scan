package com.example.model

enum class LicenseFieldType(val order: Int, val label: String) {
  COMPANY_NAME(0, "企业名称"),
  CREDIT_CODE(1, "统一社会信用代码"),
  LEGAL_PERSON(2, "法定代表人"),
  PERSON_IN_CHARGE(3, "负责人"),
  LICENSE_NO(4, "许可证编号"),
  BUSINESS_PLACE(5, "经营场所"),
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
  val personInCharge: String = "",
  val licenseNo: String = "",
  val businessPlace: String = "",
) {
  fun orderedItems(): List<LicenseFieldItem> =
    listOf(
      LicenseFieldItem(LicenseFieldType.COMPANY_NAME, companyName.trim()),
      LicenseFieldItem(LicenseFieldType.CREDIT_CODE, creditCode.trim()),
      LicenseFieldItem(LicenseFieldType.LEGAL_PERSON, legalPerson.trim()),
      LicenseFieldItem(LicenseFieldType.PERSON_IN_CHARGE, personInCharge.trim()),
      LicenseFieldItem(LicenseFieldType.LICENSE_NO, licenseNo.trim()),
      LicenseFieldItem(LicenseFieldType.BUSINESS_PLACE, businessPlace.trim()),
    )

  val extractedCount: Int
    get() = orderedItems().count { it.value.isNotBlank() }

  val isAllExtracted: Boolean
    get() = extractedCount == 6

  val hasAnyField: Boolean
    get() = extractedCount > 0

  fun valueFor(type: LicenseFieldType): String =
    when (type) {
      LicenseFieldType.COMPANY_NAME -> companyName
      LicenseFieldType.CREDIT_CODE -> creditCode
      LicenseFieldType.LEGAL_PERSON -> legalPerson
      LicenseFieldType.PERSON_IN_CHARGE -> personInCharge
      LicenseFieldType.LICENSE_NO -> licenseNo
      LicenseFieldType.BUSINESS_PLACE -> businessPlace
    }

  fun mergeMissingFrom(fallback: LicenseFields): LicenseFields =
    LicenseFields(
      companyName = companyName.ifBlank { fallback.companyName },
      creditCode = creditCode.ifBlank { fallback.creditCode },
      legalPerson = legalPerson.ifBlank { fallback.legalPerson },
      personInCharge = personInCharge.ifBlank { fallback.personInCharge },
      licenseNo = licenseNo.ifBlank { fallback.licenseNo },
      businessPlace = businessPlace.ifBlank { fallback.businessPlace },
    )
}
