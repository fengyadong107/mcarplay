package com.mcarplay.app.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MFi 挑战长度的按车机持久化记忆。
 *
 * 背景（2026-10-19 奥迪 MMI 3315 实测）：20B 挑战该车机静默 6 秒无应答，32B 才在
 * 0.64 秒回签名。不同接收端偏好相反（DiPlay 只认 32B、MMI 6318 认 20B），所以
 * 记忆必须按车机身份分开存，且冷启动仍要有合理基线。
 */
class MfiLengthMemoryTest {
    private val baselineCar = listOf(20, 32, 16) // 真车系：20B 优先
    private val baselineTestBench = listOf(32, 20, 16) // 测试台：32B 优先

    @Test
    fun receiverKeyIsStableAndFilesystemFriendly() {
        // 0x1D01 的 name + model + manufacturer 拼接（会带空格与大小写差异）
        val a = MfiLengthMemory.receiverKey("audi_mmi_3315 audi 5163 delphi")
        val b = MfiLengthMemory.receiverKey("Audi_MMI_3315  AUDI 5163 DELPHI")
        assertEquals(a, b)
        assertTrue(a.matches(Regex("[a-z0-9_]+")))
        // 不同车机必须落到不同键（3315 与 6318 不能互相污染记忆）
        assertFalse(a == MfiLengthMemory.receiverKey("audi_mmi_6318 audi 3260 delphi"))
    }

    @Test
    fun emptyMemoryKeepsBaselineOrder() {
        assertEquals(baselineCar, MfiLengthMemory.orderAttempts(baselineCar, MfiLengthMemory.Entry()))
        assertEquals(
            baselineTestBench,
            MfiLengthMemory.orderAttempts(baselineTestBench, MfiLengthMemory.Entry()),
        )
    }

    @Test
    fun rememberedSuccessGoesFirst() {
        // MMI 3315 记住了 32B 成功 → 下一轮直接 32B，不再先撞 20B 的 6 秒静默
        val entry = MfiLengthMemory.Entry(succeeded = 32)
        assertEquals(listOf(32, 20, 16), MfiLengthMemory.orderAttempts(baselineCar, entry))
        // 测试台场景同理（32B 本来就在最前，顺序不变）
        assertEquals(listOf(32, 20, 16), MfiLengthMemory.orderAttempts(baselineTestBench, entry))
    }

    @Test
    fun silentAndRejectedLengthsSinkButStayAsFallback() {
        val entry = MfiLengthMemory.Entry(silent = setOf(20), rejected = setOf(16))
        val order = MfiLengthMemory.orderAttempts(baselineCar, entry)
        // 成功档位没有；20B 静默、16B 被拒都排到最后，32B 提前
        assertEquals(listOf(32, 20, 16), order)
        // 不丢档位：记忆只影响顺序，不会让某个长度永远不被尝试
        assertEquals(baselineCar.toSet(), order.toSet())
    }

    @Test
    fun allRejectedFallsBackToTryingEverything() {
        // 记忆与现状矛盾（换了固件/同一身份的不同车）：全部被拒过也要照常试，避免永久卡死
        val entry = MfiLengthMemory.Entry(rejected = setOf(20, 32, 16))
        val order = MfiLengthMemory.orderAttempts(baselineCar, entry)
        assertEquals(baselineCar, order)
    }

    @Test
    fun onlySucceededLengthIsDroppedFromDuplicateCandidates() {
        val entry = MfiLengthMemory.Entry(succeeded = 20)
        val order = MfiLengthMemory.orderAttempts(baselineCar, entry)
        assertEquals(20, order.first())
        assertEquals(order.size, order.distinct().size)
    }

    @Test
    fun succeededAndRejectedContradictionDemotesMemory() {
        // 2026-10-24 DiPlay 实测：迟到应答把 20B 误记成功，随后每轮 20B 被断链。
        // 矛盾态（成功 ∧ 被拒）下 20B 不得再排第一——降级参与正常排序
        val entry = MfiLengthMemory.Entry(succeeded = 20, rejected = setOf(20))
        val order = MfiLengthMemory.orderAttempts(baselineCar, entry)
        assertEquals("被硬拒绝的档位不得再排第一", 32, order.first())
        assertTrue("矛盾档位仍在候选内（固件可能变）", 20 in order)
    }

    @Test
    fun singleDisconnectKeepsVerifiedSuccessAndSecondDemotes() {
        val id = "test-mfi-memory-hard-reject-strikes"
        MfiLengthMemory.recordSuccess(null, id, 32)
        assertFalse("首次断链只记一次，不确认降级", MfiLengthMemory.recordHardRejected(null, id, 32))
        val once = MfiLengthMemory.load(null, id)
        assertEquals(32, once.succeeded)
        assertTrue(once.rejected.isEmpty())
        assertEquals(1, once.disconnectStrikes[32])
        assertEquals(32, once.lastDisconnect)

        assertTrue("连续第二次断链才确认降级", MfiLengthMemory.recordHardRejected(null, id, 32))
        val twice = MfiLengthMemory.load(null, id)
        assertEquals(null, twice.succeeded)
        assertTrue(32 in twice.rejected)
        assertEquals(2, twice.disconnectStrikes[32])

        assertTrue("非曾成功档位单次断链即确认", MfiLengthMemory.recordHardRejected(null, id, 20))
        val third = MfiLengthMemory.load(null, id)
        assertTrue(20 in third.rejected)
        assertEquals(20, third.lastDisconnect)

        MfiLengthMemory.recordSuccess(null, id, 32)
        val healed = MfiLengthMemory.load(null, id)
        assertEquals(32, healed.succeeded)
        assertTrue("成功后清除断链计数与上次断链", healed.disconnectStrikes.isEmpty() && healed.lastDisconnect == null)
    }

    @Test
    fun nonDisconnectOutcomesResetConsecutiveDisconnectStrikes() {
        val silentId = "test-mfi-memory-reset-silent"
        MfiLengthMemory.recordSuccess(null, silentId, 32)
        assertFalse(MfiLengthMemory.recordHardRejected(null, silentId, 32))
        MfiLengthMemory.recordSilent(null, silentId, 32)
        assertTrue(MfiLengthMemory.load(null, silentId).disconnectStrikes.isEmpty())
        assertFalse("静默应重置连续断链计数", MfiLengthMemory.recordHardRejected(null, silentId, 32))
        val afterSilentFirst = MfiLengthMemory.load(null, silentId)
        assertEquals(32, afterSilentFirst.succeeded)
        assertTrue(afterSilentFirst.rejected.isEmpty())
        assertTrue("重置后仍需重新连续两次断链", MfiLengthMemory.recordHardRejected(null, silentId, 32))

        val rejectedId = "test-mfi-memory-reset-rejected"
        MfiLengthMemory.recordSuccess(null, rejectedId, 32)
        assertFalse(MfiLengthMemory.recordHardRejected(null, rejectedId, 32))
        MfiLengthMemory.recordRejected(null, rejectedId, 32)
        assertTrue(MfiLengthMemory.load(null, rejectedId).disconnectStrikes.isEmpty())
        assertFalse("明确拒绝应重置连续断链计数", MfiLengthMemory.recordHardRejected(null, rejectedId, 32))
        val afterRejectedFirst = MfiLengthMemory.load(null, rejectedId)
        assertEquals(32, afterRejectedFirst.succeeded)
        assertTrue(afterRejectedFirst.rejected.isEmpty())
        assertTrue("重置后仍需重新连续两次断链", MfiLengthMemory.recordHardRejected(null, rejectedId, 32))
    }

    @Test
    fun rotationAfterDisconnectTriesNextBaselineLength() {
        val afterConfirmed =
            MfiLengthMemory.Entry(
                rejected = setOf(32),
                disconnectStrikes = mapOf(32 to 2),
                lastDisconnect = 32,
            )
        assertEquals(listOf(20, 16, 32), MfiLengthMemory.orderAttempts(baselineTestBench, afterConfirmed))

        val after20 =
            MfiLengthMemory.Entry(
                rejected = setOf(32, 20),
                disconnectStrikes = mapOf(32 to 2, 20 to 1),
                lastDisconnect = 20,
            )
        assertEquals(listOf(16, 32, 20), MfiLengthMemory.orderAttempts(baselineTestBench, after20))

        val allRejected =
            MfiLengthMemory.Entry(
                rejected = setOf(32, 20, 16),
                disconnectStrikes = mapOf(32 to 2, 20 to 1, 16 to 1),
                lastDisconnect = 16,
            )
        assertEquals(listOf(32, 20, 16), MfiLengthMemory.orderAttempts(baselineTestBench, allRejected))
    }

    @Test
    fun describeShowsWhatWasRemembered() {
        assertEquals("无", MfiLengthMemory.describe(MfiLengthMemory.Entry()))
        val text =
            MfiLengthMemory.describe(
                MfiLengthMemory.Entry(succeeded = 32, silent = setOf(20), rejected = setOf(16)),
            )
        assertTrue(text.contains("成功=32B"))
        assertTrue(text.contains("静默=20B"))
        assertTrue(text.contains("被拒=16B"))
    }

    /** 艾瑞泽 8 车机读 MFi 芯片偶发卡住约 35 s（2026-11-02）：成功过的长度等足，不急着换档排队。 */
    @Test
    fun knownGoodLengthWaitsOutSlowReceiverChip() {
        val entry = MfiLengthMemory.Entry(succeeded = 32, silent = setOf(20))
        assertEquals(MfiLengthMemory.KNOWN_GOOD_WINDOW_MS, MfiLengthMemory.challengeWindow(32, entry, 3_000L, 1_500L))
        assertEquals(1_500L, MfiLengthMemory.challengeWindow(20, entry, 6_000L, 1_500L))
        assertEquals(3_000L, MfiLengthMemory.challengeWindow(16, entry, 3_000L, 1_500L))
        assertEquals(6_000L, MfiLengthMemory.challengeWindow(20, MfiLengthMemory.Entry(), 6_000L, 1_500L))
    }

    /** 成功又被硬拒（迟到应答误记）时不享受长窗口，以免每轮白等 40 s。 */
    @Test
    fun contradictedSuccessGetsNoLongWindow() {
        val entry = MfiLengthMemory.Entry(succeeded = 20, rejected = setOf(20))
        assertEquals(6_000L, MfiLengthMemory.challengeWindow(20, entry, 6_000L, 1_500L))
    }
}
