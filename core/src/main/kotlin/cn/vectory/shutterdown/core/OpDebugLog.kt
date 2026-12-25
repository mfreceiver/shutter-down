// SPDX-License-Identifier: GPL-3.0-only
// In-memory ring buffer of operation/network logs (exceptions + key-flow events) for the in-app debug screen
// (2026-11-04; 2026-11-05 scope widened from "exception log" to a general log: import / upload stages /
// conflicts / cleanup / services are recorded as plain events via [OpDebugLog.info]).
// Privacy: memory-only (2026-11-05:no file persistence; the log is cleared when the app process
// exits). Callers MUST NOT record credentials —
// they only record exception class/message/stack and non-sensitive context (event lines: counts, state
// names, opaque ids only — never file names, paths, hosts/ports, URIs or credentials). As defense in depth,
// known credential-bearing exception patterns (e.g. smbj "Authentication failed for 'user' ...")
// are redacted before the line is stored.
package cn.vectory.shutterdown.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque

/** Fixed categories for the debug screen filter-free view; callers pass these constants. */
object OpDebugCategory {
    const val OP = "操作"
    const val NETWORK = "网络"
    // 2026-11-05 普通事件日志类别（关键流程；不含敏感信息）。
    const val IMPORT = "导入"
    const val UPLOAD = "上传"
    const val CONFLICT = "冲突"
    const val CLEANUP = "清理"
    const val SERVICE = "服务"
    const val LOCK = "应用锁"
}

/**
 * Thread-safe in-memory ring buffer (500 entries, oldest evicted). Pure JVM, no Android dependency,
 * so core/platform/app can all record. Format per line:
 * `MM-dd HH:mm:ss.SSS [类别] message · ExceptionClass: exceptionMessage` followed by up to 8
 * indented stack frames when an error is supplied.
 */
object OpDebugLog {

    // 2026-11-05: 普通事件日志加入后由 300 扩到 500，避免异常记录过快被事件挤出。
    const val CAPACITY = 500
    private const val STACK_FRAMES = 8

    /** Defense-in-depth redaction: smbj auth failures embed the NAS username in quotes.
     * 2026-11-05（保守策略）：用户名可含任意非空白字符（含 `' using ` 子串与单引号），
     * 任何"用户名中可出现的文本"都不能作右边界（反例 `alpha' using private-suffix`）；Java `.` 不
     * 匹配 `\r`，正则在 CRLF 输入上整段失败（反例 `...for 'alice'\r\nextra`）。因此不再尝试找右
     * 边界：按物理行（\n、\r\n、\r）拆分后，凡匹配 `(?i)failed for '` 的行，保留到该前缀末尾 +
     * `<redacted>`，丢弃该行剩余全部内容——认证行的 mech 等上下文没有诊断价值，不值得为它冒
     * 解析歧义风险。非认证行原样保留，行重组（统一 \n）后返回。 */
    private val AUTH_PREFIX = Regex("""(?i)failed for '""")

    /** Public so non-log consumers (UploadCommitter.failureNote, 2026-11-05) share the same redaction. */
    fun redactLine(line: String): String =
        line.split(Regex("\r\n|\r|\n")).joinToString("\n") { physical ->
            val m = AUTH_PREFIX.find(physical)
            if (m == null) physical
            else physical.substring(0, m.range.last + 1) + "<redacted>"
        }

    private val time = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
    private val lock = Any()
    private val lines = ArrayDeque<String>(CAPACITY)

    /** Appends one entry; never throws, never records credentials (caller's responsibility). */
    fun record(category: String, message: String, error: Throwable? = null) {
        try {
            val sb = StringBuilder()
            sb.append(time.format(Instant.now())).append(" [").append(category).append("] ").append(message)
            if (error != null) {
                sb.append(" · ").append(error.javaClass.name)
                error.message?.let { msg -> if (msg.isNotBlank()) sb.append(": ").append(msg) }
                error.stackTrace.take(STACK_FRAMES).forEach { frame ->
                    sb.append("\n    at ").append(frame.className).append('.').append(frame.methodName)
                        .append('(').append(frame.fileName ?: "Unknown Source").append(':')
                        .append(frame.lineNumber).append(')')
                }
            }
            // Sanitize the whole assembled line so message, error message and any stack-derived
            // text all pass through the same redaction.
            val line = redactLine(sb.toString())
            synchronized(lock) {
                if (lines.size >= CAPACITY) lines.removeFirst()
                lines.addLast(line)
            }
        } catch (_: Throwable) {
            // Never throws (2026-11-04): callers (e.g. SingleWriterUploadQueue) rely on record
            // completing so FAILED write-back and lease release still run.
        }
    }

    /** 普通事件日志（无异常）：关键流程节点，同 [record]（脱敏/不抛）。message 只放计数、状态名、不透明 id。 */
    fun info(category: String, message: String) = record(category, message, null)

    /** All entries, newest first. Returns a copy; never throws. */
    fun snapshot(): List<String> = try {
        synchronized(lock) { lines.toList().asReversed() }
    } catch (_: Throwable) {
        emptyList()
    }

    fun clear() {
        try {
            synchronized(lock) { lines.clear() }
        } catch (_: Throwable) {
        }
    }
}
