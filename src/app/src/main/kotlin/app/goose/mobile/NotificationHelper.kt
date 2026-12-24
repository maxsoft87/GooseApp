package app.goose.mobile

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * Уведомление о готовом ответе: длинный ход агента легко делается фоном, а на
 * EMUI в это время приложение лучше не держать открытым.
 */
class NotificationHelper(private val context: Context) {

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL) == null) {
                val channel = NotificationChannel(
                    CHANNEL,
                    context.getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.notif_channel_desc)
                    enableVibration(true)
                }
                manager.createNotificationChannel(channel)
            }
            if (manager.getNotificationChannel(SERVICE_CHANNEL) == null) {
                // Канал стража IMPORTANCE_LOW и без вибрации: он висит всё время
                // хода агента и может появиться, когда телефон лежит в кармане с
                // заблокированным экраном. Звенеть и дрожать каждый раз — хуже,
                // чем молчаливая иконка в статус-баре.
                val channel = NotificationChannel(
                    SERVICE_CHANNEL,
                    context.getString(R.string.service_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.service_channel_desc)
                    enableVibration(false)
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    /**
     * Уведомление foreground-сервиса [GooseForegroundService].
     *
     * Оно обязательное (setOngoing): система снимает процесс только вместе с ним,
     * поэтому swipe-уведомление не должно убивать соединение незаметно. Кнопка
     * «Остановить» — честный выход: она гасит стража, а чат продолжает жить в
     * [GooseConnection], просто без гарантии пережить блокировку.
     *
     * Картинку в уведомление не ставим намеренно — см. [notifyDone].
     */
    fun buildServiceNotification(text: String): Notification {
        return NotificationCompat.Builder(context, SERVICE_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent())
            .addAction(R.drawable.ic_stop, context.getString(R.string.stop), stopServiceIntent())
            .build()
    }

    /**
     * Снимает все уведомления приложения.
     *
     * Нужно один раз после обновления версии: уведомления, оставшиеся от прежней
     * сборки, показывают старый текст, который уже не соответствует
     * действительности. Страж к этому моменту не запущен (он в этом же процессе),
     * своё уведомление он поднимет заново при старте.
     */
    fun cancelAll() {
        runCatching { NotificationManagerCompat.from(context).cancelAll() }
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(context, SessionsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            SERVICE_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun stopServiceIntent(): PendingIntent {
        val intent = Intent(context, GooseForegroundService::class.java).apply {
            action = GooseForegroundService.ACTION_STOP
        }
        return PendingIntent.getService(
            context,
            SERVICE_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * В уведомлении только smallIcon — силуэт из [R.drawable.ic_notification].
     *
     * Раньше сюда ещё подставляли largeIcon с цветным логотипом, но в шторке он
     * выглядел чужим: два одинаковых значка рядом (силуэт и карточка) читаются
     * как два разных приложения, а на EMUI largeIcon к тому же урезается до
     * размера, на котором логотип превращается в пятно.
     */
    fun notifyDone(sessionId: String, title: String?, failed: Boolean, detail: String?) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return

        val head = if (failed) {
            context.getString(R.string.notif_failed_title)
        } else {
            context.getString(R.string.notif_done_title)
        }
        val body = listOfNotNull(title?.takeIf { it.isNotBlank() }, detail?.takeIf { it.isNotBlank() })
            .joinToString(" — ")
            .ifBlank { context.getString(R.string.app_name) }

        val notification: Notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(head)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openSessionIntent(sessionId))
            .build()

        try {
            manager.notify(sessionId.hashCode(), notification)
        } catch (_: SecurityException) {
            // Разрешения на уведомления нет — молча пропускаем, это не ошибка чата.
        }
    }

    private fun openSessionIntent(sessionId: String): PendingIntent {
        val intent = Intent(context, ChatActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(ChatActivity.EXTRA_SESSION_ID, sessionId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            sessionId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        private const val CHANNEL = "goose.turns"
        private const val SERVICE_CHANNEL = "goose.service"

        /** Идентификатор уведомления стража: он же фигурирует в startForeground. */
        const val SERVICE_NOTIFICATION_ID = 1001

        private const val SERVICE_REQUEST_CODE = 1001
    }
}
