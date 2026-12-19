package com.example

import com.example.data.LicenseExtractionHub
import com.example.model.LicenseFieldComparator
import com.example.model.LicenseFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseFieldComparatorTest {

  @Test
  fun `identical fields with minor whitespace or date format differences are consistent`() {
    val top =
      LicenseFields(
        companyName = "北京示例科技有限公司",
        creditCode = "91110108MA01234567",
        legalPerson = "张三",
        licenseNo = "JY11108010001234",
        businessPlace = "北京市海淀区中关村大街1号",
        expiryDate = "2021年05月01日至2028年04月30日",
      )
    val bottom =
      LicenseFields(
        companyName = "北京示例科技有限公司 ",
        creditCode = "91110108MA01234567",
        legalPerson = "张 三",
        licenseNo = "JY11108010001234",
        businessPlace = "北京市海淀区中关村大街1号",
        expiryDate = "2028-04-30",
      )

    val result = LicenseFieldComparator.compare(top, bottom)
    assertTrue(result.isConsistent)
    assertTrue(result.diffs.isEmpty())
    assertTrue(result.copyableDiffs.isEmpty())
  }

  @Test
  fun `different copyable fields are reported and included in copyableDiffs`() {
    val top =
      LicenseFields(
        companyName = "旧企业名称",
        creditCode = "91110108MA01234567",
        legalPerson = "张三",
        licenseNo = "JY11108010001234",
        businessPlace = "旧地址1号",
      )
    val bottom =
      LicenseFields(
        companyName = "新企业名称",
        creditCode = "91110108MA01234567",
        legalPerson = "张三",
        licenseNo = "JY11108010001234",
        businessPlace = "新地址2号",
      )

    val result = LicenseFieldComparator.compare(top, bottom)
    assertFalse(result.isConsistent)
    assertEquals(2, result.diffs.size)
    assertEquals(listOf("企业名称", "经营场所"), result.copyableDiffs.map { it.label })
    assertEquals(listOf("新企业名称", "新地址2号"), result.copyableDiffs.map { it.bottomValue })
  }

  @Test
  fun `different expiry date marks inconsistent but excludes expiry from copyableDiffs`() {
    val top = LicenseFields(companyName = "示例企业", expiryDate = "2025-06-30")
    val bottom = LicenseFields(companyName = "示例企业", expiryDate = "2029-12-31")

    val result = LicenseFieldComparator.compare(top, bottom)
    assertFalse(result.isConsistent)
    assertEquals(1, result.diffs.size)
    assertTrue(result.diffs[0].isExpiryDate)
    assertTrue(result.copyableDiffs.isEmpty())
  }

  @Test
  fun `blank field in bottom extraction does not trigger false mismatch`() {
    val top = LicenseFields(companyName = "示例企业", legalPerson = "张三")
    val bottom = LicenseFields(companyName = "示例企业")

    val result = LicenseFieldComparator.compare(top, bottom)
    assertTrue(result.isConsistent)
  }

  @Test
  fun `resetVerificationState clears top, bottom, comparison, and red pinned flags`() {
    val fields = LicenseFields(companyName = "示例企业", expiryDate = "2020-01-01")
    LicenseExtractionHub.recordTopExtraction(
      fields = fields,
      rawQr = "https://example.com",
      sourceType = "浮窗网页提取",
      isExpired = true,
    )
    LicenseExtractionHub.recordComparison(
      LicenseFieldComparator.compare(fields, LicenseFields(companyName = "另一家企业"))
    )
    LicenseExtractionHub.setOverlayStatus("测试状态")

    assertTrue(LicenseExtractionHub.state.value.topButtonRedPinned)
    assertTrue(LicenseExtractionHub.state.value.bottomButtonRedPinned)

    LicenseExtractionHub.resetVerificationState()
    val after = LicenseExtractionHub.state.value
    assertEquals(null, after.lastTopFields)
    assertEquals(null, after.lastBottomDirectFields)
    assertEquals(null, after.lastTopRawQr)
    assertEquals(null, after.lastComparison)
    assertEquals(null, after.lastOverlayStatus)
    assertFalse(after.topButtonRedPinned)
    assertFalse(after.bottomButtonRedPinned)
    assertFalse(after.bottomButtonGreenPinned)
    assertTrue(after.resetNonce > 0L)
  }

  @Test
  fun `consistent comparison sets bottomButtonGreenPinned and clears red flag`() {
    val fields = LicenseFields(companyName = "示例企业", creditCode = "91110108MA01234567")
    LicenseExtractionHub.recordTopExtraction(
      fields = fields,
      rawQr = "https://example.com",
      sourceType = "单次扫图提取",
      isExpired = false,
    )

    LicenseExtractionHub.recordComparison(LicenseFieldComparator.compare(fields, fields))
    val consistentState = LicenseExtractionHub.state.value
    assertTrue(consistentState.bottomButtonGreenPinned)
    assertFalse(consistentState.bottomButtonRedPinned)

    LicenseExtractionHub.recordComparison(
      LicenseFieldComparator.compare(fields, LicenseFields(companyName = "不同企业"))
    )
    val diffState = LicenseExtractionHub.state.value
    assertFalse(diffState.bottomButtonGreenPinned)
    assertTrue(diffState.bottomButtonRedPinned)

    LicenseExtractionHub.resetVerificationState()
    assertFalse(LicenseExtractionHub.state.value.bottomButtonGreenPinned)
    assertFalse(LicenseExtractionHub.state.value.bottomButtonRedPinned)
  }

  @Test
  fun `different certificate status marks inconsistent but excludes status from copyableDiffs`() {
    val top = LicenseFields(companyName = "示例企业", certificateStatus = "有效")
    val bottom = LicenseFields(companyName = "示例企业", certificateStatus = "注销")

    val result = LicenseFieldComparator.compare(top, bottom)
    assertFalse(result.isConsistent)
    assertEquals(1, result.diffs.size)
    assertTrue(result.diffs[0].isCertificateStatus)
    assertTrue(result.diffs[0].isVerificationOnly)
    assertTrue(result.copyableDiffs.isEmpty())
  }
}
