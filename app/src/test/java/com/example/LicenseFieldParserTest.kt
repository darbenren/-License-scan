package com.example

import com.example.data.LicenseFieldParser
import com.example.data.ParseResult
import com.example.model.LicenseFieldType
import com.example.model.LicenseFields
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
  fun `parse Chinese JSON extracts all six fields in exact order`() = runTest {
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
        LicenseFieldType.PERSON_IN_CHARGE,
        LicenseFieldType.LICENSE_NO,
        LicenseFieldType.BUSINESS_PLACE,
      ),
      ordered.map { it.type },
    )
    assertEquals("北京示例科技有限公司", ordered[0].value)
    assertEquals("91110108MA01234567", ordered[1].value)
    assertEquals("张三", ordered[2].value)
    assertEquals("李四", ordered[3].value)
    assertEquals("JY11108010001234", ordered[4].value)
    assertEquals("北京市海淀区中关村大街1号", ordered[5].value)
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
          "personInCharge": "赵六",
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
    assertEquals("赵六", fields.personInCharge)
    assertEquals("SC10131011500001", fields.licenseNo)
    assertEquals("上海市浦东新区陆家嘴环路100号", fields.businessPlace)
  }

  @Test
  fun `extract fields from HTML table response body`() {
    val html =
      """
      <html><body><table>
        <tr><th>企业名称</th><td>深圳测试商贸有限公司</td></tr>
        <tr><th>统一社会信用代码</th><td>91440300MA5ABCDEFG</td></tr>
        <tr><th>法定代表人</th><td>陈七</td></tr>
        <tr><th>负责人</th><td>周八</td></tr>
        <tr><th>许可证编号</th><td>JY24403000009999</td></tr>
        <tr><th>经营场所</th><td>深圳市南山区科技园南区</td></tr>
      </table></body></html>
      """.trimIndent()

    val fields = parser.extractFromResponseBody(html)
    assertTrue(fields.isAllExtracted)
    assertEquals("深圳测试商贸有限公司", fields.companyName)
    assertEquals("91440300MA5ABCDEFG", fields.creditCode)
    assertEquals("陈七", fields.legalPerson)
    assertEquals("周八", fields.personInCharge)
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
        "text": "电子营业执照公示\n企业名称\n杭州云端测试有限公司\n统一社会信用代码\n91330100MA2ZZZZZZZ\n法定代表人\n孙九\n负责人\n周十\n许可证编号\nJY13301000008888\n经营场所\n浙江省杭州市西湖区文三路100号",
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
    assertEquals("周十", fields.personInCharge)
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
    val bytes = gbkHtml.toByteArray(java.nio.charset.Charset.forName("GB18030"))
    val decoded = parser.decodeResponseBytes(bytes, headerCharset = null)
    assertTrue(decoded.contains("企业名称：山东示例食品厂"))
  }

  @Test
  fun `decodeHtmlEntities handles decimal and hex numeric entities`() {
    assertEquals("企业", parser.decodeHtmlEntities("&#20225;&#x4e1a;"))
  }

  @Test
  fun `smartUrlDecode handles GBK percent-encoded Chinese query params`() {
    val encoded = java.net.URLEncoder.encode("北京示例", "GB18030")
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
}
