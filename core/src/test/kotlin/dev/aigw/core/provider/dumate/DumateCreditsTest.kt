package dev.aigw.core.provider.dumate

import com.google.gson.JsonParser
import dev.aigw.core.provider.ErrorKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 百度搭子额度/错误分类回归。
 *
 * 这个测试存在的唯一理由：2026-12 的线上事故里，
 * 「空 body + 只看状态码」被当成了「成功但没字段」，
 * 用户只看到一句「额度接口没有返回可识别的积分字段：」——
 * 冒号后面什么都没有，连是空响应还是字段改名都分不清。
 *
 * 所以下面每条断言都是那次事故的一个具体指纹。
 */
class DumateCreditsTest {

    // ------------------------------------------------------------ 空响应

    @Test
    fun `空 body 必须显式判为未知并说明原因`() {
        val parsed = DumateCredits.parse("")
        assertFalse(parsed.known, "空 body 绝不能算已知额度")
        assertEquals("上游返回空响应体", parsed.unknownReason)
        // 关键：左侧不能被当成 0 余额；known=false 才是正确语义
        assertEquals(0, parsed.left.signum())
    }

    @Test
    fun `空白字符也算空响应`() {
        assertFalse(DumateCredits.parse("   \n\t ").known)
    }

    @Test
    fun `非 JSON 响应不能被当成有字段`() {
        val parsed = DumateCredits.parse("<html>502 Bad Gateway</html>")
        assertFalse(parsed.known)
        assertEquals("响应不是 JSON 对象", parsed.unknownReason)
    }

    @Test
    fun `JSON 但缺字段时给出可区分的原因`() {
        val parsed = DumateCredits.parse("""{"ok":true}""")
        assertFalse(parsed.known)
        assertTrue(
            parsed.unknownReason.contains("不含任何已知积分字段"),
            "必须和空响应/非 JSON 区分开，实际=${parsed.unknownReason}",
        )
    }

    // ------------------------------------------------------------ 正常解析

    @Test
    fun `解析标准额度响应`() {
        val body = """
            {"totalPoints":1000,"usedPoints":250,"isSubscribed":true,
             "subscription":[{"totalPoints":800,"usedPoints":200,"expireDate":1800000000}],
             "incremental":[{"totalPoints":200,"usedPoints":50}]}
        """.trimIndent()
        val parsed = DumateCredits.parse(body)
        assertTrue(parsed.known)
        assertEquals(0, parsed.left.compareTo(java.math.BigDecimal("750")))
        assertTrue(parsed.subscribed)
        assertEquals(2, parsed.packages.size)
    }

    @Test
    fun `带 result 外壳的响应也能解析`() {
        val body = """{"result":{"totalPoints":100,"usedPoints":40}}"""
        val parsed = DumateCredits.parse(body)
        assertTrue(parsed.known)
        assertEquals(0, parsed.left.compareTo(java.math.BigDecimal("60")))
    }

    @Test
    fun `remainPoints 优先于 total-used`() {
        // 上游有时 total/used 与 remain 口径不一致，remain 是权威读数
        val body = """{"totalPoints":1000,"usedPoints":0,"remainPoints":123}"""
        assertEquals(0, DumateCredits.parse(body).left.compareTo(java.math.BigDecimal("123")))
    }

    @Test
    fun `字符串数字也能解析`() {
        val parsed = DumateCredits.parse("""{"total_points":"500.5","used_points":"100.25"}""")
        assertTrue(parsed.known)
        assertEquals(0, parsed.left.compareTo(java.math.BigDecimal("400.25")))
    }

    // ------------------------------------------------------------ 错误分类

    @Test
    fun `429 加 points_exceeded 必须判成积分耗尽而不是限流`() {
        val body = """{"error":{"code":"points_exceeded","message":"points exceeded.积分耗尽","type":"points_exceeded"},"gd_id":"gd-x"}"""
        val error = DumateErrors.classify(429, body)
        assertEquals(
            ErrorKind.QUOTA,
            error.kind,
            "这是本事故的第二个洞：429 一律当限流会把「去签到」误导成「去降并发」",
        )
        assertTrue(error.message.contains("积分"), "实际=${error.message}")
    }

    @Test
    fun `中文积分耗尽文案同样命中`() {
        assertEquals(ErrorKind.QUOTA, DumateErrors.classify(429, """{"message":"积分已耗尽"}""").kind)
    }

    @Test
    fun `嵌套 error code 能被读出来`() {
        val body = """{"error":{"code":"points_exceeded","message":"x"}}"""
        assertEquals("points_exceeded", DumateErrors.nestedCodeOf(body))
    }

    @Test
    fun `顶层数字 code 仍然可用`() {
        val body = """{"code":10001,"message":"登录已经过期"}"""
        assertEquals(10001L, DumateErrors.codeOf(body))
        assertEquals(ErrorKind.SESSION_DEAD, DumateErrors.kindOf(401, body))
    }

    @Test
    fun `纯 401 无文案也判登录失效`() {
        assertEquals(ErrorKind.SESSION_DEAD, DumateErrors.classify(401, "").kind)
    }

    @Test
    fun `普通 429 仍按限流处理`() {
        assertEquals(ErrorKind.SOFT_RATE, DumateErrors.classify(429, """{"message":"rate limited"}""").kind)
    }

    @Test
    fun `5xx 判上游异常`() {
        assertEquals(ErrorKind.SERVER, DumateErrors.classify(502, "bad gateway").kind)
    }

    @Test
    fun `登录失效文案必须给人看得懂的提示`() {
        val message = DumateErrors.classify(401, """{"code":10001}""").message
        assertTrue(message.contains("登录"), "实际=$message")
        assertTrue(message.contains("重新登录"), "实际=$message")
    }

    @Test
    fun `积分耗尽文案要指向签到而不是降并发`() {
        val message = DumateErrors.classify(429, """{"message":"积分耗尽"}""").message
        assertTrue(
            message.contains("签到") || message.contains("换账号"),
            "实际=$message",
        )
    }

    // ------------------------------------------------------------ 域名表

    @Test
    fun `候选域里绝不能再把 www_dumate_cn 放第一`() {
        assertEquals(
            "https://dumate.baidu.com",
            DumateConstants.WEB_BASES.first(),
            "www.dumate.cn 的配额端点恒返回 200 空 body，放第一等于把事故重新装回去",
        )
        assertFalse(DumateConstants.WEB_BASES.first().contains("www.dumate.cn"))
    }

    @Test
    fun `默认模型必须在模型表里`() {
        assertTrue(
            DumateConstants.MODELS.any { it.first == DumateConstants.DEFAULT_MODEL },
            "DEFAULT_MODEL=${DumateConstants.DEFAULT_MODEL}，表内=${DumateConstants.MODELS.map { it.first }}",
        )
    }

    @Test
    fun `模型表里不能出现带点的错误拼写`() {
        // 实测：网关只注册压缩拼写，deepseek-v4.1-flash 这类点号版会 404
        val dotted = DumateConstants.MODELS.map { it.first }.filter { it.contains("v4.1") || it.contains("glm-5.3") }
        assertTrue(dotted.isEmpty(), "发现会 404 的点号模型名：$dotted")
    }
}
