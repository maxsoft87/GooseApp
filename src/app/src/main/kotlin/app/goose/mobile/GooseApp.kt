package app.goose.mobile

import android.app.Application
import android.os.Bundle
import java.util.concurrent.atomic.AtomicInteger
import androidx.appcompat.app.AppCompatDelegate

/**
 * Точка сборки приложения: настройки, соединение и счётчик открытых активностей.
 *
 * Счётчик нужен, чтобы понимать, ругаться ли уведомлением: если пользователь
 * смотрит в чат — уведомление не нужно.
 */
class GooseApp : Application() {

    lateinit var prefs: Prefs
        private set
    lateinit var notifications: NotificationHelper
        private set
    lateinit var connection: GooseConnection
        private set

    private val foregroundCount = AtomicInteger(0)

    val isForeground: Boolean get() = foregroundCount.get() > 0

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        AppCompatDelegate.setDefaultNightMode(
            when (prefs.theme) {
                Prefs.THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                Prefs.THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            },
        )
        notifications = NotificationHelper(this)
        connection = GooseConnection(this)

        // Смена сборки — повод снять все свои уведомления. Старые карточки
        // переживают установку новой APK и на EMUI перерисовываются редко:
        // именно так в шторке и остаётся прежний логотип, когда в файле он уже
        // новый. Разовый cancelAll при старте под новой версией дешевле, чем
        // уговаривать систему обновить иконку.
        val versionTag = "${BuildConfig.VERSION_NAME}+${BuildConfig.BUILD_CODE}-${BuildConfig.GIT_SHA}"
        if (prefs.versionSeen != versionTag) {
            notifications.cancelAll()
            prefs.versionSeen = versionTag
        }

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: android.app.Activity) {
                foregroundCount.incrementAndGet()
            }

            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityPreStopped(activity: android.app.Activity) {
                // Порядок важен: стража просим, пока приложение ещё считается
                // передним (это последнее легальное окно для foreground-сервиса),
                // и только потом уменьшаем счётчик.
                connection.holdForBackground()
                foregroundCount.updateAndGet { (if (it > 0) it else 1) - 1 }
            }

            override fun onActivityStopped(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })
    }
}
