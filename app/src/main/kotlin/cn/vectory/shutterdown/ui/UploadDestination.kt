// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import cn.vectory.shutterdown.core.TargetPaths
import cn.vectory.shutterdown.core.UploadItem
import cn.vectory.shutterdown.core.UploadJobDetail

/** Show the item's recorded location even if the configured upload directory has since changed. */
internal fun UploadJobDetail.destinationLine(item: UploadItem): String {
    val destination = item.attemptTarget ?: target
    val path = TargetPaths.displaySharePath(destination.share, destination.directory)
    return if (item.attemptTarget == null) "建任务路径：$path" else "实际落点：$path"
}

/** A mixed batch shows the destinations on its item rows so the location stays attributable. */
internal fun UploadJobDetail.sharedDestinationLine(): String? =
    items.map { destinationLine(it) }.distinct().singleOrNull()

/** Use the residue's recorded server and path for both display and clipboard output. */
internal fun UploadJobDetail.remoteOrphanLines(): List<String> = remoteOrphans.map { orphan ->
    val target = orphan.target
    if (target == null) {
        "${orphan.name}（落点未知）"
    } else {
        val server = target.endpoint?.let { endpoint ->
            if (endpoint.port == 445) endpoint.host else {
                val host = if (':' in endpoint.host && !endpoint.host.startsWith("[")) "[${endpoint.host}]" else endpoint.host
                "$host:${endpoint.port}"
            }
        } ?: "服务器 ID ${target.serverId}"
        val path = TargetPaths.displaySharePath(target.share, target.directory)
        "$server / $path / ${orphan.name}"
    }
}.distinct()
