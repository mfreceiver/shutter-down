// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import cn.vectory.shutterdown.core.OpDebugCategory
import cn.vectory.shutterdown.core.OpDebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 2026-11-05：上传前台服务（dataSync 型）。**只作进程生命周期宿主**——startForeground 持有
 * 脱敏通知让系统不因划掉任务/后台内存压力杀死上传进程；队列引擎仍在 [UploadRunHost] 作用域里跑，
 * 服务不触碰会话锁/照片数据（不变量 6：后台任务与锁分离，锁屏不中断上传）。
 * 通知脱敏纪律：只报"正在上传照片 + 已完成张数"，绝不出现文件名、路径、目标主机、照片内容。
 *
 * S1（2026-11-05）：服务自行按 startId 停止。
 * onStartCommand 无条件先 startForeground（满足 startForegroundService 的契约，杜绝
 * "did not then call startForeground()" 崩溃），collector 见 runState==null 后停止；
 * 宿主不再 stopService，消除"块快速结束时 stopService 先于服务 startForeground"的竞态。
 */
class UploadService : Service() {

    private val starts = UploadServiceStarts(
        isIdle = { UploadRunHost.runState.value == null },
        stop = { stopSelfResult(it) },
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "照片上传", NotificationManager.IMPORTANCE_LOW).apply {
                description = "上传在后台继续运行时的状态通知"
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        starts.onStart(
            startId,
            promote = { startInForeground(UploadRunHost.runState.value) },
            startCollector = {
                OpDebugLog.info(OpDebugCategory.SERVICE, "上传前台服务启动")
                collectScope.launch {
                    UploadRunHost.runState.collect {
                        // 主线程处理通知时，后台运行可能已经推进或换场，以当前快照为准。
                        val state = UploadRunHost.runState.value
                        if (state == null) {
                            starts.onIdle()
                        } else {
                            notificationManager().notify(NOTIFICATION_ID, buildNotification(state))
                        }
                    }
                }
            },
        )
        // NOT_STICKY：进程被杀后不自动重启（journal/lease 崩溃恢复交由下一次启动的 resumeAll；
        // 遗留 TRANSFERRING 项按状态口径显示「已中断，点上传继续」，不冒认进行中）。
        return START_NOT_STICKY
    }

    /** targetSdk 34 的 dataSync 超时兜底（当前不会触发；升级 targetSdk 35+ 后系统强制）。 */
    override fun onTimeout(startId: Int) {
        OpDebugLog.info(OpDebugCategory.SERVICE, "上传前台服务超时，自停")
        starts.onTimeout(startId)
    }

    /** targetSdk 35+ 的带类型超时回调（compileSdk 35 可覆盖；同样兜底自停）。 */
    override fun onTimeout(startId: Int, fgsType: Int) {
        OpDebugLog.info(OpDebugCategory.SERVICE, "上传前台服务超时，自停")
        starts.onTimeout(startId)
    }

    override fun onDestroy() {
        OpDebugLog.info(OpDebugCategory.SERVICE, "上传前台服务停止")
        collectScope.cancel()
        super.onDestroy()
    }

    private fun notificationManager(): NotificationManager = getSystemService(NotificationManager::class.java)

    private fun startInForeground(state: UploadRunHost.UploadRunState?) {
        val notification = buildNotification(state)
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun buildNotification(state: UploadRunHost.UploadRunState?): Notification {
        val text = when {
            state == null -> "正在准备上传"
            state.stopping || state.stoppingJob -> if (state.activeItemIds.isEmpty()) {
                "正在停止上传"
            } else {
                "正在完成当前照片（${state.activeItemIds.size} 张）"
            }
            else -> buildString {
                append("已处理 ${state.done}/${maxOf(state.total, state.done + state.activeItemIds.size)} 张")
                if (state.activeItemIds.isNotEmpty()) append(" · ${state.activeItemIds.size} 张处理中")
            }
        }
        // 点击回主界面（脱敏通知本身仍不带任何文件/目标细节）。
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, cn.vectory.shutterdown.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("ShutterDown 正在上传")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET) // 锁屏不泄露任何上传细节
            .setProgress(0, 0, false) // 文本口径即可，不用系统进度条（避免通知冗余）
            .build()
    }

    private val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    companion object {
        private const val CHANNEL_ID = "upload"
        private const val NOTIFICATION_ID = 2001

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, UploadService::class.java))
        }
    }
}


/** Main-thread bookkeeping for one Service instance. Android fences stop requests by start ID. */
internal class UploadServiceStarts(
    private val isIdle: () -> Boolean,
    private val stop: (Int) -> Unit,
) {
    private var latestStartId = 0
    private var collecting = false

    fun onStart(startId: Int, promote: () -> Unit, startCollector: () -> Unit) {
        latestStartId = startId
        // Even a run that ended before onStartCommand must be promoted before requesting a stop.
        promote()
        if (!collecting) {
            collecting = true
            startCollector()
        } else if (isIdle()) {
            // An existing collector will not receive the same null again.
            onIdle()
        }
    }

    fun onIdle() {
        if (isIdle()) stop(latestStartId)
    }

    fun onTimeout(startId: Int) = stop(startId)
}
