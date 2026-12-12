package dev.aigw.core.provider.dumate

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.provider.isStreamingBody
import dev.aigw.core.provider.requestedModelOf
import dev.aigw.core.util.HttpSupport
import dev.aigw.core.util.firstLong
import dev.aigw.core.util.firstString
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap

/**
 * 百度搭子（DuMate）网页 cookie 通道。
 *
 * 鉴权分两层，别混：
 *  - **网页积分/签到**：直接带网页 Cookie 打 `dumate.baidu.com` 的 `/api/dumate` 接口
 *  - **对话**：先用 Cookie 换 Bearer token（`/api/dumate/app/token/get`），
 *    再打 `dumate-svc.baidu.com/gateway/apis/v1/chat/completions`
 *
 * 对话端点本身就是 OpenAI 兼容的，所以 [openChat] 基本是透传，只做三件事：
 * 换 token、补头、把上游 5xx/429 的语义翻译成 [UpstreamError]。
 */
class DumateProvider(
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) : Provider {

    override val id: String = DumateConstants.ID
    override val displayName: String = "百度搭子"
    override val authKind: AuthKind = AuthKind.NONE
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.CREDIT_REFRESH, ProviderCapability.CHECKIN)

    /** token 缓存：上游 token 50 分钟级有效，5 分钟内复用，避免每轮对话都换一次。 */
    private data class CachedToken(val token: String, val at: Long)

    private val tokenCache = ConcurrentHashMap<String, CachedToken>()

    // ---------------------------------------------------------------- 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView =
        ProviderModelCatalogView(
            models = DumateConstants.MODELS.map { (id, name) -> ProviderModel(id = id, name = name) },
            fromFallback = account == null,
            error = "",
        )

    override fun invalidateModelCache() = Unit

    override fun resolveModel(requested: String): String {
        val trimmed = requested.trim()
        if (trimmed.isEmpty() || trimmed == "auto") return DumateConstants.DEFAULT_MODEL
        val bare = if (trimmed.startsWith("$id/")) trimmed.removePrefix("$id/").trim() else trimmed
        return bare.ifEmpty { DumateConstants.DEFAULT_MODEL }
    }

    // ---------------------------------------------------------------- 凭证

    /** secret 就是原始 cookie 串（BDUSS=…; bce-user-info=…）。 */
    private fun cookieOf(account: ProviderAccount): String = account.secret.trim()

    override fun importCredentials(raw: String): ProviderAccount? {
        val cookie = raw.trim()
        if (cookie.isEmpty()) return null
        // 只接受能看出是 cookie 的输入，避免把随便一段 JSON 当成 cookie 存进去。
        if (!cookie.contains("=")) return null
        val uid = uidOf(cookie)
        return ProviderAccount(
            providerId = id,
            uid = uid,
            nickname = "搭子 ${uid.takeLast(6)}",
            secret = cookie,
        )
    }

    /** 从 cookie 里抠一个稳定 uid：优先 bce-login-accountid，退化到 BDUSS 摘要。 */
    private fun uidOf(cookie: String): String {
        for (name in listOf("bce-login-accountid", "bce-user-info", "BDUSS")) {
            val value = cookie.split(";")
                .map { it.trim() }
                .firstOrNull { it.startsWith("$name=") }
                ?.substringAfter("=")
                ?.trim()
                .orEmpty()
            if (value.isNotEmpty()) {
                // 避免把完整凭证塞进 uid（uid 会出现在日志里）
                return value.take(8) + value.hashCode().toString().takeLast(4)
            }
        }
        return cookie.hashCode().toString()
    }

    // ---------------------------------------------------------------- 额度

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) return null

        val result = webGet(account, DumateConstants.QUOTA_PATH)
        hooks.onLog("搭子额度接口 @${result.base}（HTTP ${result.status}，${result.body.length}B）：${result.body.take(600)}")

        // 语义优先：积分耗尽 / 登录失效，不该掉进「字段解析」分支再报空冒号。
        val kind = DumateErrors.kindOf(result.status, result.body)
        if (kind == ErrorKind.QUOTA) {
            return CreditInfo(0, known = false, detail = "搭子积分已耗尽，去官网签到或换账号")
        }
        if (!result.isSuccess || kind == ErrorKind.SESSION_DEAD) {
            return CreditInfo(0, known = false, detail = DumateErrors.messageOf(result.body).ifEmpty {
                "HTTP ${result.status}"
            })
        }

        val parsed = DumateCredits.parse(result.body)
        return if (parsed.known) {
            val detail = buildString {
                append("总 ${DumateCredits.format(parsed.total)} / 已用 ${DumateCredits.format(parsed.used)}")
                if (parsed.subscribed) append(" · 已订阅")
                if (parsed.packages.isNotEmpty()) {
                    append("（")
                    append(parsed.packages.joinToString("，") {
                        "${it.kind} ${DumateCredits.format(it.total)}/${DumateCredits.format(it.used)}"
                    })
                    append("）")
                }
            }
            CreditInfo(parsed.left.toLong(), known = true, detail = detail, unit = "credits")
        } else {
            // 关键：把「为什么不知道」写进 detail，别让界面只剩一个冒号。
            CreditInfo(
                0,
                known = false,
                detail = "额度接口没有返回可识别的积分字段（${parsed.unknownReason}）：${result.body.take(200)}",
                unit = "credits",
            )
        }
    }

    // ---------------------------------------------------------------- 签到

    override fun supportsAction(account: ProviderAccount, action: String): Boolean =
        action == ACTION_CHECKIN

    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult = when (action) {
        ACTION_CHECKIN -> checkin(account)
        else -> ProviderActionResult.unsupported(action)
    }

    private fun checkin(account: ProviderAccount): ProviderActionResult {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) return ProviderActionResult.failure("账号凭证无法解析")

        val result = webPost(account, DumateConstants.BONUS_PATH, "{}")
        hooks.onLog("搭子签到接口 @${result.base}（HTTP ${result.status}，${result.body.length}B）：${result.body.take(600)}")

        if (!result.isSuccess) {
            val error = DumateErrors.classify(result.status, result.body)
            if (error.kind == ErrorKind.SESSION_DEAD) {
                hooks.onAccountError(id, account.uid, error)
            }
            return ProviderActionResult.failure(error.message)
        }

        // 2xx 也可能「什么都没签」。空 body 时不能报成功 —— 这是旧实现的老毛病。
        if (result.body.isBlank()) {
            return ProviderActionResult.failure("签到接口返回空响应，无法确认是否签到成功")
        }
        val root = runCatching { JsonParser.parseString(result.body).asJsonObject }.getOrNull()
        val node = root?.get("result")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: root?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: root
        val points = node?.firstLong("points", "rewardPoints", "gainPoints", "totalPoints", "todayPoints") ?: 0L
        return if (points > 0) {
            ProviderActionResult.success("签到成功，获得 $points 积分")
        } else {
            // 上游对重复签到通常回 200 + 空结果，这是唯一能确定「今天已经签过」的信号。
            ProviderActionResult.success("签到请求已完成（今日可能已签到）")
        }
    }

    // ---------------------------------------------------------------- 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) return FailedChatCall(401, errorJson("账号凭证无法解析"))

        val token = runCatching { tokenOf(account, cookie) }.getOrElse { e ->
            return FailedChatCall(401, errorJson(e.message ?: "换取 token 失败"))
        }

        val model = resolveModel(requestedModelOf(openAiBody))
        val streaming = isStreamingBody(openAiBody)
        val payload = rewriteModel(openAiBody, model)

        val conn = try {
            HttpSupport.open(
                url = "${DumateConstants.GATEWAY_BASE}/chat/completions",
                method = "POST",
                headers = gatewayHeaders(token, streaming),
                body = payload,
                connectTimeoutMs = DumateConstants.CONNECT_TIMEOUT_MS,
                readTimeoutMs = DumateConstants.READ_TIMEOUT_MS,
            )
        } catch (e: Exception) {
            return FailedChatCall(0, errorJson("连接上游失败：${e.message}"))
        }

        val status = conn.responseCode
        if (status !in 200..299) {
            val body = HttpSupport.readBody(conn)
            conn.disconnect()
            // 把上游语义翻译成网关能调度的错误；换号/切供应商由调度层决定。
            val error = DumateErrors.classify(status, body)
            if (error.kind == ErrorKind.SESSION_DEAD) {
                // token 失效：清缓存，下次重换
                tokenCache.remove(account.uid)
                hooks.onAccountError(id, account.uid, error)
            }
            return FailedChatCall(status, body.ifEmpty { errorJson(error.message) })
        }

        return if (streaming) {
            StreamingChatCall(status, conn.inputStream) { conn.disconnect() }
        } else {
            try {
                val body = HttpSupport.readBody(conn)
                AggregatedChatCall(status, body)
            } catch (e: Exception) {
                FailedChatCall(status, errorJson("读取响应失败：${e.message}"))
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun gatewayHeaders(token: String, streaming: Boolean): Map<String, String> = mapOf(
        "Authorization" to "Bearer $token",
        "Content-Type" to "application/json",
        "Accept" to if (streaming) "text/event-stream" else "application/json",
        "X-Dumate-Client-Type" to "web",
        "X-Dumate-Account-Id" to "global",
    )

    /** 只改 `model` 字段，其它原样透传（对话端点本就 OpenAI 兼容）。 */
    private fun rewriteModel(body: String, model: String): String {
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return body
        root.addProperty("model", model)
        return root.toString()
    }

    private fun tokenOf(account: ProviderAccount, cookie: String): String {
        val cached = tokenCache[account.uid]
        if (cached != null && nowMillis() - cached.at < 5 * 60_000L) return cached.token

        val result = webGet(account, DumateConstants.TOKEN_PATH, cookieOverride = cookie)
        if (!result.isSuccess) {
            val error = DumateErrors.classify(result.status, result.body)
            throw IllegalStateException(error.message)
        }
        if (result.body.isBlank()) throw IllegalStateException("换取 token 失败：上游返回空响应体")

        val root = runCatching { JsonParser.parseString(result.body).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("换取 token 失败：响应不是 JSON")
        val node = root.get("result")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: root.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: root
        val token = node.firstString("token", "accessToken", "access_token")
        if (token.isBlank()) throw IllegalStateException("换取 token 失败：响应里没有 token 字段")

        tokenCache[account.uid] = CachedToken(token, nowMillis())
        return token
    }

    // ---------------------------------------------------------------- HTTP

    private data class WebResult(
        val base: String,
        val status: Int,
        val body: String,
    ) {
        val isSuccess: Boolean get() = status in 200..299
    }

    /**
     * 按候选域依次尝试，**空 body 视为失败并换域**。
     *
     * 这就是本次修复的核心：旧实现只试一个域，且把 2xx 空 body 当成功，
     * 于是 `www.dumate.cn` 的 200 空响应一路演成「没有可识别的积分字段」。
     */
    private fun webGet(
        account: ProviderAccount,
        path: String,
        cookieOverride: String? = null,
    ): WebResult = webRequest("GET", path, cookieOverride ?: cookieOf(account), null)

    private fun webPost(account: ProviderAccount, path: String, body: String): WebResult =
        webRequest("POST", path, cookieOf(account), body)

    private fun webRequest(method: String, path: String, cookie: String, body: String?): WebResult {
        var last: WebResult? = null
        for (base in DumateConstants.WEB_BASES) {
            val conn = try {
                HttpSupport.open(
                    url = base + path,
                    method = method,
                    headers = webHeaders(cookie, body != null, base),
                    body = body,
                    connectTimeoutMs = DumateConstants.CONNECT_TIMEOUT_MS,
                    readTimeoutMs = DumateConstants.CONNECT_TIMEOUT_MS,
                )
            } catch (e: Exception) {
                last = WebResult(base, 0, "ERR:${e.message}")
                continue
            }

            val status = try {
                conn.responseCode
            } catch (e: Exception) {
                conn.disconnect()
                last = WebResult(base, 0, "ERR:${e.message}")
                continue
            }
            val text = HttpSupport.readBody(conn)
            conn.disconnect()

            val current = WebResult(base, status, text)
            last = current

            // 空 body 的 2xx = 这个域拿不到数据，继续换域。
            // 非 2xx 且是明确的鉴权/业务错误，就不用再试了 —— 换个域也是同样的答案。
            val emptySuccess = current.isSuccess && text.isBlank()
            if (!emptySuccess) return current
        }
        return last ?: WebResult(DumateConstants.WEB_BASES.first(), 0, "ERR:没有可用的候选域")
    }

    private fun webHeaders(cookie: String, hasBody: Boolean, base: String): Map<String, String> = buildMap {
        put("Cookie", cookie)
        put("Accept", "application/json, text/plain, */*")
        put("Accept-Language", "zh-CN,zh;q=0.9")
        put("X-Dumate-Client-Type", "web")
        put("Referer", "$base/app")
        put("Origin", base)
        put(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        )
        if (hasBody) put("Content-Type", "application/json")
    }

    // ---------------------------------------------------------------- 其它

    override fun hosts(): List<String> = listOf("dumate.baidu.com", "dumate.cn", "dumate-svc.baidu.com")

    override fun classify(status: Int, body: String): UpstreamError = DumateErrors.classify(status, body)

    private fun errorJson(message: String): String =
        JsonObject().apply {
            addProperty("error", message)
        }.toString()
}
