package com.example

import com.example.data.LicenseFieldParser
import com.example.data.ParseResult
import com.example.model.CertificateCheckStatus
import com.example.model.ExpiryCheckStatus
import com.example.model.LicenseFieldType
import com.example.model.LicenseFields
import java.net.URLEncoder
import java.nio.charset.Charset
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LicenseFieldParserTest {

  private val parser = LicenseFieldParser()

  @Test
  fun `parse Chinese JSON extracts all five fields in exact order`() = runTest {
    val json =
      """
      {
        "经营场所": "北京市海淀区中关村大街1号",
        "许可证编号": "JY11108010001234",
        "负责人": "李四",
        "法定代表人": "张三",
        "统一社会信用代码": "91110108MA01234567",
        "企业名称": "北京示例科技有限公司"
      }
      """.trimIndent()

    val result = parser.parseQrContent(json)
    assertTrue(result is ParseResult.Success)
    val fields = (result as ParseResult.Success).fields
    assertTrue(fields.isAllExtracted)

    val ordered = fields.orderedItems()
    assertEquals(
      listOf(
        LicenseFieldType.COMPANY_NAME,
        LicenseFieldType.CREDIT_CODE,
        LicenseFieldType.LEGAL_PERSON,
        LicenseFieldType.LICENSE_NO,
        LicenseFieldType.BUSINESS_PLACE,
      ),
      ordered.map { it.type },
    )
    assertEquals("北京示例科技有限公司", ordered[0].value)
    assertEquals("91110108MA01234567", ordered[1].value)
    // Legal person or person in charge maps to the merged legalPerson field
    assertTrue(ordered[2].value == "张三" || ordered[2].value == "李四")
    assertEquals("JY11108010001234", ordered[3].value)
    assertEquals("北京市海淀区中关村大街1号", ordered[4].value)
  }

  @Test
  fun `parse nested JSON with English alias keys`() = runTest {
    val json =
      """
      {
        "code": 200,
        "data": {
          "companyName": "上海示范餐饮有限公司",
          "creditCode": "91310115MA09876543",
          "legalPerson": "王五",
          "licenseNo": "SC10131011500001",
          "businessPlace": "上海市浦东新区陆家嘴环路100号"
        }
      }
      """.trimIndent()

    val result = parser.parseQrContent(json)
    assertTrue(result is ParseResult.Success)
    val fields = (result as ParseResult.Success).fields
    assertTrue(fields.isAllExtracted)
    assertEquals("上海示范餐饮有限公司", fields.companyName)
    assertEquals("91310115MA09876543", fields.creditCode)
    assertEquals("王五", fields.legalPerson)
    assertEquals("SC10131011500001", fields.licenseNo)
    assertEquals("上海市浦东新区陆家嘴环路100号", fields.businessPlace)
  }

  @Test
  fun `person in charge merges into legal person and operator name maps to company name`() = runTest {
    val json =
      """
      {
        "经营者名称": "幸福小吃店",
        "统一社会信用代码": "92310101MA00011122",
        "负责人": "周八",
        "许可证编号": "JY23101010001234",
        "经营场所": "上海市黄浦区南京路10号"
      }
      """.trimIndent()

    val result = parser.parseQrContent(json)
    assertTrue(result is ParseResult.Success)
    val fields = (result as ParseResult.Success).fields
    assertTrue(fields.isAllExtracted)
    assertEquals("幸福小吃店", fields.companyName)
    assertEquals("周八", fields.legalPerson)
  }

  @Test
  fun `extract fields from HTML table response body`() {
    val html =
      """
      <html><body><table>
        <tr><th>企业名称</th><td>深圳测试商贸有限公司</td></tr>
        <tr><th>统一社会信用代码</th><td>91440300MA5ABCDEFG</td></tr>
        <tr><th>法定代表人</th><td>陈七</td></tr>
        <tr><th>许可证编号</th><td>JY24403000009999</td></tr>
        <tr><th>经营场所</th><td>深圳市南山区科技园南区</td></tr>
      </table></body></html>
      """.trimIndent()

    val fields = parser.extractFromResponseBody(html)
    assertTrue(fields.isAllExtracted)
    assertEquals("深圳测试商贸有限公司", fields.companyName)
    assertEquals("91440300MA5ABCDEFG", fields.creditCode)
    assertEquals("陈七", fields.legalPerson)
    assertEquals("JY24403000009999", fields.licenseNo)
    assertEquals("深圳市南山区科技园南区", fields.businessPlace)
  }

  @Test
  fun `isHttpUrl allows only http and https schemes`() {
    assertTrue(parser.isHttpUrl("http://example.com/license?id=1"))
    assertTrue(parser.isHttpUrl("https://example.gov.cn/cert/123"))
    assertFalse(parser.isHttpUrl("javascript:alert(1)"))
    assertFalse(parser.isHttpUrl("file:///etc/passwd"))
    assertFalse(parser.isHttpUrl("not a url"))
  }

  @Test
  fun `parse unrelated text returns EmptyFields`() = runTest {
    val result = parser.parseQrContent("hello world 123456")
    assertTrue(result is ParseResult.EmptyFields)
  }

  @Test
  fun `mergeMissingFrom fills only blank fields`() {
    val primary = LicenseFields(companyName = "主企业", legalPerson = "张三")
    val fallback = LicenseFields(companyName = "备企业", creditCode = "9111", legalPerson = "李四")
    val merged = primary.mergeMissingFrom(fallback)
    assertEquals("主企业", merged.companyName)
    assertEquals("9111", merged.creditCode)
    assertEquals("张三", merged.legalPerson)
  }

  @Test
  fun `extractFromRenderedWebSnapshot handles dynamic DOM pairs and two-line text`() {
    val snapshot =
      """
      {
        "text": "电子营业执照公示\n企业名称\n杭州云端测试有限公司\n统一社会信用代码\n91330100MA2ZZZZZZZ\n法定代表人\n孙九\n许可证编号\nJY13301000008888\n经营场所\n浙江省杭州市西湖区文三路100号",
        "pairs": [
          ["企业名称", "杭州云端测试有限公司"],
          ["许可证编号", "JY13301000008888"]
        ]
      }
      """.trimIndent()

    val (fields, _) = parser.extractFromRenderedWebSnapshot(snapshot)
    assertTrue(fields.isAllExtracted)
    assertEquals("杭州云端测试有限公司", fields.companyName)
    assertEquals("91330100MA2ZZZZZZZ", fields.creditCode)
    assertEquals("孙九", fields.legalPerson)
    assertEquals("JY13301000008888", fields.licenseNo)
    assertEquals("浙江省杭州市西湖区文三路100号", fields.businessPlace)
  }

  @Test
  fun `producer name maps to company name field`() = runTest {
    val json =
      """
      {
        "生产者名称": "江苏示例食品有限公司",
        "统一社会信用代码": "91320100MA12345678",
        "法定代表人": "赵一",
        "许可证编号": "SC10132010000123",
        "经营场所": "江苏省南京市江宁区"
      }
      """.trimIndent()

    val result = parser.parseQrContent(json)
    assertTrue(result is ParseResult.Success)
    val fields = (result as ParseResult.Success).fields
    assertEquals("江苏示例食品有限公司", fields.companyName)
  }

  @Test
  fun `decodeResponseBytes handles GBK Chinese HTML without charset header`() {
    val gbkHtml = "<html><body>企业名称：山东示例食品厂</body></html>"
    val bytes = gbkHtml.toByteArray(Charset.forName("GB18030"))
    val decoded = parser.decodeResponseBytes(bytes, headerCharset = null)
    assertTrue(decoded.contains("企业名称：山东示例食品厂"))
  }

  @Test
  fun `decodeHtmlEntities handles decimal and hex numeric entities`() {
    assertEquals("企业", parser.decodeHtmlEntities("&#20225;&#x4e1a;"))
  }

  @Test
  fun `smartUrlDecode handles GBK percent-encoded Chinese query params`() {
    val encoded = URLEncoder.encode("北京示例", "GB18030")
    assertEquals("北京示例", parser.smartUrlDecode(encoded))
  }

  @Test
  fun `malformed JSON snapshot returns empty instead of escaped garbage`() {
    val (fields, text) = parser.extractFromRenderedWebSnapshot("""{\"text\":\"broken\"""")
    assertFalse(fields.hasAnyField)
    assertEquals("", text)
  }

  @Test
  fun `production address maps to business place while domicile is excluded`() = runTest {
    val json =
      """
      {
        "生产者名称": "广东示例食品有限公司",
        "住所": "广东省广州市越秀区旧址1号",
        "生产地址": "广东省佛山市南海区工厂路88号"
      }
      """.trimIndent()
    val result = parser.parseQrContent(json)
    assertTrue(result is ParseResult.Success)
    assertEquals("广东省佛山市南海区工厂路88号", (result as ParseResult.Success).fields.businessPlace)

    val domicileOnly =
      """
      {
        "企业名称": "测试企业",
        "住所": "北京市东城区测试路10号"
      }
      """.trimIndent()
    val domicileResult = parser.parseQrContent(domicileOnly)
    assertTrue(domicileResult is ParseResult.Success)
    assertEquals("", (domicileResult as ParseResult.Success).fields.businessPlace)
  }

  @Test
  fun `expiry date is extracted separately and excluded from orderedItems`() = runTest {
    val json =
      """
      {
        "企业名称": "测试食品厂",
        "有效日期": "2021年05月01日至2023年04月30日"
      }
      """.trimIndent()

    val result = parser.parseQrContent(json)
    assertTrue(result is ParseResult.Success)
    val fields = (result as ParseResult.Success).fields
    assertEquals("2021年05月01日至2023年04月30日", fields.expiryDate)
    assertEquals(5, fields.orderedItems().size)
    assertFalse(fields.orderedItems().any { it.value.contains("2023") })

    val status = fields.checkExpiryStatus(LocalDate.of(2026, 12, 18))
    assertEquals(ExpiryCheckStatus.Expired(LocalDate.of(2023, 4, 30)), status)
  }

  @Test
  fun `checkExpiryStatus detects valid, expired, long term, and missing dates`() {
    val today = LocalDate.of(2026, 12, 18)

    assertEquals(
      ExpiryCheckStatus.Expired(LocalDate.of(2026, 12, 17)),
      LicenseFields(expiryDate = "2026-12-17").checkExpiryStatus(today),
    )
    assertEquals(
      ExpiryCheckStatus.Valid(LocalDate.of(2026, 12, 18)),
      LicenseFields(expiryDate = "2026-12-18").checkExpiryStatus(today),
    )
    assertEquals(
      ExpiryCheckStatus.Valid(LocalDate.of(2030, 1, 1)),
      LicenseFields(expiryDate = "2030/01/01").checkExpiryStatus(today),
    )
    assertEquals(
      ExpiryCheckStatus.LongTerm,
      LicenseFields(expiryDate = "长期").checkExpiryStatus(today),
    )
    assertEquals(
      ExpiryCheckStatus.Missing,
      LicenseFields(expiryDate = " ").checkExpiryStatus(today),
    )
  }

  @Test
  fun `two-line H5 snapshot extracts expiry date without confusing adjacent labels`() {
    val snapshot =
      """
      {
        "text": "企业名称\n杭州测试有限公司\n有效期至\n2025年06月30日\n许可证编号\nSC10133010000123",
        "pairs": []
      }
      """.trimIndent()

    val (fields, _) = parser.extractFromRenderedWebSnapshot(snapshot)
    assertEquals("杭州测试有限公司", fields.companyName)
    assertEquals("2025年06月30日", fields.expiryDate)
    assertEquals("SC10133010000123", fields.licenseNo)
    assertEquals(
      ExpiryCheckStatus.Expired(LocalDate.of(2025, 6, 30)),
      fields.checkExpiryStatus(LocalDate.of(2026, 12, 18)),
    )
  }

  @Test
  fun `validity period labels including composite forms extract to expiryDate`() = runTest {
    val exactResult = parser.parseQrContent("""{"有效期":"2028-09-30"}""")
    assertTrue(exactResult is ParseResult.Success)
    assertEquals("2028-09-30", (exactResult as ParseResult.Success).fields.expiryDate)

    val compositeResult = parser.parseQrContent("""{"许可证有效期":"2024年01月01日至2025年01月01日"}""")
    assertTrue(compositeResult is ParseResult.Success)
    val compositeFields = (compositeResult as ParseResult.Success).fields
    assertEquals("2024年01月01日至2025年01月01日", compositeFields.expiryDate)
    assertEquals(
      ExpiryCheckStatus.Expired(LocalDate.of(2025, 1, 1)),
      compositeFields.checkExpiryStatus(LocalDate.of(2026, 12, 18)),
    )
  }

  @Test
  fun `extractFromLinesAndPairs extracts screen UI tree text and expiry date`() {
    val lines =
      listOf(
        "食品经营许可证详情",
        "经营者名称",
        "上海示范快餐店",
        "负责人",
        "王六",
        "有效期",
        "2022-01-01至2024-12-31",
        "住所",
        "不应提取的住所",
        "生产地址",
        "上海市徐汇区测试路99号",
      )
    val pairs =
      listOf(
        "统一社会信用代码" to "91310104MA12345678",
        "许可证编号" to "JY23101040009999",
      )

    val fields = parser.extractFromLinesAndPairs(lines, pairs)
    assertTrue(fields.isAllExtracted)
    assertEquals("上海示范快餐店", fields.companyName)
    assertEquals("91310104MA12345678", fields.creditCode)
    assertEquals("王六", fields.legalPerson)
    assertEquals("JY23101040009999", fields.licenseNo)
    assertEquals("上海市徐汇区测试路99号", fields.businessPlace)
    assertEquals("2022-01-01至2024-12-31", fields.expiryDate)
    assertEquals(
      ExpiryCheckStatus.Expired(LocalDate.of(2024, 12, 31)),
      fields.checkExpiryStatus(LocalDate.of(2026, 12, 18)),
    )
  }

  @Test
  fun `qichacha mini program noise tokens and business term fallback extract cleanly`() {
    val lines =
      listOf(
        "企业名称",
        "复制",
        "深圳企查查示例科技有限公司",
        "统一社会信用代码",
        "复制",
        "91440300MA5ZZZZZZZ",
        "执行事务合伙人",
        "赵七",
        "营业期限",
        "2020-01-01至2025-01-01",
        "注册地址",
        "展开",
        "深圳市福田区示例大厦8楼",
      )

    val fields = parser.extractFromLinesAndPairs(lines, emptyList())
    assertEquals("深圳企查查示例科技有限公司", fields.companyName)
    assertEquals("91440300MA5ZZZZZZZ", fields.creditCode)
    assertEquals("赵七", fields.legalPerson)
    assertEquals("深圳市福田区示例大厦8楼", fields.businessPlace)
    assertEquals("2020-01-01至2025-01-01", fields.expiryDate)
    assertEquals(
      ExpiryCheckStatus.Expired(LocalDate.of(2025, 1, 1)),
      fields.checkExpiryStatus(LocalDate.of(2026, 12, 18)),
    )
  }

  @Test
  fun `concatenated domicile business place and main business format extract exact business place`() =
    runTest {
      val text =
        "住所浙江省杭州市西湖区三墩镇申花路796号紫金港国际饭店第【1】层【118】室" +
          "经营场所浙江省杭州市西湖区三墩镇申花路796号紫金港国际饭店第【1】层【118】室" +
          "主体业态餐饮服务经营者"
      val result = parser.parseQrContent(text)
      assertTrue(result is ParseResult.Success)
      assertEquals(
        "浙江省杭州市西湖区三墩镇申花路796号紫金港国际饭店第【1】层【118】室",
        (result as ParseResult.Success).fields.businessPlace,
      )
    }

  @Test
  fun `duplicate address across domicile and business place never captures 主体业态`() {
    val address = "浙江省杭州市西湖区三墩镇申花路796号紫金港国际饭店第【1】层【118】室"
    val withDuplicate =
      listOf("住所", address, "经营场所", address, "主体业态", "餐饮服务经营者")
    assertEquals(address, parser.extractFromLinesAndPairs(withDuplicate, emptyList()).businessPlace)

    val missingValueBeforeNextLabel =
      listOf("住所", address, "经营场所", "主体业态", "餐饮服务经营者")
    assertEquals(
      "",
      parser.extractFromLinesAndPairs(missingValueBeforeNextLabel, emptyList()).businessPlace,
    )
  }

  @Test
  fun `expiry end date labels beat generic and strictly ignore start date labels`() = runTest {
    val lines =
      listOf(
        "企业名称",
        "杭州测试食品有限公司",
        "有效日期起",
        "2021-01-01",
        "有效日期至",
        "2028-12-31",
      )
    val parsedLines = parser.extractFromLinesAndPairs(lines, emptyList())
    assertEquals("2028-12-31", parsedLines.expiryDate)

    val startOnly = listOf("有效日期起", "2021-01-01", "有效期起", "2021-02-01")
    assertEquals("", parser.extractFromLinesAndPairs(startOnly, emptyList()).expiryDate)

    val inline = "有效日期起：2021年01月01日 有效期至：2029年06月30日"
    val inlineResult = parser.parseQrContent(inline)
    assertTrue(inlineResult is ParseResult.Success)
    assertEquals("2029年06月30日", (inlineResult as ParseResult.Success).fields.expiryDate)

    val json = """{"有效期":"2021-01-01","有效日期起":"2020-01-01","有效日期至":"2027-05-01"}"""
    val jsonResult = parser.parseQrContent(json)
    assertTrue(jsonResult is ParseResult.Success)
    assertEquals("2027-05-01", (jsonResult as ParseResult.Success).fields.expiryDate)
  }

  @Test
  fun `registered address acts only as fallback when no primary business place exists`() = runTest {
    val bothJson =
      """
      {
        "注册地址": "浙江省杭州市注册路1号",
        "经营场所": "浙江省杭州市实际经营路88号"
      }
      """.trimIndent()
    val bothResult = parser.parseQrContent(bothJson)
    assertTrue(bothResult is ParseResult.Success)
    assertEquals(
      "浙江省杭州市实际经营路88号",
      (bothResult as ParseResult.Success).fields.businessPlace,
    )

    val fallbackOnlyJson =
      """
      {
        "住所": "浙江省杭州市住所路99号",
        "注册地址": "浙江省杭州市注册路1号"
      }
      """.trimIndent()
    val fallbackResult = parser.parseQrContent(fallbackOnlyJson)
    assertTrue(fallbackResult is ParseResult.Success)
    assertEquals(
      "浙江省杭州市注册路1号",
      (fallbackResult as ParseResult.Success).fields.businessPlace,
    )
  }

  @Test
  fun `certificate status extracts separately and flags abnormal statuses`() = runTest {
    val normalJson = """{"企业名称":"正常企业","证书状态":"有效"}"""
    val normalResult = parser.parseQrContent(normalJson)
    assertTrue(normalResult is ParseResult.Success)
    val normalFields = (normalResult as ParseResult.Success).fields
    assertEquals("有效", normalFields.certificateStatus)
    assertEquals(CertificateCheckStatus.Normal("有效"), normalFields.checkCertificateStatus())
    assertFalse(normalFields.hasVerificationAlert(LocalDate.of(2026, 12, 18)))
    assertEquals(5, normalFields.orderedItems().size)

    val abnormalLines = listOf("企业名称", "异常企业", "证书状态", "已注销")
    val abnormalFields = parser.extractFromLinesAndPairs(abnormalLines, emptyList())
    assertEquals("已注销", abnormalFields.certificateStatus)
    assertEquals(CertificateCheckStatus.Abnormal("已注销"), abnormalFields.checkCertificateStatus())
    assertTrue(abnormalFields.hasVerificationAlert(LocalDate.of(2026, 12, 18)))
  }
}
