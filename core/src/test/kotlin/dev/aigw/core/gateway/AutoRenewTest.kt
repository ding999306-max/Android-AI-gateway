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
 * 覆盖：时隙到期判定、失败退避只影响单个账号、无目标不写台账、关闭态、并发不重入、
 * 重启后读台账不重复、抖动相位不漂移。
 */
class AutoRenewTest {

    companion object {
        private val BASE = 1_700_000_000_000L
        private val MINUTE = 60_000L
        private val HOUR = 60 * MINUTE
        private val INTERVAL = 6 * HOUR
        private val RETRY = 15 * MINUTE
        private val SLOT_MS = INTERVAL / AutoRenew.JITTER_SLOTS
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

    /** 固定时隙的测试替身：绕开哈希，让每个用例能精确控制相位。 */
    private fun build(
        store: KeyValueStore = InMemoryKeyValueStore(),
        clock: () -> Long,
        targets: () -> List<String> = { listOf("u1") },
        execute: (List<String>) -> List<AutoRenewResult>,
        intervalMs: () -> Long = { INTERVAL },
        retryIntervalMs: Long = RETRY,
        slot: Int = 0,
        log: (String) -> Unit = {},
    ): AutoRenew<String> = AutoRenew(
        store = store,
        nowMillis = clock,
        selectTargets = targets,
        execute = execute,
        keyOf = { it },
        slotOf = { slot },
        log = log,
        intervalMs = intervalMs,
        retryIntervalMs = retryIntervalMs,
    )

    /** 把时钟对齐到某个时隙的格点。 */
    private fun atSlot(slot: Int): Long = (BASE / INTERVAL) * INTERVAL + slot * SLOT_MS

    @Test
    fun `时隙到了就执行 未到就跳过`() {
        var now = atSlot(0)
        val rec = Recorder()
        val auto = build(clock = { now }, execute = rec.execute, slot = 0)

        val first = auto.tick()
        assertEquals(AutoRenewOutcome.EXECUTED, first.outcome)
        assertEquals(1, rec.calls.get())
        assertEquals(1, first.renewed)

        // 刚跑完，同一天的下一个格点还远，不该再跑
        now += SLOT_MS
        assertFalse(auto.shouldRun(), "间隔内不应再巡检")
        assertEquals(AutoRenewOutcome.SKIPPED_NOT_DUE, auto.tick().outcome)
        assertEquals(1, rec.calls.get(), "跳过时不得真的执行")

        // 到自己的下一个格点
        now += INTERVAL - SLOT_MS
        assertTrue(auto.shouldRun())
        assertEquals(AutoRenewOutcome.EXECUTED, auto.tick().outcome)
        assertEquals(2, rec.calls.get())
    }

    @Test
    fun `不同时隙的账号在不同时刻到期`() {
        // 两个账号分别落在 slot 0 与 slot 6。首次都立即跑（新账号不该干等半个周期），
        // 之后各自落到自己的格点：slot 0 在整点、slot 6 在 3 小时后。
        var now = atSlot(0)
        val rec = Recorder(
            results = listOf(
                AutoRenewResult("a", true, "凭证已续期", changed = true),
                AutoRenewResult("b", true, "凭证已续期", changed = true),
            ),
        )
        val auto = AutoRenew(
            store = InMemoryKeyValueStore(),
            nowMillis = { now },
            selectTargets = { listOf("a", "b") },
            execute = { targets -> rec.execute(targets) },
            keyOf = { it },
            slotOf = { if (it == "a") 0 else 6 },
            intervalMs = { INTERVAL },
        )

        val first = auto.tick()
        assertEquals(2, first.targetCount, "新账号首拍都该处理")

        // 3 小时后：只有 slot 6 的 b 到期
        now += 6 * SLOT_MS
        val second = auto.tick()
        assertEquals(1, second.targetCount, "只有 slot 6 的账号到期")
        assertEquals(1, second.notDue, "slot 0 的账号应记为未到时隙")
        assertEquals(listOf("b"), rec.lastTargets.drop(2))
    }

    @Test
    fun `失败只退避该账号 不拖累同批其它账号`() {
        var now = atSlot(0)
        val rec = Recorder(
            results = listOf(
                AutoRenewResult("a", false, "网络异常"),
                AutoRenewResult("b", true, "凭证已续期", changed = true),
            ),
        )
        val auto = AutoRenew(
            store = InMemoryKeyValueStore(),
            nowMillis = { now },
            selectTargets = { listOf("a", "b") },
            execute = { targets -> rec.execute(targets) },
            keyOf = { it },
            slotOf = { 0 },
            intervalMs = { INTERVAL },
            retryIntervalMs = RETRY,
        )

        val first = auto.tick()
        assertEquals(1, first.failed)
        assertEquals(1, first.renewed)

        // 退避窗口内：失败的账号不重试，成功的账号也还没到下一格
        now += RETRY / 2
        assertEquals(AutoRenewOutcome.SKIPPED_NOT_DUE, auto.tick().outcome)
        assertEquals(1, rec.calls.get())

        // 退避到期：只有失败的账号重新到期
        now += RETRY / 2
        assertTrue(auto.shouldRun())
        val second = auto.tick()
        assertEquals(1, second.targetCount, "只有失败的账号到期")
        assertEquals(2, rec.calls.get())
    }

    @Test
    fun `没有目标不写台账`() {
        var now = atSlot(0)
        val rec = Recorder()
        val store = InMemoryKeyValueStore()
        val auto = build(store = store, clock = { now }, targets = { emptyList() }, execute = rec.execute)

        assertEquals(AutoRenewOutcome.NO_TARGETS, auto.tick().outcome)
        assertEquals(0, rec.calls.get())
        assertTrue(auto.shouldRun(), "刚加完账号下一拍就该能跑")
    }

    @Test
    fun `间隔为 0 表示关闭`() {
        var now = atSlot(0)
        val rec = Recorder()
        val auto = build(clock = { now }, execute = rec.execute, intervalMs = { 0L })

        assertFalse(auto.shouldRun())
        assertEquals(AutoRenewOutcome.DISABLED, auto.tick().outcome)
        assertEquals(0, rec.calls.get())
        assertEquals(-1L, auto.nextDueAt())
    }

    @Test
    fun `并发只执行一次`() {
        var now = atSlot(0)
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
    fun `重启后读台账 不在同一时隙内重复执行`() {
        var now = atSlot(0)
        val store = InMemoryKeyValueStore()
        val rec = Recorder()
        val first = build(store = store, clock = { now }, execute = rec.execute, slot = 0)
        first.tick()
        assertEquals(1, rec.calls.get())

        now += HOUR
        val reopened = build(store = store, clock = { now }, execute = rec.execute, slot = 0)
        // 新实例的 entries 是空的，shouldRun 会先返回 true 让它去读一次台账；
        // 真正的保证在 tick：读完台账后发现未到格点，不执行。
        assertEquals(AutoRenewOutcome.SKIPPED_NOT_DUE, reopened.tick().outcome, "同一时隙内不该重跑")
        assertEquals(1, rec.calls.get())
    }

    @Test
    fun `强制跑完之后相位不回退`() {
        var now = atSlot(0)
        val rec = Recorder()
        val auto = build(clock = { now }, execute = rec.execute, slot = 0)

        auto.tick(force = true)
        assertEquals(1, rec.calls.get())

        // 强跑后立刻再判：仍应视为「已跑过」，不会因为 force 把 lastDone 归零
        now += MINUTE
        assertFalse(auto.shouldRun(), "强跑也应写台账，下一拍不重复")
    }

    @Test
    fun `抖动时隙由稳定哈希决定 且分布不塌缩`() {
        // 同一 key 永远同一格
        assertEquals(
            AutoRenew.slotOfKey("trae/u1"),
            AutoRenew.slotOfKey("trae/u1"),
        )
        // 相近的 uid 不该全挤进同一格
        val slots = (1..40).map { AutoRenew.slotOfKey("trae/uid-$it") }.toSet()
        assertTrue(slots.size >= 5, "40 个账号应散到至少 5 个格，实际 ${slots.size}")
        assertTrue(slots.all { it in 0 until AutoRenew.JITTER_SLOTS })
    }

    @Test
    fun `下一个格点严格晚于当前时刻 且不随停机漂移`() {
        val slot = 3
        val offset = slot * SLOT_MS
        val base = (BASE / INTERVAL) * INTERVAL + offset

        // 正好在格点上：应给出下一个周期的同格点，而不是返回自己
        assertEquals(base + INTERVAL, AutoRenew.nextGridAfter(base, INTERVAL, slot))

        // 停机三天：仍落回自己的格点，不会因为「欠了很多次」而连跑
        val afterLongSleep = base + 3 * 24 * HOUR
        val next = AutoRenew.nextGridAfter(afterLongSleep, INTERVAL, slot)
        assertEquals(offset, Math.floorMod(next, INTERVAL), "相位必须仍是本格")
        assertTrue(next > afterLongSleep)
        assertTrue(next - afterLongSleep <= INTERVAL)
    }
}
