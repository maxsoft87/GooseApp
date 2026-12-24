package app.goose.mobile

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService

/**
 * Страж соединения.
 *
 * Процесс обязан переживать блокировку экрана, иначе гаснет экран, CPU уходит в
 * doze, Wi-Fi — в power save, а EMUI вдобавок снимает фоновые процессы; итог —
 * WebSocket встаёт ровно посреди ответа. Foreground-уведомление говорит системе
 * «этот процесс трогать нельзя», partial wake lock не даёт уснуть CPU, Wi-Fi
 * lock — радиомодулю.
 *
 * Соединение живёт не здесь, а в [GooseConnection] (то есть в [GooseApp]), и
 * это принципиально: сервис только держит процесс, поэтому его остановка —
 * штатное событие, а не оборванный чат. Возвращается к пользователю тот же
 * транскрипт, что и был.
 *
 * ## Два режима удержания
 *
 * [KeeperMode.ACTIVE] — идёт ход, ждёт разрешения или переподключение: CPU и
 * радио держим непрерывно, потому что терять секунды нельзя.
 *
 * [KeeperMode.IDLE] — хода нет, но пользователь просил держать соединение
 * включённым. Держать CPU будным круглосуточно нельзя (телефон сядет за ночь),
 * поэтому wake lock берётся короткими импульсами по будильнику
 * [ACTION_PULSE], а между импульсами телефон спит. Будильник — единственный
 * сигнал, который доходит в doze: `Handler` и `delay()` там не звенят, потому
 * что будить ими нечем. Импульс заодно пинает [GooseConnection.onWakePulse], то
 * есть раз в интервал соединение проверяется по-настоящему.
 *
 * Интервал будильника система в doze ужимает до своего минимума (порядка
 * 15 минут для приложения вне белого списка батареи) — это потолок того, что
 * можно сделать без системных прав. Белый список оптимизации батареи снимает
 * ужимку, поэтому приложение и просит его один раз при первом подключении.
 */
class GooseForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var mode: KeeperMode = KeeperMode.NONE
    private var screenReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // startForeground обязаны прозвучать сразу после запуска, иначе система
        // сама остановит сервис с ANR. Поэтому сначала уведомление, потом всё
        // остальное — и обязательно до любой долгой работы.
        mode = connection().keeperModeNow()
        promote()
        registerScreenReceiver()
        applyHold()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // Кнопка «Остановить» выключает дежурство в настройках — иначе
            // наблюдатель в GooseConnection поднял бы сервис обратно.
            connection().dismissByUser()
            stopSelf()
            return START_NOT_STICKY
        }
        // null-intent — это перезапуск системы после того, как нас всё-таки
        // сняли. Если держать уже нечего, будить процесс ни к чему.
        if (intent == null && !connection().keeperNeeded) {
            stopSelf()
            return START_STICKY
        }
        // Причина могла смениться (ход → переподключение → дежурство) — заново
        // пересчитываем и подпись, и набор lock'ов.
        promote()
        applyHold()
        // Импульс по будильнику: раз нас разбудили, соединение проверяем.
        if (intent?.action == ACTION_PULSE) {
            wakeLockPulse()
            connection().onWakePulse()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        cancelPulse()
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
        releaseLocks()
        NotificationManagerCompat.from(this).cancel(NotificationHelper.SERVICE_NOTIFICATION_ID)
        // Если нас сняли не по нашей воле, соединение должно об этом узнать —
        // иначе оно будет считать стража живым и не попробует запуститься снова.
        connection().keeperStoppedBySystem()
        super.onDestroy()
    }

    private fun connection(): GooseConnection = (application as GooseApp).connection

    /**
     * Выйти в foreground с уведомлением.
     *
     * Отказ возможен (фон, отказ в разрешении на уведомления, OEM-политика), а
     * молчаливый отказ — это ровно тот баг, из-за которого «соединение всё равно
     * рвётся»: сервис запустили, стража нет, пользователь ничего не видит.
     * Поэтому при провале даём системе секунду и пробуем один раз ещё; не
     * помогло — останавливаем себя, чтобы [GooseConnection] сбросил флаг и
     * попробовал подняться на следующем легальном окне (уход в фон, разблокировка).
     */
    private fun promote() {
        val text = getString(connection().keeperTextRes())
        val result = runCatching {
            startForeground(NotificationHelper.SERVICE_NOTIFICATION_ID, notification(text))
        }
        if (result.isSuccess) return
        Log.w(TAG, "startForeground не прошёл, повторяю через секунду", result.exceptionOrNull())
        Handler(mainLooper).postDelayed({
            val retry = runCatching {
                startForeground(NotificationHelper.SERVICE_NOTIFICATION_ID, notification(text))
            }
            if (retry.isFailure) {
                Log.w(TAG, "startForeground не прошёл повторно — останавливаюсь")
                stopSelf()
            }
        }, PROMOTE_RETRY_MS)
    }

    private fun notification(text: String): Notification =
        (application as GooseApp).notifications.buildServiceNotification(text)

    /**
     * Набор lock'ов по текущему режиму.
     *
     * [KeeperMode.ACTIVE] — wake lock на весь максимум и wifi lock: терять секунды
     * в середине хода дороже, чем потратить батарею. [KeeperMode.IDLE] — wake lock
     * не держим вовсе (иначе CPU не спит никогда), только радио и импульсы.
     */
    private fun applyHold() {
        val next = connection().keeperModeNow()
        mode = next
        ensureWifiLock()
        when (next) {
            KeeperMode.ACTIVE -> {
                cancelPulse()
                acquireWakeLock(MAX_HOLD_MS)
            }

            KeeperMode.IDLE -> {
                // Радио держим: сокету нужен адрес на том же интерфейсе, а
                // transition Wi-Fi → мобильная сеть обрывает соединение дороже,
                // чем стоит этот lock.
                schedulePulse()
            }

            KeeperMode.NONE -> {
                cancelPulse()
                releaseWakeLock()
                releaseWifiLock()
            }
        }
    }

    /**
     * Wake lock берётся без reference counting: повторный acquire только
     * продлевает срок, а release достаточно одного. Держим с таймаутом —
     * «бессрочно» означает разрядить телефон, если мы не дойдём до onDestroy.
     */
    private fun acquireWakeLock(timeoutMs: Long) {
        if (wakeLock == null) {
            val power = getSystemService<PowerManager>()
            if (power != null) {
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG).apply {
                    setReferenceCounted(false)
                }
            }
        }
        wakeLock?.acquire(timeoutMs)
    }

    /** Короткое пробуждение CPU, чтобы успеть уйти в сеть и поднять сокет. */
    private fun wakeLockPulse() {
        acquireWakeLock(PULSE_HOLD_MS)
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.release() }
    }

    /**
     * Wi-Fi lock живёт, пока живёт страж.
     *
     * У WifiLock публичный API знает только acquire() без аргументов: таймаута у
     * него нет. Бессрочным это не делает — lock принадлежит процессу, а процесс
     * живёт ровно столько, сколько foreground-сервис: release в onDestroy
     * освобождает радио, а если процесс всё же умрёт, ядро снимает lock вместе
     * с ним.
     */
    private fun ensureWifiLock() {
        if (wifiLock == null) {
            val wifi = getSystemService<WifiManager>()
            if (wifi != null) {
                wifiLock = wifi.createWifiLock(wifiLockMode(), WIFI_TAG).apply {
                    setReferenceCounted(false)
                }
            }
        }
        val wifi = wifiLock
        if (wifi != null && !wifi.isHeld) wifi.acquire()
    }

    private fun releaseWifiLock() {
        runCatching { wifiLock?.release() }
        wifiLock = null
    }

    /**
     * FULL_LOW_LATENCY появился только в Android 10; до него то же самое делал
     * FULL_HIGH_PERF. Оба сегодня помечены устаревшими в пользу низкоуровневых
     * API, которых у приложения нет — для удержания сокета это по-прежнему
     * штатный способ.
     */
    @Suppress("DEPRECATION")
    private fun wifiLockMode(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
    } else {
        WifiManager.WIFI_MODE_FULL_HIGH_PERF
    }

    // --- импульсы и экран --------------------------------------------------

    private fun pulseIntent(): PendingIntent {
        val intent = Intent(this, GooseForegroundService::class.java).setAction(ACTION_PULSE)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        // Тот же requestCode, но другой тип PendingIntent: система различает их,
        // а FLAG_UPDATE_CURRENT обновляет уже поставленный будильник, вместо того
        // чтобы множить новые.
        return PendingIntent.getService(this, PULSE_REQUEST_CODE, intent, flags)
    }

    private fun schedulePulse() {
        val alarms = getSystemService<AlarmManager>() ?: return
        runCatching {
            // setAndAllowWhileIdle — единственный вид будильника, который
            // доходит в doze и не требует разрешения на точные alarms.
            alarms.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + PULSE_INTERVAL_MS,
                pulseIntent(),
            )
        }
    }

    private fun cancelPulse() {
        val alarms = getSystemService<AlarmManager>() ?: return
        runCatching { alarms.cancel(pulseIntent()) }
    }

    /**
     * Подписка на экран. Нужна не для того, чтобы что-то брать при блокировке, а
     * наоборот — разбудить соединение при разблокировке: человек открывает
     * телефон и хочет увидеть ответ сейчас, а не когда OkHttp заметит смерть
     * пира по пингу.
     *
     * ACTION_SCREEN_ON/OFF/USER_PRESENT — защищённые системные широковещательные
     * сообщения, они не приходят от чужих приложений, поэтому receiver
     * регистрируется как неэкспортируемый.
     */
    private fun registerScreenReceiver() {
        if (screenReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> connection().revive()
                    Intent.ACTION_SCREEN_OFF -> if (mode == KeeperMode.IDLE) schedulePulse()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        screenReceiver = receiver
    }

    private fun releaseLocks() {
        releaseWakeLock()
        releaseWifiLock()
    }

    companion object {
        /** Снять стража, не убивая соединение — его вешает уведомление. */
        const val ACTION_STOP = "app.goose.mobile.action.STOP_KEEPER"

        /** Импульс по будильнику: проверить соединение и коротко подержать CPU. */
        const val ACTION_PULSE = "app.goose.mobile.action.PULSE_KEEPER"

        private const val TAG = "GooseKeeper"

        private const val WAKE_TAG = "goose:keeper"
        private const val WIFI_TAG = "goose:keeper:wifi"

        private const val PULSE_REQUEST_CODE = 1002

        /** Сколько подождать перед второй попыткой startForeground. */
        private const val PROMOTE_RETRY_MS = 1_000L

        /**
         * Как часто будить телефон в режиме дежурства. Меньше минуты система в
         * doze не даст в любом случае, а чаще — заметный расход.
         */
        private const val PULSE_INTERVAL_MS = 60_000L

        /** Сколько CPU спит между импульсами: хватает на GET /status и reconnect. */
        private const val PULSE_HOLD_MS = 5_000L

        /** Больше часа ход не живёт никогда; это страховка от «никогда не отпустит». */
        private const val MAX_HOLD_MS = 60L * 60L * 1000L
    }
}
