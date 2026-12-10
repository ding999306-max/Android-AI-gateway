package dev.aigw.core.provider.codebuddy

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.gateway.GatewayEngine
import dev.aigw.core.provider.ProviderAccount
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 验证真实 HTTP 方法与轮换落盘顺序，不使用真实账号、不请求公网。 */
class CodeBuddyRefreshHttpTest {
    private val now = 1_800_000_000L

    private fun account(p: CodeBuddyProvider, expiresAt: Long = now - 10): ProviderAccount = assertNotNull(
        p.importCredentials("""{"uid":"u1","nickname":"测试账号","accessToken":"old-access","refreshToken":"old-refresh","domain":"www.codebuddy.cn","expiresAt":$expiresAt}"""),
    )

    private fun withServer(status: Int = 200, body: String = """{"code":0,"data":{"accessToken":"new-access","refreshToken":"new-refresh","expiresAt":1800086400}}""", onQuota: () -> Boolean = { true }, block: (CodeBuddyProvider, AtomicInteger, MutableList<String>) -> Unit) {
        val requests = AtomicInteger()
        val observations = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val response: String
            val code: Int
            if (path == CodeBuddyProvider.PATH_TOKEN_REFRESH) {
                requests.incrementAndGet()
                observations.add("${exchange.requestMethod}|${exchange.requestBody.bufferedReader().readText()}|${exchange.requestHeaders.getFirst("X-Refresh-Token")}|${exchange.requestHeaders.getFirst("Authorization")}")
                code = if (exchange.requestMethod == "POST") status else 404
                response = if (code == 404) "404 page not found" else body
            } else {
                observations.add("quota|${exchange.requestHeaders.getFirst("Authorization")}")
                code = if (exchange.requestHeaders.getFirst("Authorization") == "Bearer new-access" && onQuota()) 200 else 401
                response = """{"code":0,"data":{"Response":{"Data":{"Accounts":[{"CycleCapacitySize":100,"CycleCapacityRemain":75}]}}}}"""
            }
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val p = CodeBuddyProvider(
            nowMillis = { now * 1000 },
            endpointFor = { CodeBuddyProvider.Companion.Endpoint("假上游", base, base, base, "/models") },
        )
        try { block(p, requests, observations) } finally { server.stop(0) }
    }

    @Test
    fun `续期使用 POST 空对象且不携带过期 accessToken`() = withServer { p, requests, seen ->
        val refreshed = assertNotNull(p.refreshAccount(account(p), 300))
        assertEquals(listOf("POST|{}|old-refresh|null"), seen)
        assertEquals(1, requests.get())
        val secret = JsonParser.parseString(refreshed.secret).asJsonObject
        assertEquals("new-access", secret.get("accessToken").asString)
        assertEquals("new-refresh", secret.get("refreshToken").asString)
        assertTrue(secret.get("expiresAt").asLong > now)
        // 同时抵达的旧快照只复用新令牌，不重复使用旧 refreshToken。
        assertEquals(refreshed.secret, assertNotNull(p.refreshAccount(account(p), 300)).secret)
        assertEquals(1, requests.get())
    }

    @Test
    fun `有效凭证不调用续期接口`() = withServer { p, requests, _ ->
        assertNull(p.refreshAccount(account(p, now + 86400), 300))
        assertEquals(0, requests.get())
    }

    @Test
    fun `HTTP 失败及冷却都抛出原因而不是假装未到窗口`() = withServer(503, "upstream unavailable") { p, requests, _ ->
        val a = account(p)
        assertTrue(assertFailsWith<IllegalStateException> { p.refreshAccount(a, 300) }.message.orEmpty().contains("HTTP 503"))
        assertTrue(assertFailsWith<IllegalStateException> { p.refreshAccount(a, 300) }.message.orEmpty().contains("HTTP 503"))
        assertEquals(1, requests.get(), "失败冷却不能再次打接口")
    }

    @Test
    fun `HTTP 200 业务失败仍报告续期失败`() = withServer(200, """{"code":12153,"msg":"refresh token revoked"}""") { p, _, _ ->
        assertTrue(assertFailsWith<IllegalStateException> { p.refreshAccount(account(p), 300) }.message.orEmpty().contains("refresh token revoked"))
    }

    @Test
    fun `刷新额度先轮换并落盘 再用新凭证查询`() {
        val store = InMemoryKeyValueStore()
        withServer(onQuota = {
            // 在假上游收到额度请求的瞬间检查持久化存储，而非等查询结束后才检查内存池。
            val saved = store.read("account/codebuddy/u1")?.let { ProviderAccount.parse(it) }
            saved != null && JsonParser.parseString(saved.secret).asJsonObject.get("refreshToken").asString == "new-refresh"
        }) { p, requests, seen ->
            val engine = GatewayEngine(store)
            engine.registry.register(p)
            engine.pool.upsert(account(p))
            val result = engine.refreshCredits(p.id, "u1")
            assertTrue(result.known, result.error)
            assertEquals(75L, result.balance)
            assertEquals(1, requests.get())
            assertEquals("quota|Bearer new-access", seen.last())
            val stored = JsonParser.parseString(assertNotNull(engine.pool.account(p.id, "u1")).secret).asJsonObject
            assertEquals("new-refresh", stored.get("refreshToken").asString)
            // 第二次查额度不重复续期。
            assertTrue(engine.refreshCredits(p.id, "u1").known)
            assertEquals(1, requests.get())
        }
    }

    @Test
    fun `额度续期失败不拿旧令牌继续查询 不污染账号池`() = withServer(503, "upstream unavailable") { p, requests, seen ->
        val engine = GatewayEngine(InMemoryKeyValueStore())
        engine.registry.register(p)
        val old = account(p)
        engine.pool.upsert(old)
        val result = engine.refreshCredits(p.id, "u1")
        assertFalse(result.known)
        assertTrue(result.error.contains("HTTP 503"), result.error)
        assertEquals(old.secret, engine.pool.account(p.id, "u1")?.secret)
        assertEquals(1, requests.get())
        assertFalse(seen.any { it.startsWith("quota|") })
    }

    @Test
    fun `自动续期记录失败而非未到窗口`() = withServer(503, "upstream unavailable") { p, requests, _ ->
        val engine = GatewayEngine(InMemoryKeyValueStore())
        engine.registry.register(p)
        engine.pool.upsert(account(p))
        val report = engine.autoRenew.tick(force = true)
        assertEquals(1, report.failed)
        assertEquals(0, report.skipped)
        assertEquals(0, report.renewed)
        assertEquals(1, requests.get())
        assertTrue(report.messages.any { it.contains("HTTP 503") }, report.messages.toString())
    }

    @Test
    fun `八线程同时续期只轮换一次并全部复用新凭证`() = withServer { p, requests, _ ->
        val executor = java.util.concurrent.Executors.newFixedThreadPool(8)
        val ready = java.util.concurrent.CountDownLatch(8)
        val start = java.util.concurrent.CountDownLatch(1)
        val old = account(p)
        try {
            val futures = (1..8).map {
                executor.submit<ProviderAccount?> {
                    ready.countDown()
                    check(start.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    p.refreshAccount(old, 300)
                }
            }
            assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
            start.countDown()
            val results = futures.map { assertNotNull(it.get(5, java.util.concurrent.TimeUnit.SECONDS)) }
            assertEquals(1, requests.get())
            assertEquals(1, results.map { it.secret }.distinct().size)
            assertEquals("new-refresh", JsonParser.parseString(results.first().secret).asJsonObject.get("refreshToken").asString)
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }
}
