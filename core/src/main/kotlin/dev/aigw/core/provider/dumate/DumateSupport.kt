package dev.aigw.core.provider.dumate

import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.stringOrNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 百度搭子（DuMate）的端点与协议知识，集中在一个文件里。
 *
 * 关键教训（2026-12 线上事故，别再把默认值写错）：
 * `webBase` 必须是 `dumate.baidu.com`。旧值 `www.dumate.cn` 上的
 * `/api/dumate/points/quota_overview` 恒返回 **HTTP 200 + 空 body**，
 * 而下游 `isOk()` 只看状态码，于是空响应被当成功、字段全缺，
 * 最终只报出一句「额度接口没有返回可识别的积分字段：」——冒号后面还是空。
 *
 * 同域对照证据（2026-12-12 实测，带任意假 cookie）：
 *  - `www.dumate.cn`   quota=200 空 / loginBonusInfo=401 / 假路径=404
 *  - `dumate.baidu.com` quota=401 `{"code":10001}` / 假路径=404
 * 两域 401 体逐字节一致 → 同一后端，配额数据面只在 baidu 域。
 */
object DumateConstants {

    const val ID = "dumate"

    /** 上游网关（OpenAI 兼容对话）。 */
    const val GATEWAY_BASE = "https://dumate-svc.baidu.com/gateway/apis/v1"

    /**
     * 网页凭证域。**首选 dumate.baidu.com**，旧域只作回落。
     *
     * 顺序有讲究：能真正返回 JSON 的排前面；`www.dumate.cn` 现在只会回 200 空，
     * 放前面会把「空 body」重新变成默认行为。
     */
    val WEB_BASES: List<String> = listOf(
        "https://dumate.baidu.com",
        "https://www.dumate.cn",
        "https://console.bce.baidu.com",
    )

    const val QUOTA_PATH =
        "/api/dumate/points/quota_overview?clientType=desktop&timezone=Asia%2FShanghai"

    const val BONUS_INFO_PATH = "/api/dumate/points/loginBonusInfo"
    const val BONUS_PATH = "/api/dumate/points/loginBonus"
    const val TOKEN_PATH = "/api/dumate/app/token/get"
    const val USER_PATH = "/api/dumate/user/info"

    /** 网页端的 Referer / Origin；换域时同步换，别把旧域头发给新域。 */
    const val REFERER = "https://www.dumate.cn/app"

    const val CONNECT_TIMEOUT_MS = 20_000
    const val READ_TIMEOUT_MS = 60_000

    /** 模型目录：上游没有目录接口，这是实测可用的静态表（含人类可读名）。 */
    val MODELS: List<Pair<String, String>> = listOf(
        "deepseek-v41-flash" to "DeepSeek V4.1 Flash",
        "deepseek-v4-pro" to "DeepSeek V4 Pro",
        "deepseek-v4-flash-0731" to "DeepSeek V4 Flash 0731",
        "kimi-k31" to "Kimi K3.1",
        "kimi-k3" to "Kimi K3",
        "glm-53" to "GLM 5.3",
        "glm-53-flash" to "GLM 5.3 Flash",
        "glm-5" to "GLM 5",
        "model-text" to "DuMate 默认",
        "qwen3.8-max" to "Qwen 3.8 Max",
        "qwen38-flash" to "Qwen 3.8 Flash",
        "qwen3.5-397b-a17b" to "Qwen 3.5 397B A17B",
        "qwen3.5-35b-a3b" to "Qwen 3.5 35B A3B",
        "qwen3.5-27b" to "Qwen 3.5 27B",
        "doubao-seed-2-0-pro" to "Doubao Seed 2.0 Pro",
        "dm-auto-model/text.L2" to "DuMate Auto L2",
        "dm-auto-model/text.L1" to "DuMate Auto L1",
        "dm-auto-model/text.L0" to "DuMate Auto L0",
        "ernie-4.5-turbo-vl-32k" to "ERNIE 4.5 Turbo VL 32K",
        "qwen2.5-vl-32b-instruct" to "Qwen 2.5 VL 32B Instruct",
    )

    const val DEFAULT_MODEL = "model-text"
}

/**
 * 上游失败体解析。
 *
 * 搭子网关的失败体有两种形状，都要认：
 *  - 网页域：`{"code":10001,"message":"登录已经过期"}`（顶层数字 code）
 *  - 网关域：`{"error":{"code":"points_exceeded","message":"…","type":"…"}}`（嵌套字符串 code）
 *
 * 旧实现只读顶层 `code`，于是嵌套体永远拿不到 code —— 这就是「积分耗尽被说成限流」的根因之一。
 */
object DumateErrors {

    /** 会话失效：数字 code 或文案标记。 */
    private val SESSION_DEAD_CODES = setOf(10001L, 10006L)

    private val SESSION_DEAD_MARKERS = listOf(
        "登录态已失效", "登录已失效", "未登录", "请重新登录",
        "session expired", "not logged in", "unauthorized",
    )

    /**
     * 配额耗尽标记。
     *
     * 必须同时收 snake_case code 和中文文案：上游用
     * `{"code":"points_exceeded","message":"points exceeded.积分耗尽"}` 表达积分耗尽，
     * 而 HTTP 状态是 **429**。只按状态码分类会落到 SOFT_RATE「请求过于频繁」，
     * 把「该去签到」误导成「该去降并发」。
     */
    private val QUOTA_MARKERS = listOf(
        "积分不足", "积分已用完", "积分已耗尽", "积分耗尽",
        "余额不足", "额度不足", "额度已用完", "额度已耗尽",
        "insufficient", "insufficient_quota",
        "quota exceeded", "points not enough",
        "points_exceeded", "out of credit", "credit exhausted", "no credit",
    )

    private fun parse(body: String): JsonObject? =
        runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()

    /** 顶层数字 code；不存在返回 null（不猜）。 */
    fun codeOf(body: String): Long? {
        val root = parse(body) ?: return null
        return root.get("code")?.takeIf { it.isJsonPrimitive }?.asLong
    }

    /** 嵌套错误对象的 code（字符串或数字转成 long）；没有返回 null。 */
    fun nestedCodeOf(body: String): String? {
        val root = parse(body) ?: return null
        val err = root.get("error") ?: return null
        if (err.isJsonObject) {
            val c = err.asJsonObject.get("code") ?: return null
            return if (c.isJsonPrimitive) c.asString else null
        }
        if (err.isJsonPrimitive) return err.asString
        return null
    }

    /** 人类可读消息：顶层 message/msg → 嵌套 error.message → 原始片段。 */
    fun messageOf(body: String): String {
        val root = parse(body) ?: return body.take(200)
        root.stringOrNull("message")?.takeIf { it.isNotBlank() }?.let { return it }
        root.stringOrNull("msg")?.takeIf { it.isNotBlank() }?.let { return it }
        root.objOrNull("error")?.let { err ->
            err.stringOrNull("message")?.takeIf { it.isNotBlank() }?.let { return it }
            err.stringOrNull("code")?.takeIf { it.isNotBlank() }?.let { return it }
        }
        root.get("error")?.takeIf { it.isJsonPrimitive }?.asString?.let { return it }
        return body.take(200)
    }

    /**
     * 语义判定：先看 body 里有没有明确信号，再看状态码。
     *
     * 顺序很重要 —— `points_exceeded` 带着 429 回来时，状态码会把它误判成限流。
     */
    fun kindOf(status: Int, body: String): ErrorKind {
        val lower = body.lowercase()

        // 1) 明确配额耗尽（body 优先，压过 429）
        if (QUOTA_MARKERS.any { lower.contains(it.lowercase()) }) return ErrorKind.QUOTA

        // 2) 会话失效（数字 code 或文案）
        if (codeOf(body)?.let { it in SESSION_DEAD_CODES } == true) return ErrorKind.SESSION_DEAD
        if (SESSION_DEAD_MARKERS.any { lower.contains(it.lowercase()) }) return ErrorKind.SESSION_DEAD

        // 3) 状态码兜底
        return when {
            status == 401 || status == 403 -> ErrorKind.SESSION_DEAD
            status == 402 -> ErrorKind.QUOTA
            status == 404 -> ErrorKind.NOT_FOUND
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            status in 400..499 -> ErrorKind.CLIENT
            else -> ErrorKind.SERVER
        }
    }

    /** 分类结果 → 统一 UpstreamError（message 必须是能直接给用户看的人话）。 */
    fun classify(status: Int, body: String): UpstreamError {
        val kind = kindOf(status, body)
        val upstream = messageOf(body).trim()
        val message = when (kind) {
            // 配额耗尽必须给出**行动指引**（签到/换号），而不是把上游那句
            // 「积分耗尽」原样回显——用户已经知道没积分了，缺的是下一步该干什么。
            ErrorKind.QUOTA -> "搭子积分已耗尽，去官网签到或换账号。上游原文：${upstream.ifEmpty { "未提供" }}"
            ErrorKind.SESSION_DEAD -> "百度搭子登录态已失效，需要重新登录（重新复制一次 cookie）"
            ErrorKind.SOFT_RATE -> if (upstream.isNotEmpty()) upstream else "请求过于频繁，已被上游限流"
            ErrorKind.NOT_FOUND -> if (upstream.isNotEmpty()) upstream else "上游接口不存在（HTTP 404）"
            ErrorKind.CLIENT -> if (upstream.isNotEmpty()) upstream else "搭子拒绝了本次请求（HTTP $status）"
            ErrorKind.SERVER -> if (upstream.isNotEmpty()) upstream else "搭子上游服务异常（HTTP $status）"
            ErrorKind.NETWORK -> if (upstream.isNotEmpty()) upstream else "连接上游失败"
            ErrorKind.MODEL_LIMIT -> if (upstream.isNotEmpty()) upstream else "该模型暂时不可用"
        }
        return UpstreamError(kind, message, codeOf(body) ?: 0)
    }
}

/**
 * 额度解析。
 *
 * 与旧实现的关键差异：**空 body 不再被当成「成功但没字段」**，
 * 而是显式标记 `known=false` + 写出原因，让上层能区分
 * 「上游没回话」「上游回的不是 JSON」「上游改了字段名」这三种完全不同的故障。
 */
object DumateCredits {

    data class Package(
        val kind: String,
        val total: java.math.BigDecimal,
        val used: java.math.BigDecimal,
        val expireAt: Long = 0,
    ) {
        val remain: java.math.BigDecimal get() = (total - used).max(java.math.BigDecimal.ZERO)
    }

    data class Parsed(
        val total: java.math.BigDecimal,
        val used: java.math.BigDecimal,
        val left: java.math.BigDecimal,
        val subscribed: Boolean,
        val packages: List<Package>,
        val known: Boolean,
        /** known=false 时说明原因；known=true 时为空串。 */
        val unknownReason: String = "",
    )

    private fun num(obj: JsonObject, keys: List<String>): java.math.BigDecimal {
        for (k in keys) {
            val e = obj.get(k) ?: continue
            if (!e.isJsonPrimitive) continue
            val text = runCatching { e.asString }.getOrNull()?.trim().orEmpty()
            if (text.isEmpty()) continue
            val v = runCatching { java.math.BigDecimal(text) }.getOrNull() ?: continue
            if (v >= java.math.BigDecimal.ZERO) return v
        }
        return java.math.BigDecimal.ZERO
    }

    /** 过期时间：0 是合法值（表示不过期），所以不能用 firstLong（它把 0 当「未提供」）。 */
    private fun expireOf(obj: JsonObject): Long {
        for (k in listOf("expireDate", "pointsExpireDate", "expireAt")) {
            val e = obj.get(k) ?: continue
            if (!e.isJsonPrimitive) continue
            val v = runCatching { e.asLong }.getOrNull() ?: continue
            if (v > 0) return v
        }
        return 0
    }

    private fun packages(arr: com.google.gson.JsonArray?, kind: String): List<Package> {
        if (arr == null) return emptyList()
        val out = ArrayList<Package>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val total = num(o, listOf("totalPoints", "total", "total_points"))
            val used = num(o, listOf("usedPoints", "used", "used_points"))
            if (total.signum() == 0 && used.signum() == 0) continue
            val expire = expireOf(o)
            out.add(Package(kind, total, used, expire))
        }
        return out
    }

    /** 剥掉 `{result:…}` / `{data:…}` 外壳。 */
    private fun unwrap(root: JsonObject): JsonObject =
        root.objOrNull("result") ?: root.objOrNull("data") ?: root

    fun parse(body: String): Parsed {
        // 2xx + 空 body 是最阴的一种「成功」：json 解析抛异常会被下层吞掉，
        // 一路走到「字段全 0、known=false」，UI 只剩一个光秃秃的冒号。显式拦下。
        if (body.isBlank()) {
            return Parsed(
                java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO,
                false, emptyList(), false, "上游返回空响应体",
            )
        }
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return Parsed(
                java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO,
                false, emptyList(), false, "响应不是 JSON 对象",
            )
        val node = unwrap(root)

        val total = num(node, listOf("totalPoints", "total_points", "total", "totalQuota", "quota"))
        val used = num(node, listOf("usedPoints", "used_points", "used", "usedQuota"))
        val remain = num(
            node,
            listOf("remainPoints", "remain_points", "remainingPoints", "leftPoints", "remaining_points"),
        )
        // remain 与 total/used 二选一：有 remain 就直接信，否则 total-used。
        val left = if (remain.signum() > 0) remain else (total - used).max(java.math.BigDecimal.ZERO)

        val subscribed = node.get("isSubscribed")?.let { runCatching { it.asBoolean }.getOrNull() } == true

        val packs = ArrayList<Package>()
        packs.addAll(packages(node.get("subscription")?.takeIf { it.isJsonArray }?.asJsonArray, "订阅包"))
        packs.addAll(packages(node.get("incremental")?.takeIf { it.isJsonArray }?.asJsonArray, "增量包"))

        val known = total.signum() > 0 || used.signum() > 0 || remain.signum() > 0
        val reason = if (known) "" else "响应是 JSON，但不含任何已知积分字段（上游可能改了字段名）"
        return Parsed(total, used, left, subscribed, packs, known, reason)
    }

    /** 保留两位小数的可读格式。 */
    fun format(value: java.math.BigDecimal): String =
        value.setScale(2, java.math.RoundingMode.DOWN).let {
            if (it.stripTrailingZeros().scale() <= 0) it.toBigInteger().toString() else it.toPlainString()
        }
}
