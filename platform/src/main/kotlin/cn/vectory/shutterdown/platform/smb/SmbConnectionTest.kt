// SPDX-License-Identifier: GPL-3.0-only
// Server-level connection test: authenticate only; share and path remain untested.
package cn.vectory.shutterdown.platform.smb

import cn.vectory.shutterdown.core.RemoteAuthFaultIOException
import cn.vectory.shutterdown.core.RemoteNetworkFaultIOException
import cn.vectory.shutterdown.core.RemoteShareOrPathFaultIOException
import cn.vectory.shutterdown.core.ServerConfigRules
import cn.vectory.shutterdown.core.TargetDriftIOException
import java.io.IOException

class SmbConnectionTest(private val manager: SmbConnectionManager = SmbConnectionManager.process) {
    constructor(timeoutSeconds: Long) : this(SmbConnectionManager(timeoutSeconds))

    /** Server-level outcome: only L1 can be Ok here; L2/L3 stay Pending (no share tested yet). */
    data class ServerLevelResult(val layers: Map<ServerConfigRules.ConnLayer, ServerConfigRules.ConnLayerStatus>) {
        val authenticated: Boolean
            get() = layers[ServerConfigRules.ConnLayer.NETWORK_AUTH] is ServerConfigRules.ConnLayerStatus.Ok

        /** Failure text for the L1 layer, if any. */
        val message: String?
            get() = (layers[ServerConfigRules.ConnLayer.NETWORK_AUTH] as? ServerConfigRules.ConnLayerStatus.Failed)?.message
    }

    /**
     * ServerEdit 内的连接测试（2026-11-02）：只验证"可达 + 认证"，因为编辑态还没有
     * share/路径可测；结果里 L2/L3 明确为 Pending，绝不把未测试的层报成通过。
     */
    fun runServerLevel(endpoint: SmbServerEndpoint, password: CharArray): ServerLevelResult {
        val layer = try {
            manager.authenticate(endpoint, password)
            ServerConfigRules.ConnLayerStatus.Ok
        } catch (e: SmbPublicAddressException) {
            ServerConfigRules.ConnLayerStatus.Failed(layerMessage(e))
        } catch (e: SecurityException) {
            ServerConfigRules.ConnLayerStatus.Failed(layerMessage(e))
        } catch (e: RemoteAuthFaultIOException) {
            ServerConfigRules.ConnLayerStatus.Failed(layerMessage(e))
        } catch (e: RemoteNetworkFaultIOException) {
            ServerConfigRules.ConnLayerStatus.Failed(layerMessage(e))
        } catch (e: RemoteShareOrPathFaultIOException) {
            ServerConfigRules.ConnLayerStatus.Failed(layerMessage(e))
        } catch (e: IOException) {
            ServerConfigRules.ConnLayerStatus.Failed(layerMessage(e))
        }
        return ServerLevelResult(
            ServerConfigRules.sequenceConnLayers(
                mapOf(ServerConfigRules.ConnLayer.NETWORK_AUTH to layer),
            ),
        )
    }

    private fun layerMessage(e: Exception): String = when (e) {
        is TargetDriftIOException -> "服务器配置已变更，请刷新后重新测试。"
        is SmbPublicAddressException -> e.message ?: "已拒绝：目标解析到公网地址"
        is SecurityException -> GUEST_MESSAGE
        is RemoteAuthFaultIOException ->
            // 池化后认证经 uploadStep 包装：访客/匿名降级登录作为 cause 保留，专属提示不得退化为通用文案。
            if (e.cause is SmbGuestSessionException) GUEST_MESSAGE
            // 2026-11-05：三要素结构（阶段+状态码+建议动作）；STATUS 名缺省时省略。
            else "认证失败（会话建立${ntStatusNameOf(e.message)?.let { " · $it" } ?: ""}）：请检查用户名或密码是否与 NAS 一致"
        is RemoteNetworkFaultIOException -> "无法连接：网络不可达或超时"
        is RemoteShareOrPathFaultIOException -> "共享或目录不可访问"
        else -> "连接测试失败，请重试"
    }

    private companion object {
        const val GUEST_MESSAGE = "认证被拒绝：NAS 以访客身份（guest）登录，请检查用户名与密码"
    }
}
