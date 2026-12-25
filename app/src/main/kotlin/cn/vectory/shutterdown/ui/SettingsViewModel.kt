// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import cn.vectory.shutterdown.core.RetestRules
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.ServerConfigRules
import cn.vectory.shutterdown.core.Target
import cn.vectory.shutterdown.core.TargetPaths
import cn.vectory.shutterdown.core.TargetDriftIOException
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.storage.VaultRepository
import cn.vectory.shutterdown.platform.smb.SmbBrowseOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * S14 settings host: server/target forms persist config only — the forms never open a connection.
 * Connection and path tests use the current drafts; passed server tests record `connTestedVersion`.
 */
class SettingsViewModel internal constructor(
    application: Application,
    private val repository: VaultRepository,
    private val probe: SettingsProbe,
) : AndroidViewModel(application) {

    constructor(application: Application, repository: VaultRepository) :
        this(application, repository, SettingsProbe())

    val servers: StateFlow<List<Server>> =
        repository.servers.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val targets: StateFlow<List<Target>> =
        repository.targets.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    data class SettingsUiState(
        val busy: Boolean = false,
        val message: String? = null,
        val error: String? = null,
    )

    private val mutableUi = MutableStateFlow(SettingsUiState())
    val ui: StateFlow<SettingsUiState> = mutableUi.asStateFlow()

    data class BasePathChange(
        val requestId: Long,
        val serverId: String,
        val oldBase: Pair<String, String>,
        val newBase: Pair<String, String>,
        val affectedTargetIds: List<String>,
    )

    private val mutableBasePathChange = MutableStateFlow<BasePathChange?>(null)
    val basePathChange: StateFlow<BasePathChange?> = mutableBasePathChange.asStateFlow()
    private var nextBasePathRequestId = 0L
    private val basePathChangeGate = RetestRules.DraftRunGate()

    fun cancelBasePathChange(serverId: String) {
        basePathChangeGate.invalidate()
        mutableBasePathChange.update { it?.takeUnless { request -> request.serverId == serverId } }
    }

    /**
     * 保存服务器：地址栏是 `host` 或 `host:port`（省略端口用 445）。
     * 昵称（displayName）必填，是列表与单选处唯一展示名。域（domain）保留在数据层（旧数据 /
     * 既有 SMB 认证上下文），编辑界面不再暴露，因此这里原样保留 [Server.domain]，绝不让空表单清掉它。
     *
     * 2026-11-02（重测标记）：保存后若本次保存的连接配置与编辑页刚通过的测试一致，
     * 直接重盖 connTestedVersion；昵称类改动不再 bump configVersion（见 [RetestRules]）。
     * 保存成功的完成回执改为 [onSaved] 一次性回调（绑定本次保存操作，2026-11-02：
     * 旧的全局 savedCount 计数在新进程从 0 起，进程回收后未保存的表单会被误判"已保存"弹回）。
     */
    fun saveServer(
        existing: Server,
        displayName: String,
        address: String,
        username: String,
        password: CharArray?,
        basePathInput: String,
        requireExisting: Boolean = false,
        basePathRequestId: Long? = null,
        syncTargets: Boolean = false,
        onSaved: () -> Unit = {},
    ) {
        val generation = basePathChangeGate.capture()
        act(password, exclusive = true) {
            val pending = mutableBasePathChange.value?.takeIf { it.serverId == existing.id }
            if (basePathRequestId == null && pending != null) return@act
            if (basePathRequestId != null &&
                (pending?.requestId != basePathRequestId || !mutableBasePathChange.compareAndSet(pending, null))
            ) return@act

            val current = if (requireExisting) {
                repository.serverById(existing.id) ?: return@act fail("该服务器已删除，请返回。")
            } else existing
            val base = when (val result = parseServerBaseDraft(basePathInput, address)) {
                is TargetPaths.AbsoluteParse.Invalid -> return@act fail(result.message)
                is TargetPaths.AbsoluteParse.Ok -> result.share to result.relativePath
                null -> null
            }
            ServerConfigRules.validateServerForm(displayName, address, username, base?.first, base?.second)
                ?.let { return@act fail(it) }
            val parsed = ServerConfigRules.parseAddress(address) as ServerConfigRules.AddressParse.Ok
            val oldBase = current.baseShare?.let { it to current.basePath.orEmpty() }
            if (pending != null && (pending.oldBase != oldBase || pending.newBase != base)) {
                return@act fail("基础路径已变化，请重新确认后保存。")
            }
            if (pending == null && oldBase != null && base != null && oldBase != base) {
                val affectedTargetIds = repository.targets.first().filter { target ->
                    target.serverId == current.id && TargetPaths.stripBasePrefix(
                        target.shareName, target.relativePath, oldBase.first, oldBase.second,
                    ) != null
                }.map { it.id }
                if (affectedTargetIds.isNotEmpty()) {
                    basePathChangeGate.publish(generation) {
                        mutableBasePathChange.value = BasePathChange(
                            ++nextBasePathRequestId, current.id, oldBase, base, affectedTargetIds,
                        )
                    }
                    return@act
                }
            }
            val typedPassword = password != null
            // 2026-11-05（认证误导性）：密码框留空 + 存在"刚用另一个密码测试成功但没保存"的
            // passedDraft → 阻止本次保存（旧密码会被静默保留，刚测过的密码不生效），明确告知。
            val savedFingerprintBefore =
                if (!typedPassword && current.secretRef != null) {
                    repository.serverPassword(existing.id)?.let(::credentialFingerprint)
                } else {
                    null
                }
            if (draftPasswordKeptSilently(
                    passedDraft = passedDraft,
                    serverId = existing.id,
                    host = parsed.host,
                    port = parsed.port,
                    username = username.trim(),
                    savedFingerprint = savedFingerprintBefore,
                )
            ) {
                passedDraft = null   // 阻止后不残留：用户下次保存不应再被同一份过期草稿拦住
                return@act fail("已阻止保存：密码框留空将保留旧密码，刚才测试成功的密码不会生效。如需更换密码，请填写密码后保存；如保留旧密码，请重新用留空方式测试连接。")
            }
            when (
                val saved = repository.saveServer(
                    current.copy(
                        displayName = displayName.trim(),
                        host = parsed.host,
                        port = parsed.port,
                        username = username.trim(),
                        baseShare = base?.first,
                        basePath = base?.second,
                    ),
                    password,
                )
            ) {
                is VaultResult.Success -> {
                    val row = saved.value
                    if (syncTargets && pending != null) {
                        try {
                            // 不变量 4：上传运行中，被引擎领取但尚未落库 TRANSFERRING 的项在数据库里
                            // 没有可阻断的状态；本场上传涉及的 targetId 一律不改写，等上传结束后再同步。
                            val activeTargets = UploadRunHost.runState.value?.jobGroupKeys?.values?.toSet().orEmpty()
                            val result = repository.syncTargetsToBasePath(
                                row.id, pending.oldBase.first, pending.oldBase.second,
                                pending.newBase.first, pending.newBase.second,
                                blockedTargetIds = activeTargets,
                            )
                            val skipped = result.skipped
                            if (skipped.isEmpty()) {
                                message("已更新 ${result.updated.size} 个目标。")
                            } else {
                                val reasons = skipped.map { it.reason }.distinct().joinToString("、")
                                message("已更新 ${result.updated.size} 个目标，${skipped.size} 个因有未决上传保持原路径（$reasons）。")
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            message("服务器基础路径已保存，目标路径同步失败。请在设置中核对目标路径。")
                        }
                    }
                    // 2026-11-02：测试证据绑定草稿身份——只有"测的就是存的"才补盖。
                    // 用本次落库凭据（手输或已存）的指纹与测试时记录的指纹比对，密码不同绝不盖章，
                    // 否则"测对 P1 → 改存 P2"会把错误密码的"需要重测"标记错误清掉。
                    // 留空保存不动密文：直接复用保存前取的已保存指纹（同一凭证）。
                    val savedFingerprint = if (typedPassword) {
                        credentialFingerprint(password)
                    } else {
                        savedFingerprintBefore
                    }
                    if (savedFingerprint != null &&
                        passedDraft?.matchesSaved(row.id, row.host, row.port, row.username, savedFingerprint) == true
                    ) {
                        repository.markServerTested(row.id)
                    }
                    passedDraft = null
                    notifySaved(onSaved)
                }
                else -> fail("保存失败，请重试。")
            }
        }
    }

    /**
     * 完整路径和尾段表单均提交解析后的共享名和相对路径。
     */
    fun saveTarget(
        existing: Target,
        serverId: String,
        path: TargetPaths.AbsoluteParse.Ok,
        label: String,
        requireExisting: Boolean = false,
        onSaved: () -> Unit = {},
    ) = act(null, exclusive = true) {
        if (requireExisting && repository.targets.first().none { it.id == existing.id }) {
            return@act fail("该目标已删除，请返回。")
        }
        when (
            repository.saveTarget(
                existing.copy(serverId = serverId, shareName = path.share, relativePath = path.relativePath, label = label.trim()),
            )
        ) {
            is cn.vectory.shutterdown.core.VaultResult.Success -> notifySaved(onSaved)
            else -> fail("保存失败，请重试。")
        }
    }

    /** ServerEdit 内的连接测试状态（只覆盖"可达 + 认证"一层）。 */
    data class ServerTestState(
        val running: Boolean = false,
        /** null = 本次编辑尚未测试；false = 测试失败（见 [message]）。 */
        val passed: Boolean? = null,
        val message: String? = null,
    )

    private val mutableServerTest = MutableStateFlow(ServerTestState())
    val serverTest: StateFlow<ServerTestState> = mutableServerTest.asStateFlow()

    /**
     * 最近一次通过的编辑页草稿（连接配置 + 测试真正使用的凭据指纹）。保存把该草稿原样落库、
     * 且凭据指纹一致时，保存成功即为这套配置重新盖上 connTestedVersion，"需要重测"随即消失。
     */
    @Volatile
    private var passedDraft: RetestRules.TestedDraft? = null

    /**
     * 编辑页草稿代数（2026-11-02）：每次字段改动/离开编辑页都递增。异步测试
     * 在启动时捕获代数，晚到的结果只在该代数仍当前时才允许落地——防止"测试 P1 期间改成
     * P2，P1 的成功结果回头盖到 P2 的草稿上"。
     */
    private val draftGate = RetestRules.DraftRunGate()

    /** Field edits invalidate the last result so an old verdict never describes a new address. */
    fun clearServerTest() {
        draftGate.invalidate()
        mutableServerTest.value = ServerTestState()
        passedDraft = null
    }

    /**
     * ServerEdit 的"连接测试"按钮：直接用编辑态当前填写的内容测试，不要求先保存。编辑态还没有
     * share/相对路径，所以只验证"可达 + 认证"（L1）；共享与目录读写在目标页的「测试路径」（存在性）
     * 与上传预检里验证。
     * 测试通过且草稿与已保存配置完全一致时才记录 connTestedVersion（清"需要重测"）；草稿已被
     * 改动时不冒充"已测过这套配置"。密码两种授权语义（2026-11-03）：
     * **显式输入优先**——用户明确授权按当前草稿端点测试，不做版本绑定；**复用已保存密码**——
     * 绑定捕获 [Server] 的 configVersion，取密在解密边界按版本拒绝（漂移→失败提示重新发起，
     * 绝不拿新密码认证旧端点草稿，也绝不先发 DNS），见 [SettingsProbe.runServerTest]。
     *
     * @param password 调用方可在本函数返回后立即清零自己的数组（入口处同步复制）。
     */
    fun testServerDraft(existing: Server?, address: String, username: String, password: CharArray?) {
        val passwordCopy = password?.copyOf()
        val generation = draftGate.capture()   // 本次异步结果只对这个草稿代数有效
        act(passwordCopy) {
            fun stale() = !draftGate.isCurrent(generation)
            // 2026-11-03 闭合竞态：running=true 的写入在 gate 临界区内与代数检查原子
            // 执行——"begin 成功 → invalidate+重置 → 再写 running=true → 过期 return → end 不清"
            // 的交错不再可能（原写法 begin 返回后才写 StateFlow，不在原子区）。
            if (!draftGate.begin(generation) { mutableServerTest.value = ServerTestState(running = true) }) return@act
            fun failed(text: String) {
                draftGate.publish(generation) { mutableServerTest.value = ServerTestState(passed = false, message = text) }
            }
            try {
                val parsed = when (val p = ServerConfigRules.parseAddress(address)) {
                    is ServerConfigRules.AddressParse.Invalid -> return@act failed(p.message)
                    is ServerConfigRules.AddressParse.Ok -> p
                }
                val host = parsed.host
                when (ServerConfigRules.checkServerHost(host)) {
                    ServerConfigRules.HostCheck.PublicAddressBlocked ->
                        return@act failed(ServerConfigRules.publicAddressBlockedMessage())
                    ServerConfigRules.HostCheck.Malformed -> return@act failed("主机不是合法的 IP 或主机名")
                    ServerConfigRules.HostCheck.Blank -> return@act failed("服务器地址不能为空")
                    ServerConfigRules.HostCheck.Ok -> Unit
                }
                if (username.isBlank()) return@act failed("用户名不能为空")
                // 2026-11-03：顺序核心在 SettingsProbe——复用已保存密码时版本绑定
                // 取密先于任何网络动作（含 DNS），漂移后用户看到"配置已变更请刷新"而不是被
                // DNS 失败掩盖；显式输入的密码保持草稿授权语义（用户明确要求按草稿测试）。
                val usedFingerprint: String
                when (val outcome = probe.runServerTest(
                    host = host,
                    port = parsed.port,
                    username = username.trim(),
                    domain = existing?.domain,
                    existing = existing,
                    explicitPassword = passwordCopy,
                    fetchSavedPassword = { id, configVersion -> repository.serverPassword(id, configVersion) },
                )) {
                    is SettingsProbe.ServerTestOutcome.Failed -> return@act failed(outcome.message)
                    is SettingsProbe.ServerTestOutcome.Passed -> usedFingerprint = outcome.usedFingerprint
                }
                // 草稿在测试期间被改动（字段编辑递增了代数）：这份晚到的结果作废，
                // 不写显示态、不记录 passedDraft、不盖章。
                if (stale()) return@act
                val draftMatchesSaved = existing != null &&
                    existing.host == host && existing.port == parsed.port && existing.username == username.trim()
                // 2026-11-02：记住本次测试真正跑过的连接配置，保存同一份配置后直接重盖
                // connTestedVersion——否则保存的 configVersion 递增会把刚通过的测试冲掉。
                // PassedDraft 与显示态的写入同样经 gate 临界区发布（与 invalidate 原子）。
                // 只在"测的就是已保存凭据"时立即盖章：显式新密码还没落库，不能拿它给旧配置作保，
                // 那种情况留到保存同一密码时由 saveServer 重盖（configVersion 会因新密码递增）。
                val stampedNow = draftMatchesSaved && passwordCopy == null
                val landed = draftGate.publish(generation) {
                    passedDraft = RetestRules.TestedDraft(
                        serverId = existing?.id,
                        host = host,
                        port = parsed.port,
                        username = username.trim(),
                        credentialFingerprint = usedFingerprint,
                    )
                    mutableServerTest.value = ServerTestState(
                        passed = true,
                        // 2026-11-05（认证误导性）：显式草稿密码测试成功 ≠ 凭据已生效——
                        // 草稿密码只在本次测试里用过，不会写入已保存凭证；上传/路径测试/浏览用的
                        // 仍是已保存密码。文案必须区分三种结果（草稿/已保存且盖章/已保存未盖章）。
                        message = when {
                            passwordCopy != null ->
                                "可达性与认证通过（用的是刚输入的密码，仅本次测试有效；保存密码后才用于上传与目标访问）。共享与目录权限由目标页的「测试路径」与上传预检验证。"
                            stampedNow ->
                                "可达性与认证通过（已用保存的密码记录本次测试）。共享与目录权限由目标页的「测试路径」与上传预检验证。"
                            else ->
                                "可达性与认证通过（用的是已保存密码）。共享与目录权限由目标页的「测试路径」与上传预检验证。"
                        },
                    )
                }
                if (landed == null) return@act   // 发布瞬间被作废：不盖章
                if (stampedNow) {
                    repository.markServerTested(existing.id)
                }
            } finally {
                // 清 running 也在 gate 临界区内、且仅当仍持有归属——被新一轮测试取代时
                // 不误清新轮的 running；被 invalidate 作废时状态已被 clearServerTest 重置。
                draftGate.end(generation) {
                    mutableServerTest.value = mutableServerTest.value.copy(running = false)
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 目标编辑页：路径存在性测试与目录浏览。
    // 测试结果同样受草稿代数保护：路径/服务器/凭据变化即作废旧结果。
    // ------------------------------------------------------------------

    /** 目标草稿的路径测试状态（null passed = 未测试）。 */
    data class PathTestState(
        val running: Boolean = false,
        val passed: Boolean? = null,
        val message: String? = null,
    )

    private val mutablePathTest = MutableStateFlow(PathTestState())
    val pathTest: StateFlow<PathTestState> = mutablePathTest.asStateFlow()

    /** 路径测试的草稿代数：absolutePath/serverId 改动即作废（"测的就是存的"）。 */
    private val pathTestGate = RetestRules.DraftRunGate()

    fun clearPathTest() {
        pathTestGate.invalidate()
        mutablePathTest.value = PathTestState()
    }

    /**
     * 目标编辑页"测试"：验证草稿绝对路径（share + 子目录）在所选服务器上真实存在（stat/目录列举，
     * 不写）。凭据用该服务器已保存密码；草稿代数保证晚到的
     * 结果不盖到已改动的表单上。失败文案逐层具体（连接/认证/共享/路径/权限，见 SmbBrowser）。
     */
    fun testTargetDraft(server: Server, path: TargetPaths.AbsoluteParse.Ok) {
        val generation = pathTestGate.capture()
        act(null) {
            // 2026-11-03 闭合竞态（同 testServerDraft）：running=true 与代数检查在
            // pathTestGate 临界区内原子执行；后续所有状态写入经 publish、清 running 经 end。
            if (!pathTestGate.begin(generation) { mutablePathTest.value = PathTestState(running = true) }) return@act
            fun failed(text: String) {
                pathTestGate.publish(generation) { mutablePathTest.value = PathTestState(passed = false, message = text) }
            }
            try {
                // 2026-11-03：取密绑定捕获 Server 的 configVersion 且
                // 先于任何远端查询（顺序核心在 SettingsProbe.runPathTest）——测试异步执行期间
                // 保存了新连接配置/新密码时，旧代数取密在解密边界被拒，直接失败提示刷新，
                // 不取密、不调远端（绝不拿新密码认证旧端点）。
                val outcome = when (
                    val probeOutcome = probe.runPathTest(server, path.share, path.relativePath) { id, configVersion ->
                        repository.serverPassword(id, configVersion)
                    }
                ) {
                    is SettingsProbe.PathTestOutcome.Failed -> return@act failed(probeOutcome.message)
                    is SettingsProbe.PathTestOutcome.Done -> probeOutcome.outcome
                }
                // 结果落地也在临界区内：与 invalidate/新一轮 begin 之间无窗口。
                pathTestGate.publish(generation) {
                    mutablePathTest.value = when (outcome) {
                        is SmbBrowseOutcome.Exists -> if (outcome.exists) {
                            PathTestState(passed = true, message = "路径存在且可写（已在服务器上创建并删除探针文件确认）。")
                        } else {
                            PathTestState(passed = false, message = "路径不存在：服务器上没有该共享下的这个目录。")
                        }
                        is SmbBrowseOutcome.Failure -> PathTestState(passed = false, message = outcome.message)
                        is SmbBrowseOutcome.Entries -> PathTestState(passed = false, message = "内部错误：意外结果")
                    }
                }
            } finally {
                // 清 running 在临界区内且仅当仍持有归属（同 testServerDraft）。
                pathTestGate.end(generation) {
                    mutablePathTest.value = mutablePathTest.value.copy(running = false)
                }
            }
        }
    }

    /** 浏览器里的一条目录项（目录可进入；文件仅展示确认位置）。 */
    data class BrowseState(
        val serverId: String? = null,
        /** 当前共享名；空 = 尚无 share 起点（smbj 0.14 无共享枚举，需手输共享名）。 */
        val share: String = "",
        /** 当前目录（共享内 "/" 分隔组件）。 */
        val path: List<String> = emptyList(),
        val loading: Boolean = false,
        val entries: List<cn.vectory.shutterdown.platform.smb.SmbDirectoryEntry> = emptyList(),
        val error: String? = null,
        /** 起点回退原因：起始路径无法解析/不存在时回退共享根的说明。 */
        val fallbackNote: String? = null,
        /**
         * 最近一次对该 (share, path) 的列举是否成功：失败请求不得把
         * 失败目录变成可"选定"状态——「选定此目录」要求最近一次该目录列举成功。
         */
        val listedOk: Boolean = false,
    )

    private val mutableBrowse = MutableStateFlow(BrowseState())
    val browse: StateFlow<BrowseState> = mutableBrowse.asStateFlow()
    private var browseGeneration = 0L

    /** 打开目录选择器：优先展开表单当前绝对路径；空/无法解析/不存在回退共享根。 */
    fun openBrowse(server: Server, absolutePath: String) =
        openBrowse(server, TargetPaths.parseAbsolute(absolutePath))

    fun openBrowse(server: Server, path: TargetPaths.AbsoluteParse) {
        val generation = ++browseGeneration
        when (path) {
            is TargetPaths.AbsoluteParse.Invalid -> {
                mutableBrowse.value = BrowseState(serverId = server.id, error = null, fallbackNote = "当前路径无法解析为共享/子目录，从共享根开始。" )
                // 无 share 起点且无法枚举共享：仍要求路径里有 share；用户可手输共享名。
                loadBrowse(generation, server, "", emptyList(), needsShareInput = true)
            }
            is TargetPaths.AbsoluteParse.Ok -> {
                mutableBrowse.value = BrowseState(serverId = server.id, share = path.share, loading = true)
                loadBrowse(generation, server, path.share, path.relativePath.split('/').filter { it.isNotEmpty() })
            }
        }
    }

    /** 逐级进入子目录 / 返回上级；失败保持当前层并给出逐层具体错误。 */
    fun browseInto(server: Server, share: String, path: List<String>, name: String) {
        val generation = ++browseGeneration
        mutableBrowse.value = mutableBrowse.value.copy(loading = true, error = null, fallbackNote = null)
        loadBrowse(generation, server, share, path + name)
    }

    fun browseUp(server: Server, share: String, path: List<String>) {
        val generation = ++browseGeneration
        mutableBrowse.value = mutableBrowse.value.copy(loading = true, error = null, fallbackNote = null)
        loadBrowse(generation, server, share, path.dropLast(1))
    }

    /** 手输共享名后的载入（needsShare 回退路径）。 */
    fun browseShare(server: Server, share: String) {
        val generation = ++browseGeneration
        mutableBrowse.value = BrowseState(serverId = server.id, share = share, loading = true)
        loadBrowse(generation, server, share, emptyList())
    }

    fun closeBrowse() {
        browseGeneration++
        mutableBrowse.value = BrowseState()
    }

    internal fun browsePick(server: Server, mode: TargetEditMode, share: String, path: List<String>): TargetBrowsePick =
        targetBrowsePick(server, mode, share, path)

    private fun loadBrowse(
        generation: Long,
        server: Server,
        share: String,
        path: List<String>,
        needsShareInput: Boolean = false,
    ) {
        if (needsShareInput) {
            mutableBrowse.value = BrowseState(
                serverId = server.id,
                error = "当前 SMB 客户端不支持枚举共享列表（smbj 0.14 无 RAP/SAMR），请先输入共享名。",
            )
            return
        }
        act(null) {
            if (generation != browseGeneration) return@act
            // 2026-11-03：顺序核心在 SettingsProbe.runBrowse——取密
            // 绑定捕获 Server 的 configVersion，取密前后都过 generation；漂移/缺密统一作为
            // Failure 走 browseOutcomeState 的失败收尾（清 entries、清 listedOk），与列举失败
            // 一致，不再各自 copy 写错。晚到请求（isCurrent=false）返回 null，不发布。
            val outcome = probe.runBrowse(server, share, path, { id, configVersion ->
                repository.serverPassword(id, configVersion)
            }) { generation == browseGeneration } ?: return@act
            when (outcome) {
                is SmbBrowseOutcome.Failure -> {
                    if (path.isNotEmpty() && outcome.message.contains("路径不存在")) {
                        loadBrowse(generation, server, share, emptyList())
                        mutableBrowse.value = mutableBrowse.value.copy(fallbackNote = "起始目录不存在，已回退到共享根。")
                    } else {
                        mutableBrowse.value = browseOutcomeState(mutableBrowse.value, share, path, outcome)
                    }
                }
                else -> mutableBrowse.value = browseOutcomeState(mutableBrowse.value, share, path, outcome)
            }
        }
    }

    /** Referential-integrity delete: a server with targets pointing at it, or one still referenced by an
     *  active (non-terminal) upload job through its frozen identity, is refused with an honest message. */
    fun deleteServer(server: Server, onDeleted: () -> Unit) = act(null, exclusive = true) {
        when (repository.deleteServer(server.id)) {
            is cn.vectory.shutterdown.core.VaultResult.Success -> notifySaved(onDeleted)
            is cn.vectory.shutterdown.core.VaultResult.Rejected -> fail("无法删除：仍有目标指向该服务器，或仍有进行中的上传任务引用它。请先处理其目标与未完成的任务。")
            else -> fail("删除失败，请重试。")
        }
    }

    /** 2026-11-05 后的语义：删除目标时，引用它的未完成任务自动回退"导入后未整理"、任务随之
     *  消失；仅不可自动回退的项（上传中/提交未决/待核对/冲突/远端临时文件未清）被拒绝，原因由
     *  repository 以中文给出（按任务建立时冻结的身份匹配，免疫后来的编辑）。 */
    fun deleteTarget(target: Target, onDeleted: () -> Unit) = act(null, exclusive = true) {
        when (val result = repository.deleteTarget(target.id)) {
            is cn.vectory.shutterdown.core.VaultResult.Success -> notifySaved(onDeleted)
            is cn.vectory.shutterdown.core.VaultResult.Rejected ->
                fail(if (result.reason.isNotBlank()) result.reason else "无法删除该目标，请先处理引用它的未完成任务。")
            else -> fail("删除失败，请重试。")
        }
    }

    fun clearMessage() { mutableUi.update { it.copy(message = null) } }
    fun clearError() { mutableUi.update { it.copy(error = null) } }

    /**
     * 保存成功的一次性完成回调：绑定本次保存操作本身，主线程派发；替代旧的
     * 全局 savedCount 计数比较（跨进程不可比：新进程从 0 起，恢复的表单会被误判"已保存"）。
     */
    private fun notifySaved(onSaved: () -> Unit) {
        viewModelScope.launch(Dispatchers.Main) { onSaved() }
    }

    /**
     * 凭据指纹：见同名顶层函数（SettingsProbe.kt，测试可注入）。只用于相等性
     * 比对（"测的就是存的"），不落库、不展示。
     */

    private var activeOperations = 0

    private fun act(password: CharArray? = null, exclusive: Boolean = false, block: suspend () -> Unit) {
        viewModelScope.launch {
            // Serialize form writes. Browsing can start a follow-up request as part of its fallback.
            if (exclusive && activeOperations > 0) {
                password?.fill('\u0000')
                return@launch
            }
            activeOperations++
            mutableUi.update { it.copy(busy = true, error = null) }
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (_: kotlinx.coroutines.CancellationException) {
            } catch (_: Exception) {
                fail("操作失败，请重试")
            } finally {
                password?.fill('\u0000')
                activeOperations--
                mutableUi.update { it.copy(busy = activeOperations > 0) }
            }
        }
    }

    private fun message(text: String) { mutableUi.update { it.copy(message = text) } }
    private fun fail(text: String) { mutableUi.update { it.copy(error = text) } }

    companion object {
        fun factory(application: Application, repository: VaultRepository): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = SettingsViewModel(application, repository) as T
            }
    }
}

/**
 * 纯逻辑（2026-11-03，可 JVM 单测）：复用已保存密码的取密结果分类。
 * [fetch] 通常是 `repository.serverPassword(id, captured.configVersion)`——版本绑定取密：
 * 行版本已越过捕获值时抛 [cn.vectory.shutterdown.core.TargetDriftIOException]（解密边界、读密文
 * 之前），此处归为 [Drifted]，调用方必须**不取密、不调远端**，提示刷新/重新发起。
 */
internal sealed interface SavedCredentialResolution {
    data class Password(val password: CharArray) : SavedCredentialResolution
    data object Drifted : SavedCredentialResolution
    data object Missing : SavedCredentialResolution
}

internal inline fun savedCredentialResolution(fetch: () -> CharArray?): SavedCredentialResolution =
    try {
        when (val password = fetch()) {
            null -> SavedCredentialResolution.Missing
            else -> SavedCredentialResolution.Password(password)
        }
    } catch (e: TargetDriftIOException) {
        SavedCredentialResolution.Drifted
    }

/**
 * 纯逻辑（2026-11-05 认证误导性问题，可 JVM 单测）：保存服务器时是否需要阻止——
 * 密码框留空（不换密文）且存在与将保存行**连接配置一致、但凭据指纹不同**的 passedDraft，
 * 即用户刚用另一个密码测试成功却没保存它。此时静默保存会让旧密码继续生效、测试结果
 * 与实际凭据脱节；调用方应阻止并说明"将保留旧密码，刚才测试的密码不会生效"。
 * 已保存指纹为 null（新服务器/无密文）不触发：无"旧密码"可保留。
 */
internal fun draftPasswordKeptSilently(
    passedDraft: cn.vectory.shutterdown.core.RetestRules.TestedDraft?,
    serverId: String,
    host: String,
    port: Int,
    username: String,
    savedFingerprint: String?,
): Boolean = passedDraft != null && savedFingerprint != null &&
    (passedDraft.serverId == null || passedDraft.serverId == serverId) &&
    passedDraft.host == host.trim() &&
    passedDraft.port == port &&
    passedDraft.username == username.trim() &&
    passedDraft.credentialFingerprint != savedFingerprint

/**
 * 纯函数（2026-11-02可 JVM 单测）：浏览结果落地。
 * - 成功：该目录成为当前目录，且打上 listedOk（最近一次列举成功 → 可"选定"）；
 * - 失败：保留最后成功目录（不改写 share/path），清空条目、撤销可选定标记，错误就地展示。
 */
internal fun browseOutcomeState(
    current: SettingsViewModel.BrowseState,
    attemptedShare: String,
    attemptedPath: List<String>,
    outcome: SmbBrowseOutcome,
): SettingsViewModel.BrowseState = when (outcome) {
    is SmbBrowseOutcome.Entries -> current.copy(
        share = attemptedShare,
        path = attemptedPath,
        loading = false,
        error = null,
        entries = outcome.entries,
        listedOk = true,
    )
    is SmbBrowseOutcome.Failure -> current.copy(
        loading = false,
        entries = emptyList(),
        error = outcome.message,
        listedOk = false,
    )
    else -> current.copy(loading = false, listedOk = false)
}
