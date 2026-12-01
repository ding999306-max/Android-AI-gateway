package dev.aigw.core.gateway

import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.store.KeyValueStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 自动续期闸门的回归：**用假时钟验证状态机，不依赖真实时间、不需要 Android、不需要真账号**。
 *
 * 覆盖：间隔判定、失败退避、无目标不占窗口、关闭态、并发不重入、重启后读台账不重复。
 */
class AutoRenewTest {

    companion object {
        private val BASE = 1_700_000_000_000L
        private val MINUTE = 60_000L
        private val HOUR = 60 * MINUTE
        private val INTERVAL = 6 * HOUR
        private val RETRY = 15 * MINUTE
    }

    private class Recorder(
        private val results: List<AutoRenewResult> = listOf(AutoRenewResult("u1", true, "凭证已续期", changed = true)),
        private val gate: CountDownLatch? = null,
    ) {
        val calls = AtomicInteger(0)
        val lastTargets = mutableListOf<String>()
        val execute: (List<String>) -> List<AutoRenewResult> = { targets ->
            calls.incrementAndGet()
            synchronized(lastTargets) { lastTargets.addAll(targets) }
            gate?.await(5, TimeUnit.SECONDS)
            results
        }
    }

    private fun build(
        store: KeyValueStore = InMemoryKeyValueStore(),
        clock: () -> Long,
        targets: () -> List<String> = { listOf("u1") },
        execute: (List<String>) -> List<AutoRenewResult>,
        intervalMs: () -> Long = { INTERVAL },
        retryIntervalMs: Long = RETRY,
        log: (String) -> Unit = {},
    ): AutoRenew<String> = AutoRenew(
        store = store,
        nowMillis = clock,
        selectTargets = targets,
        execute = execute,
        log = log,
        intervalMs = intervalMs,
        retryIntervalMs = retryIntervalMs,
    )

    @Test
    fun `首次巡检执行 间隔内再巡检跳过`() {
        var now = BASE
        val rec = Recorder()
        val auto = build(clock = { now }, execute = rec.execute)

        assertTrue(auto.shouldRun(), "台账为空时首拍就应执行")
        val first = auto.tick()
        assertEquals(AutoRenewOutcome.EXECUTED, first.outcome)
        assertEquals(1, first.renewed)
        assertEquals(1, rec.calls.get())

        now += INTERVAL / 2
        assertFalse(auto.shouldRun(), "半个间隔内不应再巡检")
        assertEquals(AutoRenewOutcome.SKIPPED_NOT_DUE, auto.tick().outcome)
        assertEquals(1, rec.calls.get(), "跳过时不得真的执行")
    }

    @Test
    fun `到达间隔后再次巡检`() {
        var now = BASE
        val rec = Recorder()
        val auto = build(clock = { now }, execute = rec.execute)
        auto.tick()

        now += INTERVAL
        assertTrue(auto.shouldRun())
        assertEquals(AutoRenewOutcome.EXECUTED, auto.tick().outcome)
        assertEquals(2, rec.calls.get())
    }

    @Test
    fun `失败按退避窗口重试 且不算完成`() {
        var now = BASE
        val rec = Recorder(results = listOf(AutoRenewResult("u1", false, "网络异常")))
        val auto = build(clock = { now }, execute = rec.execute)

        val first = auto.tick()
        assertEquals(1, first.failed)
        assertEquals(-1L, auto.lastSuccessAt(), "全失败不应记成功时刻")

        now += RETRY / 2
        assertFalse(auto.shouldRun(), "退避窗口内不该重试")
        assertEquals(AutoRenewOutcome.SKIPPED_BACKOFF, auto.tick().outcome)

        now = BASE + RETRY
        assertTrue(auto.shouldRun(), "退避到期后应重试")
        auto.tick()
        assertEquals(2, rec.calls.get())
    }

    @Test
    fun `部分跳过也算成功 只统计真正续期的数量`() {
        var now = BASE
        val rec = Recorder(
            results = listOf(
                AutoRenewResult("u1", true, "凭证已续期", changed = true),
                AutoRenewResult("u2", true, "未到续期窗口", changed = false),
            ),
        )
        val auto = build(clock = { now }, targets = { listOf("u1", "u2") }, execute = rec.execute)

        val report = auto.tick()
        assertEquals(1, report.renewed)
        assertEquals(1, report.skipped)
        assertEquals(0, report.failed)
        assertEquals(BASE, auto.lastSuccessAt(), "无失败就应记成功")
    }

    @Test
    fun `没有目标不占退避窗口`() {
        var now = BASE
        val rec = Recorder()
        val auto = build(clock = { now }, targets = { emptyList() }, execute = rec.execute)

        assertEquals(AutoRenewOutcome.NO_TARGETS, auto.tick().outcome)
        assertEquals(0, rec.calls.get())
        assertTrue(auto.shouldRun(), "刚加完账号下一拍就该能跑")
    }

    @Test
    fun `间隔为 0 表示关闭`() {
        var now = BASE
        val rec = Recorder()
        val auto = build(clock = { now }, execute = rec.execute, intervalMs = { 0L })

        assertFalse(auto.shouldRun())
        assertEquals(AutoRenewOutcome.DISABLED, auto.tick().outcome)
        assertEquals(0, rec.calls.get())
        assertEquals(-1L, auto.nextDueAt())
    }

    @Test
    fun `并发只执行一次`() {
        var now = BASE
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val rec = Recorder(gate = gate)
        val auto = build(clock = { now }, execute = { targets ->
            started.countDown()
            rec.execute(targets)
        })

        val t = Thread { auto.tick() }
        t.start()
        started.await(5, TimeUnit.SECONDS)
        assertEquals(AutoRenewOutcome.SKIPPED_IN_FLIGHT, auto.tick().outcome)
        gate.countDown()
        t.join(5000)
        assertEquals(1, rec.calls.get())
    }

    @Test
    fun `重启后读台账 不在间隔内重复执行`() {
        var now = BASE
        val store = InMemoryKeyValueStore()
        val rec = Recorder()
        val first = build(store = store, clock = { now }, execute = rec.execute)
        first.tick()

        now += HOUR
        val reopened = build(store = store, clock = { now }, execute = rec.execute)
        assertFalse(reopened.shouldRun(), "同一份台账在同一间隔内不该重跑")
        assertEquals(1, rec.calls.get())
    }
}
