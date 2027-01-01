package app.goose.mobile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Правила, по которым ссылка из текста чата становится адресом для браузера.
 *
 * Открывающая часть живёт в Android (`Intent`, `Uri`) и в тесте бесполезна, а
 * вот чистка — то, на чём ссылки ломаются глазами: goose пишет и полную ссылку,
 * и голый домен, и голый домен внутри скобок или перед точкой. Проверим это
 * здесь, а не на телефоне.
 */
class ChatLinksTest {

    @Test
    fun `ссылка со схемой уходит как есть`() {
        assertEquals("https://example.com/docs", ChatLinks.normalize("https://example.com/docs"))
        assertEquals("http://192.168.1.1:8080/", ChatLinks.normalize("http://192.168.1.1:8080/"))
        assertEquals("mailto:hi@example.com", ChatLinks.normalize("mailto:hi@example.com"))
        assertEquals("tel:+70000000000", ChatLinks.normalize("tel:+70000000000"))
    }

    @Test
    fun `голый адрес получает https`() {
        assertEquals("https://example.com/docs", ChatLinks.normalize("example.com/docs"))
        assertEquals("https://docs.example.com", ChatLinks.normalize("docs.example.com"))
        assertEquals("https://example.com:8080/ui", ChatLinks.normalize("example.com:8080/ui"))
    }

    @Test
    fun `обёртка и хвостовая пунктуация не уезжают в адрес`() {
        // «смотри (https://x.ru/y).» — самый частый случай в прозе.
        assertEquals("https://x.ru/y", ChatLinks.normalize("(https://x.ru/y)."))
        assertEquals("https://x.ru/y", ChatLinks.normalize("https://x.ru/y."))
        assertEquals("https://x.ru/y", ChatLinks.normalize("https://x.ru/y;"))
        // Код в markdown-кавычках и русская ёлочка.
        assertEquals("https://x.ru/y", ChatLinks.normalize("«https://x.ru/y»"))
        assertEquals("https://x.ru/y", ChatLinks.normalize("[https://x.ru/y]"))
        // query и фрагмент — часть адреса, их не трогаем.
        assertEquals("https://x.ru/y?a=1&b=2#h", ChatLinks.normalize("https://x.ru/y?a=1&b=2#h"))
    }

    @Test
    fun `скобка справа чистится только справа`() {
        // Скобка внутри query — часть адреса: середину не трогаем, чистим только
        // хвост. Баланс скобок сознательно не считаем: одно правило вместо трёх,
        // а «(ссылка)» справа в прозе встречается несравнимо чаще.
        assertEquals("https://x.ru/y?a=1)b", ChatLinks.normalize("https://x.ru/y?a=1)b"))
        assertEquals("https://x.ru/y", ChatLinks.normalize("https://x.ru/y)"))
    }

    @Test
    fun `пробелы по краям не значат ничего`() {
        assertEquals("https://a.ru", ChatLinks.normalize("  https://a.ru  "))
    }

    @Test
    fun `из пустоты ссылку не делаем`() {
        assertNull(ChatLinks.normalize(""))
        assertNull(ChatLinks.normalize("   "))
        assertNull(ChatLinks.normalize("."))
        assertNull(ChatLinks.normalize("..."))
        assertNull(ChatLinks.normalize("»"))
        assertNull(ChatLinks.normalize("()"))
    }
}
