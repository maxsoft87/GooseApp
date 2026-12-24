package app.goose.mobile

import app.goose.acp.SessionInfo

/**
 * Рабочие директории на стороне сервера.
 *
 * Здесь намеренно нет Android: сравнение путей, короткое имя для чипа и сборка
 * списка кандидатов — ровно то, что стоит проверить юнит-тестом без телефона и
 * без сервера.
 *
 * Листинга файловой системы у клиента нет и взять его неоткуда: в ACP нет
 * метода каталога, а просить сервер выполнить команду ради показа папок — значит
 * заставить чужую машину работать на наш диалог. Поэтому настоящими путями
 * клиент считает те, что сервер уже назвал сам: `working_dir` в записях
 * `session/list` и `cwd` в `_goose/unstable/session/info`.
 */
object Workdirs {

    /**
     * Путь к сравнению и хранению: обрезаны пробелы, убран хвостовой разделитель.
     *
     * `/home/user/projects/goose-app` и `/home/user/projects/goose-app/` — одна директория, но для `==` это разные
     * строки, и чип показывал бы «изменение», которого не было.
     */
    fun normalize(path: String): String {
        val trimmed = path.trim()
        if (trimmed.length <= 1) return trimmed
        return trimmed.trimEnd('/', '\\').ifBlank { ROOT }
    }

    /**
     * Короткое имя для чипа: `/home/user/projects/goose-app` → `goose-app`.
     *
     * Корень остаётся `/`: пустая подпись рядом с иконкой читается как сломанный
     * чип, а `/` — как понятный адрес. Полный путь при этом живёт в подсказке.
     */
    fun shortName(path: String): String {
        val clean = normalize(path)
        if (clean.isEmpty() || clean == ROOT) return clean
        return clean.substringAfterLast('/').substringAfterLast('\\').ifBlank { clean }
    }

    /**
     * Похоже ли на абсолютный путь. Goose принимает только абсолютные, и
     * локальная проверка дешевле, чем гадать по ответу сервера.
     *
     * Windows-вариант (`C:\Users\me`) поддержан: сервер goose собирается и под
     * Windows тоже.
     */
    fun isAbsolute(path: String): Boolean {
        val clean = normalize(path)
        return clean.startsWith("/") || WINDOWS_ROOT.matches(clean)
    }

    /**
     * Кандидаты в диалог выбора: сначала то, что назвал вызывающий (текущая
     * директория, путь по умолчанию, недавние), затем папки, в которых реально
     * шли чаты.
     *
     * [sessions] приходят уже отсортированными по свежести — так их держит
     * [GooseConnection]; здесь порядок только сохраняется, но не пересчитывается.
     * Повторы убираются: у проекта с десятком чатов одна директория в списке
     * выглядела бы как десять.
     */
    fun candidates(sessions: List<SessionInfo>, preferred: List<String>, limit: Int = MAX_CHOICES): List<String> {
        val seen = LinkedHashSet<String>()
        (preferred + sessions.map { it.cwd })
            .map(::normalize)
            .filter { it.isNotBlank() }
            .forEach { seen += it }
        return seen.take(limit).toList()
    }

    private val WINDOWS_ROOT = Regex("^[A-Za-z]:[\\\\/].*")

    /** Корень — не пустая строка: пустая подпись рядом с иконкой выглядит как ошибка. */
    const val ROOT = "/"

    /** Сколько путей показываем: дальше список становится прокруткой без шанса найти. */
    const val MAX_CHOICES = 12
}

/**
 * Сервер не знает метода смены директории — старый goose.
 *
 * Отдельный тип, а не текст ошибки: экрану чата важно отличить этот случай,
 * чтобы предложить единственное полезное действие — начать в этой папке новый
 * чат. Сверять для этого строки сообщений означало бы связать код с переводом.
 */
class WorkdirUnsupported(message: String) : Exception(message)
