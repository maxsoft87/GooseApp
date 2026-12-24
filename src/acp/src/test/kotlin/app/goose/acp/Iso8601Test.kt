package app.goose.acp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Парсер дат переписан вручную (см. KDoc [Iso8601]), значит его надо держать
 * тестами строже, чем остальное: арифметика календаря прощает ошибки только до
 * первого февраля.
 */
class Iso8601Test {

    @Test
    fun `parses the format goose actually sends`() {
        // Живой goose 1.64.0 в session/list отдаёт ровно так: chrono, смещение +00:00.
        assertEquals(1_797_896_207_000L, Iso8601.epochMillis("2026-12-21T23:36:47+00:00"))
    }

    @Test
    fun `parses epoch and leap day`() {
        assertEquals(0L, Iso8601.epochMillis("1970-01-01T00:00:00Z"))
        assertEquals(-1_000L, Iso8601.epochMillis("1969-12-31T23:59:59Z"))
        assertEquals(951_825_600_000L, Iso8601.epochMillis("2000-02-29T12:00:00Z"))
    }

    @Test
    fun `honours the offset and fractional seconds`() {
        assertEquals(1_797_885_407_123L, Iso8601.epochMillis("2026-12-21T23:36:47.123456+03:00"))
        assertEquals(1_797_916_007_000L, Iso8601.epochMillis("2026-12-21T23:36:47-05:30"))
        // Тот же момент, записанный в разных смещениях, обязан сойтись до милисекунды.
        assertEquals(
            Iso8601.epochMillis("2026-12-21T23:36:47Z"),
            Iso8601.epochMillis("2026-12-22T02:36:47+03:00"),
        )
    }

    @Test
    fun `accepts the abbreviations other writers use`() {
        assertEquals(1_797_896_160_000L, Iso8601.epochMillis("2026-12-21T23:36Z"))
        // Голая дата = полночь UTC, не локальной зоны: иначе порядок в списке
        // зависел бы от таймзоны телефона.
        assertEquals(1_797_811_200_000L, Iso8601.epochMillis("2026-12-21"))
        assertEquals(1_797_896_207_000L, Iso8601.epochMillis("2026-12-21 23:36:47Z"))
        assertEquals(1_797_896_207_000L, Iso8601.epochMillis("2026-12-21T23:36:47"))
        assertEquals(1_797_896_207_000L, Iso8601.epochMillis("2026-12-21T23:36:47+0000"))
        // Дробная доля короче/длиннее трёх знаков — милисекунды не съезжают.
        assertEquals(1_797_896_207_100L, Iso8601.epochMillis("2026-12-21T23:36:47.1Z"))
        assertEquals(1_797_896_207_123L, Iso8601.epochMillis("2026-12-21T23:36:47.123456789Z"))
    }

    @Test
    fun `rejects junk instead of guessing`() {
        assertNull(Iso8601.epochMillis(null))
        assertNull(Iso8601.epochMillis(""))
        assertNull(Iso8601.epochMillis("   "))
        assertNull(Iso8601.epochMillis("вчера"))
        assertNull(Iso8601.epochMillis("21.12.2026"))
        assertNull(Iso8601.epochMillis("2026-13-01T00:00:00Z"))   // месяц 13
        assertNull(Iso8601.epochMillis("2026-00-10T00:00:00Z"))   // месяц 0
        assertNull(Iso8601.epochMillis("2026-12-32T00:00:00Z"))   // день 32
        assertNull(Iso8601.epochMillis("2026-12-21T25:00:00Z"))   // час 25
        assertNull(Iso8601.epochMillis("2026-12-21T23:61:00Z"))   // минута 61
        assertNull(Iso8601.epochMillis("2026-12-21X23:36:47Z"))   // странный разделитель
        assertNull(Iso8601.epochMillis("2026-12-21T23:36:47+99:00"))
    }

    @Test
    fun `sorting puts fresh first and unreadable last`() {
        val list = listOf(
            "мусор",
            "2026-12-21T10:00:00+00:00",   // 10:00Z
            "2026-12-22T10:00:00+03:00",   // 07:00Z 22-го — самое свежее
            "2026-12-21T23:00:00+03:00",   // 20:00Z 21-го
            null,
        )
        val sorted = list.sortedWith(isoOrder)
        assertEquals(
            listOf(
                "2026-12-22T10:00:00+03:00",
                "2026-12-21T23:00:00+03:00",
                "2026-12-21T10:00:00+00:00",
                "мусор",
                null,
            ),
            sorted,
        )
    }

    /**
     * Собственно причина, по которой в GooseConnection сортируем по эпохе, а не
     * по строке: при одинаковом «внешнем» времени исходники расходятся по
     * суффиксу, и ASCII-порядок враньё — 'Z' (90) больше '-' (45).
     */
    @Test
    fun `lexicographic order lies when suffixes differ`() {
        val zulu = "2026-12-21T12:00:00Z"           // полдень UTC
        val negative = "2026-12-21T12:00:00-05:00"  // 17:00 UTC — на пять часов свежее
        assertEquals(5L, (Iso8601.epochMillis(negative)!! - Iso8601.epochMillis(zulu)!!) / 3_600_000L)
        assertTrue(zulu.compareTo(negative) > 0) { "по строке Zulu «больше», хотя по делу она старше" }
        assertEquals(negative, listOf(zulu, negative).sortedWith(isoOrder).first())
    }

    /**
     * Ни одна ветка не имеет права выбросить исключение: парсер вызывают из
     * bind'а списка, и падение на мусорном timestamp обнулило бы весь экран.
     * Кормим все префиксы, на которых разбор доходит далеко, и смотрим, что
     * ответ — либо число, либо null.
     */
    @Test
    fun `never throws on arbitrary tail`() {
        val stems = listOf(
            "2026-12-21", "2026-12-21T", "2026-12-21T23", "2026-12-21T23:",
            "2026-12-21T23:36", "2026-12-21T23:36:", "2026-12-21T23:36:47",
            "2026-12-21T23:36:47.", "2026-12-21T23:36:47,", "2026-12-21T23:36:47+",
            "2026-12-21T23:36:47-", "2026-12-21T23:36:47.", "2026-12-21T2:3",
        )
        val tails = listOf(
            "", "0", "00", "000", "1", "1Z", "z", ":0", ":00", ":0Z", "Z", "Z ",
            "+", "+0", "+00", "+00:", "+00:0", "+00:00", "-1", "-13:00", ".0",
            ".9999999999", " ", "x", "0x", "′", "″", "12345678901234567890",
        )
        for (stem in stems) {
            for (tail in tails) {
                val input = stem + tail
                Iso8601.epochMillis(input) // главное — что доживает до сюда и не падает
                Iso8601.newestFirst(input, "2026-12-21T23:36:47+00:00")
            }
        }
        // Висячая точка без цифр — не беда: это тот же момент, просто без доли.
        assertEquals(1_797_896_207_000L, Iso8601.epochMillis("2026-12-21T23:36:47."))
        assertEquals(1_797_896_207_000L, Iso8601.epochMillis("2026-12-21T23:36:47.0Z"))
    }

    private val isoOrder = Comparator<String?> { a, b -> Iso8601.newestFirst(a, b) }
}
