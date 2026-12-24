package app.goose.mobile

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.getSystemService

/**
 * Белый список оптимизации батареи и автозапуск EMUI.
 *
 * EMUI агрессивно морозит фон, и длинный ход агента доживает не всегда.
 * Прямого API «добавить в белый список» без системных прав нет, поэтому
 * ведём пользователя в нужные экраны — на Huawei их двое, и ни один не
 * гарантирован на конкретной прошивке.
 *
 * Порядок такой: сначала диалог «не оптимизировать батарею» — он закрывает
 * вопрос одним нажатием. Затем автозапуск EMUI: именно он снимает
 * foreground-сервис, даже когда оптимизация батареи уже отключена. Если не
 * открылось ничего, остаётся общая страница приложения плюс прямая подсказка
 * словами.
 *
 * Логика живёт отдельно от [SettingsActivity] потому, что тот же экран нужен
 * сразу после первого подключения к серверу: пока пользователь не трогал
 * настройки, соединение уже может рваться.
 */
object BatteryHelp {

    /** Какой исход у попытки открыть системный экран. */
    enum class Result {
        /** Системный экран открылся — пользователь что-то увидит. */
        Opened,

        /** Открыть нечего: остаётся только объяснить руками. */
        NothingOpened,
    }

    /** Мы уже в белом списке оптимизации батареи? */
    fun isIgnoring(activity: Activity): Boolean {
        val power = activity.getSystemService<PowerManager>() ?: return false
        return runCatching { power.isIgnoringBatteryOptimizations(activity.packageName) }.getOrDefault(false)
    }

    /**
     * Просим систему не оптимизировать наше приложение.
     *
     * Возвращаем [Result.Opened], только если действительно что-то открыли:
     * вызов вслепую на прошивке без нужной активности выглядел бы как «сделали»,
     * хотя пользователь не увидел бы ничего.
     */
    fun open(activity: Activity): Result {
        if (!isIgnoring(activity)) {
            val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.fromParts("package", activity.packageName, null))
            if (startQuietly(activity, request)) return Result.Opened
        }
        for (name in EMUI_AUTOSTART_ACTIVITIES) {
            val component = ComponentName.unflattenFromString(name) ?: continue
            if (startQuietly(activity, Intent().setComponent(component))) return Result.Opened
        }
        val fallbacks = listOf(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", activity.packageName, null)),
        )
        for (intent in fallbacks) {
            if (startQuietly(activity, intent)) return Result.Opened
        }
        return Result.NothingOpened
    }

    /**
     * Запуск чужого системного экрана вслепую: на этой прошивке его может не
     * быть, а [SecurityException] — штатный ответ EMUI на закрытую для
     * сторонних приложений активность. Молча переходим к следующему варианту.
     */
    private fun startQuietly(activity: Activity, intent: Intent): Boolean = runCatching {
        activity.startActivity(intent)
    }.isSuccess

    /**
     * Экраны автозапуска EMUI в порядке правдоподобия. Активности меняются
     * от оболочки к оболочке (EMUI 12/13/14/15, HarmonyOS), поэтому список
     * перебирается целиком, а не выбирается по версии: версия прошивки
     * определяется ненадёжно, а лишний невнятный экран дешевле, чем молча
     * убитый сервис.
     */
    private val EMUI_AUTOSTART_ACTIVITIES = listOf(
        "com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity",
        "com.huawei.systemmanager/.appcontrol.activity.StartupAppControlActivity",
        "com.huawei.systemmanager/.optimize.process.ProtectActivity",
        "com.huawei.systemmanager/.optimize.autostartmanage.AutostartSettingActivity",
    )
}
