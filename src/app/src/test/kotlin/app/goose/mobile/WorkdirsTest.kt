package app.goose.mobile

import app.goose.acp.SessionInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Рабочие директории на сервере: сравнение путей, короткое имя для чипа и
 * список кандидатов в диалог.
 *
 * `[Workdirs]` — чистая JVM без Android, поэтому проверяется без телефона и без
 * goose. Разбираем то, на чём чип может соврать: `/home/user/projects/app` и `/home/user/projects/app/` — одна
 * папка, а для простого `==` две, и чип показал бы изменение, которого не было.
 */
class WorkdirsTest {

    private fun session(id: String, cwd: String, updatedAt: String? = null) =
        SessionInfo(id, cwd, "чат $id", updatedAt)

    @Test
    fun `хвостовой слэш и пробелы не делают вторую директорию`() {
        assertEquals("/home/user/projects/goose-app", Workdirs.normalize("  /home/user/projects/goose-app/  "))
        assertEquals("/home/user/projects/goose-app", Workdirs.normalize("/home/user/projects/goose-app"))
        assertEquals("/", Workdirs.normalize("/"))
        assertEquals("", Workdirs.normalize("   "))
        // Отдельная страховка: путь из одних слэшей не должен превратиться в пустоту.
        assertEquals("/", Workdirs.normalize("///"))
    }

    @Test
    fun `чип показывает короткое имя, а корень остаётся корнем`() {
        assertEquals("goose-app", Workdirs.shortName("/home/user/projects/goose-app"))
        assertEquals("home", Workdirs.shortName("/home/"))
        assertEquals("/", Workdirs.shortName("/"))
        assertEquals("", Workdirs.shortName(""))
        assertEquals("proj", Workdirs.shortName("C:\\Users\\me\\proj"))
    }

    @Test
    fun `принятый путь сравнивается с путём сервера без ложного изменения`() {
        val current = Workdirs.normalize("/home/user/projects/goose-app")
        assertEquals(current, Workdirs.normalize("/home/user/projects/goose-app/"))
        assertFalse(current == Workdirs.normalize("/home/user/projects/Other"))
    }

    @Test
    fun `абсолютным считается unix и windows путь`() {
        assertTrue(Workdirs.isAbsolute("/home/user/projects/goose-app"))
        assertTrue(Workdirs.isAbsolute("/"))
        assertTrue(Workdirs.isAbsolute("C:\\Users\\me\\proj"))
        assertFalse(Workdirs.isAbsolute("GooseApp"))
        assertFalse(Workdirs.isAbsolute("./src"))
        assertFalse(Workdirs.isAbsolute(""))
    }

    @Test
    fun `текущая папка идёт первой и не повторяется из списка чатов`() {
        val choices = Workdirs.candidates(
            sessions = listOf(session("s1", "/home/user/projects/goose-app"), session("s2", "/tmp")),
            preferred = listOf("/home/user/projects/goose-app/", "/home/user/projects/goose-app"),
        )
        assertEquals(listOf("/home/user/projects/goose-app", "/tmp"), choices)
    }

    @Test
    fun `папки чатов идут в порядке свежести, который дал список`() {
        // Порядок задаёт GooseConnection (свежие впереди); здесь важно, что
        // Workdirs его не переставляет по алфавиту.
        val choices = Workdirs.candidates(
            sessions = listOf(
                session("s1", "/b", "2026-12-23T10:00:00+00:00"),
                session("s2", "/a", "2026-12-21T10:00:00+00:00"),
                session("s3", "/c", "2026-12-22T10:00:00+00:00"),
            ),
            preferred = emptyList(),
        )
        assertEquals(listOf("/b", "/a", "/c"), choices)
    }

    @Test
    fun `пустые пути не попадают в диалог`() {
        val choices = Workdirs.candidates(
            sessions = listOf(session("s1", ""), session("s2", "   "), session("s3", "/ws")),
            preferred = listOf("", "  "),
        )
        assertEquals(listOf("/ws"), choices)
    }

    @Test
    fun `список ограничен, иначе диалог становится прокруткой`() {
        val many = (1..40).map { session("s$it", "/p$it") }
        val choices = Workdirs.candidates(many, preferred = listOf("/top"), limit = 5)
        assertEquals(listOf("/top", "/p1", "/p2", "/p3", "/p4"), choices)
    }

    @Test
    fun `один проект с десятком чатов показан одной папкой`() {
        val choices = Workdirs.candidates(
            sessions = (1..9).map { session("s$it", "/home/user/projects/goose-app") },
            preferred = emptyList(),
        )
        assertEquals(listOf("/home/user/projects/goose-app"), choices)
    }
}
