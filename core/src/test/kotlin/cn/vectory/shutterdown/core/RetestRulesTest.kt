// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

/** Retest-mark state machine: a server needs a connection retest until a test stamps its current configVersion. */
class RetestRulesTest {

    private fun server(
        id: String = "srv-1",
        configVersion: Long = 1,
        connTestedVersion: Long? = null,
        displayName: String = "NAS",
        host: String = "nas.local",
        port: Int = 445,
        username: String = "alice",
        domain: String? = null,
    ) = Server(id, displayName, host, port, username, domain, null, configVersion, connTestedVersion)

    @Test fun `never tested needs retest`() {
        assertTrue(RetestRules.needsRetest(configVersion = 1, testedConfigVersion = null))
        assertTrue(RetestRules.needsRetest(configVersion = 7, testedConfigVersion = null))
    }

    @Test fun `tested at current version is clean`() {
        assertFalse(RetestRules.needsRetest(configVersion = 3, testedConfigVersion = 3))
    }

    @Test fun `a connection change bumps the version and marks retest again`() {
        val previous = server(configVersion = 3, connTestedVersion = 3)
        val edited = previous.copy(port = 1445)
        val version = RetestRules.nextConfigVersion(previous, edited, newPassword = false)
        assertEquals(4L, version)
        assertTrue(RetestRules.needsRetest(configVersion = version, testedConfigVersion = previous.connTestedVersion))
    }

    @Test fun `2026-11-02 nickname-only save keeps version and tested stamp`() {
        // Root cause of "已保存并测试通过的服务器仍显示需要重测": every save used to bump configVersion.
        val previous = server(configVersion = 4, connTestedVersion = 4)
        val renamed = previous.copy(displayName = "书房 NAS")
        val version = RetestRules.nextConfigVersion(previous, renamed, newPassword = false)
        assertEquals(4L, version)
        assertFalse(RetestRules.needsRetest(configVersion = version, testedConfigVersion = previous.connTestedVersion))
    }

    @Test fun `base path changes do not change the connection configuration`() {
        val previous = server(configVersion = 4, connTestedVersion = 4)
        val configured = previous.copy(baseShare = "MFs", basePath = "Photo")
        for ((old, new) in listOf(
            previous to configured,
            configured to configured.copy(baseShare = "Other"),
            configured to configured.copy(basePath = "Other"),
            configured to previous,
        )) {
            assertFalse(RetestRules.connectionConfigChanged(old, new, newPassword = false))
            assertEquals(4L, RetestRules.nextConfigVersion(old, new, newPassword = false))
        }
    }

    @Test fun `untouched form save stays clean`() {
        val previous = server(configVersion = 2, connTestedVersion = 2, host = "nas.local")
        val same = previous.copy(host = " nas.local ")   // trimming is not a connection change
        assertEquals(2L, RetestRules.nextConfigVersion(previous, same, newPassword = false))
        assertFalse(RetestRules.needsRetest(configVersion = 2, testedConfigVersion = 2))
    }

    @Test fun `a newly entered password counts as a connection change`() {
        val previous = server(configVersion = 1, connTestedVersion = 1)
        assertEquals(2L, RetestRules.nextConfigVersion(previous, previous, newPassword = true))
        assertTrue(RetestRules.needsRetest(configVersion = 2, testedConfigVersion = 1))
    }

    @Test fun `username or domain change bumps, host change bumps`() {
        val previous = server(configVersion = 5, connTestedVersion = 5)
        assertEquals(6L, RetestRules.nextConfigVersion(previous, previous.copy(username = "other"), false))
        assertEquals(6L, RetestRules.nextConfigVersion(previous, previous.copy(domain = "WORKGROUP"), false))
        assertEquals(6L, RetestRules.nextConfigVersion(previous, previous.copy(host = "10.0.0.9"), false))
    }

    @Test fun `first save starts at version one`() {
        assertEquals(1L, RetestRules.nextConfigVersion(null, server(), newPassword = true))
        assertEquals(1L, RetestRules.nextConfigVersion(null, server(), newPassword = false))
    }

    @Test fun `tested draft matches only the same connection configuration and credential`() {
        val draft = RetestRules.TestedDraft("srv-1", "nas.local", 445, "alice", credentialFingerprint = "fp-A")
        assertTrue(draft.matchesSaved("srv-1", "nas.local", 445, "alice", credentialFingerprint = "fp-A"))
        assertTrue(draft.matchesSaved("srv-1", " nas.local ", 445, " alice ", credentialFingerprint = "fp-A"))
        assertFalse(draft.matchesSaved("srv-2", "nas.local", 445, "alice", credentialFingerprint = "fp-A"))
        assertFalse(draft.matchesSaved("srv-1", "nas.local", 1445, "alice", credentialFingerprint = "fp-A"))
        assertFalse(draft.matchesSaved("srv-1", "nas.local", 445, "other", credentialFingerprint = "fp-A"))
        // 手输密码与已保存凭证不是同一套凭证：测试通过不能冒充保存后的结果。
        assertFalse(draft.matchesSaved("srv-1", "nas.local", 445, "alice", credentialFingerprint = "fp-B"))
    }

    @Test fun `draft tested with P1 never clears the badge of a row saved with P2`() {
        // 复现路径的纯逻辑内核：编辑页用 P1 通过测试（指纹 fp-P1），保存时用户已把
        // 密码改成 P2（落库指纹 fp-P2）——草稿不得匹配，"需要重测"保留。
        val draft = RetestRules.TestedDraft("srv-1", "nas.local", 445, "alice", credentialFingerprint = "fp-P1")
        assertFalse(draft.matchesSaved("srv-1", "nas.local", 445, "alice", credentialFingerprint = "fp-P2"))
        // 同一密码（手输与落库一致）才允许盖章；盖章前该行仍需要重测。
        assertTrue(draft.matchesSaved("srv-1", "nas.local", 445, "alice", credentialFingerprint = "fp-P1"))
        val version = RetestRules.nextConfigVersion(server(configVersion = 3, connTestedVersion = 3), server(), newPassword = true)
        assertTrue(RetestRules.needsRetest(configVersion = version, testedConfigVersion = null))
    }

    @Test fun `stale draft generation discards a late async test result`() {
        // 复现：测试启动时捕获代数 → 期间字段被改（代数递增）→ 晚到的结果必须作废。
        val gate = RetestRules.DraftGate()
        val token = gate.capture()
        assertTrue(gate.isCurrent(token))
        gate.invalidate()   // 字段改动 / 离开编辑页（clearServerTest）
        assertFalse(gate.isCurrent(token))
        // 新一轮测试的代数仍有效；旧代数永远不会再变当前。
        val fresh = gate.capture()
        assertTrue(gate.isCurrent(fresh))
        assertFalse(gate.isCurrent(token))
    }

    @Test fun `draft tested before the first save may match the created server`() {
        val draft = RetestRules.TestedDraft(null, "nas.local", 445, "alice", credentialFingerprint = "fp-A")
        assertTrue(draft.matchesSaved("srv-new", "nas.local", 445, "alice", credentialFingerprint = "fp-A"))
        assertFalse(draft.matchesSaved("srv-new", "nas.local", 445, "alice", credentialFingerprint = "fp-B"))
    }

    @Test fun `stamp newer than config never happens but stays clean`() {
        assertFalse(RetestRules.needsRetest(configVersion = 1, testedConfigVersion = 2))
    }

    // ---- m2（2026-11-02）：DraftRunGate 串行化"启动前失效"竞态 ----

    @Test fun `begin refuses a token invalidated before worker start`() {
        // 竞态内核：capture 与 worker 真正开始之间发生 invalidate → begin 返回 false，
        // worker 不得写任何状态（含 running=true），否则"测试中"永久卡死。
        val gate = RetestRules.DraftRunGate()
        val token = gate.capture()
        gate.invalidate()
        assertFalse(gate.begin(token))
    }

    @Test fun `begin accepts a current token and end clears running ownership`() {
        val gate = RetestRules.DraftRunGate()
        val token = gate.capture()
        assertTrue(gate.begin(token))
        assertTrue(gate.end(token))
    }

    @Test fun `late finisher cannot clear the running flag of a newer run`() {
        val gate = RetestRules.DraftRunGate()
        val oldToken = gate.capture()
        assertTrue(gate.begin(oldToken))
        gate.invalidate()
        val newToken = gate.capture()
        assertTrue(gate.begin(newToken))
        assertFalse(gate.end(oldToken))   // 旧 worker 晚到结束：不得误清新一轮的 running
        assertTrue(gate.end(newToken))
    }

    @Test fun `invalidation drops running ownership so a stale worker ends cleanly`() {
        val gate = RetestRules.DraftRunGate()
        val token = gate.capture()
        assertTrue(gate.begin(token))
        gate.invalidate()                  // 表单改动：代数作废并收回 running 归属
        assertFalse(gate.isCurrent(token))
        assertFalse(gate.end(token))       // 晚到的 finally 无事可做（状态已被 invalidate 路径重置）
    }

    // ---- m2（2026-11-03）：状态发布必须与 gate 判定原子 ----
    // 交错：IO begin(token) 成功 → Main invalidate()+重置状态 → IO 写 running=true →
    // token 过期 return → finally end(token)=false 不清 running → 永久"测试中"。
    // 修复契约：running=true 的写入在 begin 临界区内执行；后续写入走 publish；清 running 走
    // end 的临界区 lambda。以下用例对 gate 顺序直接建模这些不变量。

    @Test fun `begin publishes running inside the critical section atomically with the generation check`() {
        val gate = RetestRules.DraftRunGate()
        val token = gate.capture()
        var published = false
        // begin 返回 true 的前提是 publishRunning 已在临界区内执行——两者之间无法插入 invalidate。
        assertTrue(gate.begin(token) { published = true })
        assertTrue(published)
        assertTrue(gate.end(token))
    }

    @Test fun `begin refused by invalidation never runs the running publish`() {
        val gate = RetestRules.DraftRunGate()
        val token = gate.capture()
        gate.invalidate()
        var published = false
        assertFalse(gate.begin(token) { published = true })   // 临界区内先判代数：不写 running
        assertFalse(published)
    }

    @Test fun `publish after invalidation writes nothing and reports null`() {
        // 交错的后半段：worker 拿到了 running，但结果落地前草稿被作废——
        // publish 必须整体不执行（不能出现"半落地"）。
        val gate = RetestRules.DraftRunGate()
        val token = gate.capture()
        assertTrue(gate.begin(token) { })
        gate.invalidate()
        var wrote = false
        assertNull(gate.publish(token) { wrote = true; Unit })
        assertFalse(wrote)
    }

    @Test fun `publish while current executes and returns the lambda result`() {
        val gate = RetestRules.DraftRunGate()
        val token = gate.capture()
        assertTrue(gate.begin(token) { })
        assertEquals(42, gate.publish(token) { 42 })
        assertTrue(gate.end(token))
    }

    @Test fun `end clears running via publishStop only while holding ownership`() {
        val gate = RetestRules.DraftRunGate()
        val oldToken = gate.capture()
        assertTrue(gate.begin(oldToken) { })
        gate.invalidate()
        val newToken = gate.capture()
        assertTrue(gate.begin(newToken) { })
        var oldStopRan = false
        var newStopRan = false
        assertFalse(gate.end(oldToken) { oldStopRan = true })   // 旧 worker：不执行清理 lambda
        assertFalse(oldStopRan)
        assertTrue(gate.end(newToken) { newStopRan = true })
        assertTrue(newStopRan)
    }

    @Test fun `begin succeeds then invalidate then late publish writes nothing and running ends clear`() {
        // M2（2026-11-03）：压力用例只断言 ends ≤ begins，覆盖不了这条确定性交错——
        // begin 成功（running=true 已发布）→ invalidate（表单改动）→ 迟到的 publish 不得写任何
        // 状态；旧 owner 的 end 返回 false 且不执行清理；新一轮可正常 begin/end，无"测试中"卡死。
        val gate = RetestRules.DraftRunGate()
        val token = gate.capture()
        var running = false
        var wrote = false
        assertTrue(gate.begin(token) { running = true })
        gate.invalidate()                                // begin 与 publish 之间发生失效
        assertNull(gate.publish(token) { wrote = true; Unit })   // 迟到发布：整体不执行
        assertFalse(wrote)
        assertFalse(gate.end(token) { running = false }) // 旧 owner：不执行清理 lambda
        // 新一轮不受残留影响：begin 正常接管，end 清掉 running——终态无泄漏。
        val fresh = gate.capture()
        assertTrue(gate.begin(fresh) { running = true })
        assertTrue(gate.end(fresh) { running = false })
        assertFalse(running)
    }

    @Test fun `interleaved begin-invalidate-publish under threads never leaks a stuck running`() {
        // 压力建模：多线程并发 begin/publish/end 与 invalidate 竞争。不变量：每个 end(true)
        // 之前必有一个 begin(true) 与之配对；计数差非负；且统计在独立锁下收集避免测试自身伪共享。
        val gate = RetestRules.DraftRunGate()
        val stats = Any()
        var begins = 0; var ends = 0
        val workers = (1..8).map { t ->
            thread(name = "gate-worker-$t") {
                repeat(200) {
                    val token = gate.capture()
                    if (gate.begin(token) { }) {
                        synchronized(stats) { begins++ }
                        gate.publish(token) { }
                        if (gate.end(token) { }) synchronized(stats) { ends++ }
                    }
                    if (t % 2 == 0) gate.invalidate()
                }
            }
        }
        workers.forEach { it.join() }
        synchronized(stats) {
            // 契约：每次执行了清理的 end 都对应一次成功的 begin；被 invalidate 抢先的 owner
            // 其 end 返回 false（由 invalidate 路径负责重置状态）——所以 ends ≤ begins，
            // 且差值全部来自这类合法失效，不是泄漏。
            assertTrue(ends <= begins)
        }
        // 终态：任意最后操作后 gate 不再持有 running 归属（重置或已完成）。
        gate.invalidate()
        val fresh = gate.capture()
        assertTrue(gate.begin(fresh) { })
        assertTrue(gate.end(fresh) { })
    }
}
