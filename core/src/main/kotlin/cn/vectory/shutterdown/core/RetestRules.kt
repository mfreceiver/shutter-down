// SPDX-License-Identifier: GPL-3.0-only
// Pure state machine for the "needs retest" badge: a passing connection test stamps
// connTestedVersion = configVersion; configVersion advances only when the CONNECTION
// configuration actually changes (2026-11-02 user feedback: renaming a server must not
// demand a retest, and a test passed on the edit form must survive the save that follows).
package cn.vectory.shutterdown.core

object RetestRules {
    /** A server needs a connection retest when it was never tested, or was edited after its last pass. */
    fun needsRetest(configVersion: Long, testedConfigVersion: Long?): Boolean =
        testedConfigVersion == null || testedConfigVersion < configVersion

    /**
     * The fields a connection test actually exercises. The nickname ([Server.displayName]) and the
     * secret reference alone are NOT part of it: renaming a server, or saving the exact same form
     * back, must not invalidate a passing test.
     */
    fun connectionConfigChanged(previous: Server, next: Server, newPassword: Boolean): Boolean =
        newPassword ||
            previous.host.trim() != next.host.trim() ||
            previous.port != next.port ||
            previous.username.trim() != next.username.trim() ||
            previous.domain != next.domain

    /**
     * configVersion for the next saved row. Creating a server starts at 1; an edit bumps it (and
     * therefore re-arms the retest badge) only when [connectionConfigChanged] says so; a no-op save
     * (nickname-only, or the untouched form) keeps the current version and its tested stamp.
     */
    fun nextConfigVersion(previous: Server?, next: Server, newPassword: Boolean): Long = when {
        previous == null -> 1L
        connectionConfigChanged(previous, next, newPassword) -> Math.addExact(previous.configVersion, 1L)
        else -> previous.configVersion
    }

    /**
     * The connection configuration an edit-form test actually ran against. A passed test may clear
     * the retest badge after saving only when the saved row matches this tuple — including the
     * fingerprint of the credential the test REALLY used (typed or stored; the two are not
     * interchangeable, and a test of password P1 must never clear the badge of a row saved with
     * a different password P2 —).
     */
    data class TestedDraft(
        val serverId: String?,
        val host: String,
        val port: Int,
        val username: String,
        /** SHA-256-style opaque fingerprint of the credential the test used; equality only. */
        val credentialFingerprint: String,
    ) {
        /** Matches a just-saved row (and the credential it now holds); a draft tested before the
         *  first save (serverId == null) may match it. */
        fun matchesSaved(
            serverId: String,
            host: String,
            port: Int,
            username: String,
            credentialFingerprint: String,
        ): Boolean =
            (this.serverId == null || this.serverId == serverId) &&
                this.host == host.trim() &&
                this.port == port &&
                this.username == username.trim() &&
                this.credentialFingerprint == credentialFingerprint
    }

    /**
     * Draft-generation guard for the edit-form connection test (2026-11-02):
     * the SMB test is async while the form keeps editing. Every field edit / page exit calls
     * [invalidate]; a test captures its generation at start ([capture]) and its late result is
     * only allowed to land while [isCurrent] — an outdated completion (success OR failure) is
     * discarded so it can neither describe nor stamp a form it never saw.
     */
    class DraftGate {
        private val generation = java.util.concurrent.atomic.AtomicLong(0)
        fun invalidate() { generation.incrementAndGet() }
        fun capture(): Long = generation.get()
        fun isCurrent(token: Long): Boolean = generation.get() == token
    }

    /**
     * DraftGate + "who owns the running flag" (2026-11-02; race window closed
     * 2026-11-03)：异步 worker 写 UI 状态（running/结果）曾经发生在 gate 临界区之外，
     * "IO begin 成功 → Main invalidate+重置 → IO 写 running=true → 过期 return → end 不清 running"
     * 的交错会把"测试中"永久卡死。修复方式：**状态发布与 gate 判定在同一监视器内原子执行**：
     *  - [begin] 在临界区内检查代数、登记 running 归属并执行 [publishRunning]（写 running=true）；
     *  - [publish] 仅当代数仍当前时在临界区内执行任意状态写入（结果落地、passedDraft 等）；
     *  - [end] 仅当仍持有归属时在临界区内执行 [publishStop]（清 running）。
     * [invalidate]（clearServerTest 路径）在同一监视器内递增代数，因此任一 worker 写入与
     * invalidation 之间不存在窗口：要么写在重置之前完成（随后被重置覆盖），要么被抑制。
     */
    class DraftRunGate {
        private val lock = Any()
        private var generation = 0L
        private var runningToken: Long? = null

        /** Field edit / page exit: invalidates outstanding tokens and drops running ownership. */
        fun invalidate() = synchronized(lock) {
            generation++
            runningToken = null
        }

        fun capture(): Long = synchronized(lock) { generation }

        fun isCurrent(token: Long): Boolean = synchronized(lock) { generation == token }

        /**
         * Worker start: the running-state write happens INSIDE the critical section, atomically
         * with the generation check — an invalidate can no longer interleave between "token
         * accepted" and "running=true published". Returns true only when the token was current
         * (and [publishRunning] was executed); false means the caller must not write ANY state.
         */
        fun begin(token: Long, publishRunning: () -> Unit = {}): Boolean = synchronized(lock) {
            if (generation != token) {
                false
            } else {
                runningToken = token
                publishRunning()
                true
            }
        }

        /**
         * State publish for a running worker (result landing, side flags): executes [update]
         * inside the critical section only while [token] is still current. Returns the lambda's
         * result, or null when the draft was invalidated/superseded (nothing was written).
         */
        fun <T> publish(token: Long, update: () -> T): T? = synchronized(lock) {
            if (generation == token) update() else null
        }

        /**
         * Worker finish: returns true (and runs [publishStop] inside the critical section) only
         * when this token still owns the running flag. Returns false when superseded by a newer
         * run or an invalidation — the caller must leave the current state untouched.
         */
        fun end(token: Long, publishStop: () -> Unit = {}): Boolean = synchronized(lock) {
            if (runningToken == token) {
                runningToken = null
                publishStop()
                true
            } else {
                false
            }
        }
    }
}
