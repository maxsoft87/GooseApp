package app.goose.mobile

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import app.goose.acp.TransportConfig

/**
 * Настройки подключения. Всё в одном SharedPreferences: приложение маленькое,
 * Room тут не нужен, а секретный ключ должен уметь исчезать вместе с приложением.
 */
class Prefs(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString(KEY_URL, "").orEmpty()
        set(value) = sp.edit().putString(KEY_URL, value.trim()).apply()

    var secretKey: String
        get() = sp.getString(KEY_KEY, "").orEmpty()
        set(value) = sp.edit().putString(KEY_KEY, value.trim()).apply()

    var allowAnyCert: Boolean
        get() = sp.getBoolean(KEY_ANY_CERT, true)
        set(value) = sp.edit().putBoolean(KEY_ANY_CERT, value).apply()

    /**
     * Рабочая директория для новых чатов.
     *
     * Храним нормализованной (без хвостового `/`): путь участвует в сравнении с
     * тем, что вернул сервер, а `/home/user/projects/app` и `/home/user/projects/app/` для `==` — разные строки.
     */
    var workdir: String
        get() = sp.getString(KEY_WORKDIR, "").orEmpty()
        set(value) {
            val clean = Workdirs.normalize(value)
            sp.edit().putString(KEY_WORKDIR, clean).apply()
            if (clean.isNotBlank()) rememberDir(clean)
        }

    /**
     * Недавние рабочие директории, свежая впереди.
     *
     * Разделитель — перевод строки: в имени пути его не бывает, а `:` и `,`
     * встречаются и в unix-, и в windows-именах.
     */
    var recentDirs: List<String>
        get() = sp.getString(KEY_RECENT_DIRS, "").orEmpty()
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotBlank() }
        set(value) = sp.edit().putString(KEY_RECENT_DIRS, value.joinToString("\n")).apply()

    /** Запомнить путь как недавний, не плодя повторов одного и того же каталога. */
    fun rememberDir(dir: String) {
        val clean = Workdirs.normalize(dir)
        if (clean.isBlank()) return
        recentDirs = (listOf(clean) + recentDirs.filterNot { Workdirs.normalize(it) == clean })
            .take(MAX_RECENT_DIRS)
    }

    var autoApprove: Boolean
        get() = sp.getBoolean(KEY_AUTO_APPROVE, false)
        set(value) = sp.edit().putBoolean(KEY_AUTO_APPROVE, value).apply()

    /**
     * Показывать ли карточки инструментов в ленте. По умолчанию выключено: на
     * экране телефона карточка инструмента — шум между текстом агента, а ход
     * всё равно видно по рассуждению и по индикатору. Рассуждение (thought)
     * этим переключателем не трогается.
     */
    var showTools: Boolean
        get() = sp.getBoolean(KEY_SHOW_TOOLS, false)
        set(value) = sp.edit().putBoolean(KEY_SHOW_TOOLS, value).apply()

    /**
     * Держать ли соединение с сервером постоянно, а не только на время хода.
     *
     * По умолчанию включено: жалоба была не на расход батареи, а на обрыв при
     * блокировке, а страж, который поднимается только на ход, на Android 12+
     * рискует не подняться вовсе (пуск foreground-сервиса из фона запрещён).
     * Постоянный страж поднимается один раз, пока приложение ещё на переднем
     * плане, и больше от фона не зависит.
     *
     * В выключенном виде соединение живёт как раньше — только на ход и
     * переподключение; переключатель оставлен именно для тех, кому важен расход.
     */
    var keepAlive: Boolean
        get() = sp.getBoolean(KEY_KEEP_ALIVE, true)
        set(value) = sp.edit().putBoolean(KEY_KEEP_ALIVE, value).apply()

    /** 0 — как в системе, 1 — светлая, 2 — тёмная. */
    var theme: Int
        get() = sp.getInt(KEY_THEME, THEME_SYSTEM)
        set(value) = sp.edit().putInt(KEY_THEME, value).apply()

    var lastSessionId: String
        get() = sp.getString(KEY_LAST_SESSION, "").orEmpty()
        set(value) = sp.edit().putString(KEY_LAST_SESSION, value).apply()

    /** Ставим на то, что пользователь уже видел подсказку про батарею EMUI. */
    var batteryHintShown: Boolean
        get() = sp.getBoolean(KEY_BATTERY_HINT, false)
        set(value) = sp.edit().putBoolean(KEY_BATTERY_HINT, value).apply()

    /**
     * Версия, под которой приложение запускались в последний раз.
     *
     * Нужна из-за кэша уведомлений: старые уведомления переживают установку
     * новой APK и перерисовываются не всегда (на EMUI — почти никогда), поэтому
     * после апгрейда в шторке может висеть карточка с прежней иконкой. Сверив
     * эту метку с BuildConfig, приложение один раз снимает все свои уведомления.
     */
    var versionSeen: String
        get() = sp.getString(KEY_VERSION_SEEN, "").orEmpty()
        set(value) = sp.edit().putString(KEY_VERSION_SEEN, value).apply()

    val isConfigured: Boolean get() = serverUrl.isNotBlank()

    fun transport(): TransportConfig = TransportConfig(
        baseUrl = serverUrl,
        secretKey = secretKey,
        allowAnyCert = allowAnyCert,
    )

    fun applyTheme() {
        val mode = when (theme) {
            THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        if (AppCompatDelegate.getDefaultNightMode() != mode) AppCompatDelegate.setDefaultNightMode(mode)
    }

    companion object {
        const val THEME_SYSTEM = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2

        private const val NAME = "goose.prefs"
        private const val KEY_URL = "server_url"
        private const val KEY_KEY = "secret_key"
        private const val KEY_ANY_CERT = "allow_any_cert"
        private const val KEY_WORKDIR = "workdir"
        private const val KEY_RECENT_DIRS = "workdir_recent"

        /** Сколько недавних директорий держим. */
        private const val MAX_RECENT_DIRS = 8
        private const val KEY_AUTO_APPROVE = "auto_approve"
        private const val KEY_SHOW_TOOLS = "show_tools"
        private const val KEY_THEME = "theme"
        private const val KEY_LAST_SESSION = "last_session"
        private const val KEY_BATTERY_HINT = "battery_hint"
        private const val KEY_KEEP_ALIVE = "keep_alive"
        private const val KEY_VERSION_SEEN = "version_seen"
    }
}
