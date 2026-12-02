package io.github.mangi.eta.agent.display

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType

internal object VirtualScreenNotification {
    private const val CHANNEL = "eta_virtual_screen"
    private const val ID = 1110

    fun show(context: Context, sessionId: String) {
        if (android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL, context.getString(R.string.virtual_screen_notification_channel), NotificationManager.IMPORTANCE_LOW,
            ))
            val open = PendingIntent.getActivity(context, 0,
                android.content.Intent(context, io.github.mangi.eta.ui.MainActivity::class.java)
                    .setData(Uri.parse("eta-virtual-screen://view/$sessionId"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            manager.notify(sessionId, ID, Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.virtual_screen_notification_title))
                .setContentText(context.getString(R.string.virtual_screen_notification_content))
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).build())
        }.onFailure { AndroidAgentLogger.warn("Virtual screen notification failed: type=${it.safeLogType()}") }
    }

    fun cancel(context: Context, sessionId: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(sessionId, ID)
    }

    /**
     * 撤掉「回到灵屏」常驻通知。
     *
     * 该通知是 ongoing 的，早前全仓没有任何 cancel 调用：
     * 用户从接管页跳到真机后它就永久挂在通知栏，只能靠杀进程消失。
     * 调用点：接管页销毁、会话关闭。
     */
    fun cancelReturn(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(RETURN_TAG, RETURN_ID)
        }.onFailure { AndroidAgentLogger.warn("Cancel lingscreen return notification failed: type=${it.safeLogType()}") }
    }

    /** v2：旧 ID 一旦被系统建过就可能已被降级/关闭，重开渠道才能保证 heads-up。 */
    private const val RETURN_CHANNEL = "eta_lingscreen_return"

    /**
     * 「回到灵屏」通知的 tag + id。
     *
     * 早前这里是无 tag 的 `notify(id, ...)`，而同包同 UID 的 AgentTaskJobService 的重试通知
     * 用了同一个 id 且同样不带 tag：无 tag 的 cancel 按 id 全局匹配，撤任一条都会把对方那条
     * 一起撤掉（任务重试通知消失，或「回到灵屏」常驻条被任务流程误撤）。
     * 现在两条都带 tag 成对收发，并把 id 挪到独占号段 1125（全仓通知 id 无其它占用）。
     */
    private const val RETURN_TAG = "eta.vscreen.return"
    private const val RETURN_ID = 1125

    /** 灵屏指令运行完毕后，走一条高优先级通知通道，由 ColorOS 尽量归入流体云展示。 */
    /**
     * 任务结束通知：用户离开手机时，这是唯一的结果反馈。
     *
     * 三点必须注意：
     * 1. 不能受「会话是否还在」影响——会话被接管/替换过就提前 return，通知就永远不发；
     * 2. 渠道用 v2：旧渠道 ID 一旦被系统或用户降级，再提高重要性无效；
     * 3. 正文取结果摘要并截断：完整结果在 App 里看，通知栏只给一句能读懂的话。
     */
    /**
     * 「回到灵屏」常驻通知：从接管页跳到真机后挂出来，点它回到接管页。
     * 用独立 ID，不和任务完成通知抢位置。
     */
    fun showReturnToLingscreen(context: Context, pkg: String) {
        if (android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(
                RETURN_CHANNEL,
                "回到灵屏",
                NotificationManager.IMPORTANCE_DEFAULT,
            ))
            val open = PendingIntent.getActivity(
                context,
                RETURN_ID,
                Intent(context, TakeoverActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            manager.notify(RETURN_TAG, RETURN_ID, Notification.Builder(context, RETURN_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.lingscreen_return_title))
                .setContentText(context.getString(R.string.lingscreen_return_body, pkg))
                .setCategory(Notification.CATEGORY_STATUS)
                .setOngoing(true)
                .setContentIntent(open).build())
            io.github.mangi.eta.core.EtaTrace.log("lingscreen.jump", "pkg=" + pkg)
        }.onFailure {
            io.github.mangi.eta.core.EtaTrace.log("lingscreen.jump.fail", "type=${it.safeLogType()}")
        }
    }
}
