package app.goose.acp

/**
 * Разбор ISO-8601 в милисекунды эпохи — без `java.time`.
 *
 * Почему не `java.time`: он появился в Android только с API 26, а наш minSdk — 24,
 * так что на устройстве до Android 8 любое обращение к `OffsetDateTime` кончилось
 * бы `NoClassDefFoundError`. Включать core library desugaring ради одного поля со
 * временем — это плюс ~3 МБ к APK весом ~2 МБ, поэтому арифметику держим сами.
 *
 * Goose отдаёт timestamp из `chrono` с точностью до секунды и нулевым смещением:
 * `2026-12-21T23:36:47+00:00`. Кроме этого терпим `Z`, явный `+HH:MM`/`-HHMM`,
 * дробную долю секунды (любой разрядности), разделитель `T`/`t`/пробел и
 * отсутствие секунд — разные писатели в goose и других агентах склонны экономить
 * именно на суффиксах.
 */
object Iso8601 {

    /**
     * Милисекунды эпохи Unix, или null если строка не похожа на дату.
     * null возвращаем молча: вызывающий показывает исходную строку как есть —
     * лучше «некрасивая» дата в списке, чем пустое место.
     */
    fun epochMillis(value: String?): Long? {
        val s = value?.trim() ?: return null
        if (s.length < 10) return null

        // Дата: YYYY-MM-DD. Разделитель любой — спорим с чужими писателями не за него.
        val y = s.substring(0, 4).toLongOrNull() ?: return null
        val m = s.substring(5, 7).toLongOrNull() ?: return null
        val d = s.substring(8, 10).toLongOrNull() ?: return null
        if (m !in 1..12 || d !in 1..31) return null

        var rest = s.substring(10)
        if (rest.isEmpty()) {
            // Только дата — считаем полночь UTC.
            return daysFromCivil(y, m, d) * MILLIS_PER_DAY
        }
        if (rest[0] != 'T' && rest[0] != 't' && rest[0] != ' ') return null
        rest = rest.substring(1)

        // Часы обязательны, секунды факультативны.
        if (rest.length < 2) return null
        val hh = rest.take(2).toLongOrNull() ?: return null
        if (hh > 24) return null
        rest = rest.substring(2)
        var minute = 0L
        var second = 0L
        // Часы съедены, значит разделитель теперь стоит на нулевом месте:
        // ":36:47+00:00". Минуты и секунды факультативны — «23:36Z» тоже ISO.
        if (rest.length >= 3 && (rest[0] == ':' || rest[0] == '′')) {
            minute = rest.substring(1, 3).toLongOrNull() ?: return null
            if (minute > 59) return null
            rest = rest.substring(3)
            if (rest.length >= 3 && (rest[0] == ':' || rest[0] == '″')) {
                second = rest.substring(1, 3).toLongOrNull() ?: return null
                // 60 — легитимная «високосная секунда», округляем вверх, не роняем.
                if (second > 60) return null
                rest = rest.substring(3)
            }
        }

        // Дробная доля секунды: .123, .123456789 — берём милисекунды.
        var millis = 0L
        if (rest.isNotEmpty() && (rest[0] == '.' || rest[0] == ',')) {
            // Ищем конец доли со второго знака: сама точка цифрой не является.
            var end = 1
            while (end < rest.length && rest[end].isDigit()) end++
            val digits = rest.substring(1, end)
            if (digits.isNotEmpty()) {
                millis = (digits + "000").substring(0, 3).toLongOrNull() ?: return null
            }
            rest = rest.substring(end)
        }

        // Смещение: Z | z | +HH[:MM] | -HH[:MM]. Нет смещения — трактуем как UTC:
        // голые timestamps в чужих логах обычно именно UTC.
        var offsetSeconds = 0L
        if (rest.isNotEmpty()) {
            when (rest[0]) {
                'Z', 'z' -> if (rest.length != 1) return null
                '+', '-' -> {
                    val sign = if (rest[0] == '-') -1L else 1L
                    val body = rest.substring(1).replace(":", "")
                    if (body.length != 2 && body.length != 4) return null
                    val oh = body.substring(0, 2).toLongOrNull() ?: return null
                    val om = if (body.length == 4) body.substring(2, 4).toLongOrNull() ?: return null else 0L
                    if (oh > 23 || om > 59) return null
                    offsetSeconds = sign * (oh * 3600 + om * 60)
                }
                else -> return null
            }
        }

        val epochSeconds = daysFromCivil(y, m, d) * 86_400 + hh * 3600 + minute * 60 + second - offsetSeconds
        return epochSeconds * 1000 + millis
    }

    /**
     * Порядок для сортировки: свежие — раньше. Неразобранное уходит в конец, а
     * среди неразобранного сортируем по строке, чтобы список был детерминированным.
     */
    fun newestFirst(a: String?, b: String?): Int {
        val ma = epochMillis(a)
        val mb = epochMillis(b)
        return when {
            ma != null && mb != null -> mb.compareTo(ma)
            ma != null -> -1
            mb != null -> 1
            else -> (b.orEmpty()).compareTo(a.orEmpty())
        }
    }

    /** Алгоритм days_from_civil Ховарда Хиннанта: дни от 1970-01-01, корректен для любого года. */
    private fun daysFromCivil(yearIn: Long, month: Long, day: Long): Long {
        var y = yearIn
        y -= if (month <= 2) 1 else 0
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400                                        // [0, 399]
        val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1 // [0, 365]
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy                // [0, 146096]
        return era * 146097 + doe - 719_468
    }

    private const val MILLIS_PER_DAY = 86_400_000L
}
