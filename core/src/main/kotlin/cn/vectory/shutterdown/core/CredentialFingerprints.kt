// SPDX-License-Identifier: GPL-3.0-only
// 凭据指纹（2026-11-05 调试日志需求）：与设置页 "测的就是存的" 比对（passedDraft/savedFingerprint）
// 及 OpDebugLog 取密日志共用同一算法，便于跨点对照。只用于相等性比对与脱敏日志，不落库、不展示明文。
package cn.vectory.shutterdown.core

/**
 * SHA-256 指纹按 UTF-16 code unit 展开成字节，避免为计算指纹把密码变成不可清零的 String。
 * [short] 取前 8 个 hex 字符：日志可能被截图外传，32 位前缀足以区分"这次用的是哪一版密码"
 * （对照保存/测试时记录的指纹），同时把离线爆破该前缀的价值降到可忽略（约 2^32 次尝试才命中，
 * 且命中也只还原不出原密码）——这是"可对照"与"低泄露价值"之间的有意取舍，不放宽到更长前缀。
 */
object CredentialFingerprints {

    fun full(password: CharArray): String {
        val bytes = ByteArray(password.size * 2)
        password.forEachIndexed { i, c ->
            bytes[i * 2] = (c.code shr 8).toByte()
            bytes[i * 2 + 1] = c.code.toByte()
        }
        return try {
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
        } finally {
            bytes.fill(0)
        }
    }

    /** 截断前缀（见类 KDoc 的取舍说明）：仅用于 OpDebugLog 脱敏记录。 */
    fun short(password: CharArray): String = full(password).take(8)
}
