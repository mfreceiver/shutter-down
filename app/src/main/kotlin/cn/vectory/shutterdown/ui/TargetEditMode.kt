// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.ServerConfigRules
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetPaths

internal enum class TargetEditMode { FullPath, Tail }

internal data class TargetEditPlan(val mode: TargetEditMode, val tail: String, val outsideBase: Boolean)

internal fun targetEditPlan(server: Server?, target: Target?): TargetEditPlan {
    val baseShare = server?.baseShare ?: return TargetEditPlan(TargetEditMode.FullPath, "", false)
    if (target == null) return TargetEditPlan(TargetEditMode.Tail, "", false)
    return targetEditPlan(server, baseShare, target.shareName, target.relativePath)
}

private fun targetEditPlan(server: Server, baseShare: String, share: String, path: String): TargetEditPlan {
    val tail = TargetPaths.stripBasePrefix(share, path, baseShare, server.basePath)
    return if (tail == null) TargetEditPlan(TargetEditMode.FullPath, "", true)
    else TargetEditPlan(TargetEditMode.Tail, tail, false)
}

internal fun validateTargetTail(tail: String): String? =
    if (runCatching { TargetPaths.normalize(tail) }.isSuccess) null
    else "请输入基础路径下的相对目录，路径不能以斜线开头，也不能包含 ..、冒号或换行。"

internal fun targetTailPath(server: Server, tail: String): TargetPaths.AbsoluteParse.Ok {
    val (share, path) = TargetPaths.joinBaseAndTail(requireNotNull(server.baseShare), server.basePath.orEmpty(), tail)
    return TargetPaths.AbsoluteParse.Ok(server.host, share, path)
}

internal data class TargetBrowsePick(val plan: TargetEditPlan, val fullPath: String)

internal fun targetBrowsePick(
    server: Server,
    mode: TargetEditMode,
    share: String,
    path: List<String>,
): TargetBrowsePick {
    val relativePath = path.joinToString("/")
    val baseShare = server.baseShare
    val plan = if (mode == TargetEditMode.Tail && baseShare != null) {
        targetEditPlan(server, baseShare, share, relativePath)
    } else {
        TargetEditPlan(TargetEditMode.FullPath, "", false)
    }
    return TargetBrowsePick(plan, TargetPaths.displayAbsolute(server.host, share, relativePath))
}

internal fun parseServerBaseDraft(input: String, address: String): TargetPaths.AbsoluteParse? {
    if (input.isBlank()) return null
    val parsed = TargetPaths.parseAbsolute(input)
    if (parsed !is TargetPaths.AbsoluteParse.Ok) return parsed
    val host = (ServerConfigRules.parseAddress(address) as? ServerConfigRules.AddressParse.Ok)?.host
    if (parsed.host != null && host != null && !parsed.host.equals(host, ignoreCase = true)) {
        return TargetPaths.AbsoluteParse.Invalid("基础路径里的服务器「${parsed.host}」与服务器地址「$host」不同。")
    }
    return parsed
}
