package app.goose.mobile

import app.goose.acp.ToolCallView
import app.goose.acp.ToolKind
import app.goose.acp.ToolStatus
import app.goose.acp.Update
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Разбор `session/update` в ленту.
 *
 * Тесты живут в :app, а не в :acp, потому что защищают не протокол, а то, как
 * мы его показываем: `[Transcript]` — чистая JVM-логика, Android ему не нужен.
 *
 * Главное, что тут проверяется, — ход рассуждений. Goose думает обрывками
 * вокруг каждого инструмента, и если закрывать карточку на каждой границе,
 * один запрос превращается в десяток карточек по два слова.
 */
class TranscriptTest {

    private fun thought(text: String) = Update.Thought(SESSION, text)
    private fun agent(text: String) = Update.AgentText(SESSION, text)
    private fun user(text: String) = Update.UserText(SESSION, text)

    private fun tool(id: String, status: ToolStatus = ToolStatus.COMPLETED) = Update.Tool(
        SESSION,
        ToolCallView(
            id = id,
            title = "grep goose",
            name = "grep",
            kind = ToolKind.OTHER,
            status = status,
            text = null,
            diffPath = null,
            diffOld = null,
            diffNew = null,
            locations = emptyList(),
            rawInputSummary = null,
            rawOutputSummary = null,
        ),
    )

    private fun kinds(t: Transcript) = t.snapshot().map { it.kind }

    @Test
    fun `обрывки мысли вокруг инструмента ложатся в одну карточку`() {
        val t = Transcript()
        t.addUserText("почему сервер падает?")
        t.apply(thought("Проверю логи."))
        t.apply(tool("t1"))
        t.apply(thought("Теперь почитаю конфиг."))
        t.apply(agent("Причина в таймауте."))

        assertEquals(
            listOf(ItemKind.USER, ItemKind.THOUGHT, ItemKind.TOOL, ItemKind.AGENT),
            kinds(t),
        )
        // Один блок, а внутри — два куска, разделённые абзацем: между ними в ленте
        // стоял инструмент, и склеивать их вплотную нельзя.
        assertEquals("Проверю логи.\n\nТеперь почитаю конфиг.", t.snapshot().single { it.kind == ItemKind.THOUGHT }.text)
    }

    @Test
    fun `смежные куски мысли склеиваются без разделителя`() {
        val t = Transcript()
        t.addUserText("привет")
        t.apply(thought("Сейчас "))
        t.apply(thought("посмотрю."))

        val block = t.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertEquals("Сейчас посмотрю.", block.text)
    }

    @Test
    fun `новый кусок не сворачивает карточку, которую развернули`() {
        val t = Transcript()
        t.addUserText("вопрос")
        t.apply(thought("первая мысль"))

        val block = t.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertTrue(block.streaming, "пока ход идёт, карточка стриминговая")
        assertFalse(block.expanded, "по умолчанию карточка свернута")

        assertTrue(t.toggleExpanded(block.id))
        t.apply(thought(", и вторая"))

        val after = t.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertEquals(block.id, after.id, "карточка осталась одной и той же")
        assertTrue(after.expanded, "развернутое состояние пережило новый кусок")
        assertEquals("первая мысль, и вторая", after.text)
    }

    @Test
    fun `свёрнутую вручную карточку не раскрывает новый кусок`() {
        // Зеркало предыдущего теста, и оно про кнопку «Свернуть» внизу блока:
        // если новый обрывок мысли будет раскрывать карточку, тап по кнопке
        // посреди хода окажется бесполезным — карточка тут же раскроется сама.
        val t = Transcript()
        t.addUserText("вопрос")
        t.apply(thought("первая мысль"))

        val block = t.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertTrue(t.toggleExpanded(block.id))
        assertTrue(t.toggleExpanded(block.id), "повторный тап сворачивает обратно")

        t.apply(thought(", и вторая"))
        t.apply(agent("ответ"))

        val after = t.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertEquals(block.id, after.id)
        assertFalse(after.expanded, "свёрнутое состояние пережило и кусок, и конец хода")
        assertEquals("первая мысль, и вторая", after.text)
    }

    @Test
    fun `сообщение пользователя начинает новый блок рассуждений`() {
        val t = Transcript()
        t.addUserText("первый вопрос")
        t.apply(thought("думаю о первом"))
        t.addUserText("второй вопрос")
        t.apply(thought("думаю о втором"))

        val blocks = t.snapshot().filter { it.kind == ItemKind.THOUGHT }
        assertEquals(listOf("думаю о первом", "думаю о втором"), blocks.map { it.text })
    }

    @Test
    fun `служебная строка посередине хода не разрывает блок`() {
        val t = Transcript()
        t.addUserText("вопрос")
        t.apply(thought("начала думать"))
        t.addNotice("Переподключились")
        t.apply(thought("продолжаю думать"))

        val blocks = t.snapshot().filter { it.kind == ItemKind.THOUGHT }
        assertEquals(1, blocks.size, "переподключение — не граница хода")
        assertEquals("начала думать\n\nпродолжаю думать", blocks.first().text)
    }

    @Test
    fun `на реплее истории блоки рассуждений остаются на запрос`() {
        val t = Transcript()
        t.replaying = true
        t.apply(user("первый"))
        t.apply(thought("мысль первого"))
        t.apply(agent("ответ первого"))
        t.apply(user("второй"))
        t.apply(thought("мысль второго"))
        t.apply(agent("ответ второго"))

        val blocks = t.snapshot().filter { it.kind == ItemKind.THOUGHT }
        assertEquals(
            listOf("мысль первого", "мысль второго"),
            blocks.map { it.text },
            "мысли всех запросов истории не должны склеиться в одну карточку",
        )
    }

    @Test
    fun `окончание хода гасит курсор, но не трогает развернутое состояние`() {
        val t = Transcript()
        t.addUserText("вопрос")
        t.apply(thought("подумаю"))
        t.apply(agent("ответ"))

        val block = t.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertTrue(t.toggleExpanded(block.id))
        assertTrue(t.finishStreaming())

        val after = t.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertFalse(after.streaming, "курсор мигания погашен")
        assertTrue(after.expanded)
        assertNull(
            t.snapshot().firstOrNull { it.streaming },
            "после конца хода стриминговых строк не осталось",
        )
    }

    @Test
    fun `развернутый ход рассуждений переживает перезагрузку истории`() {
        // Живой ход карточку держит, а `session/load` собирал ленту заново — и
        // развернутое пропадало. Перезагрузку вызывают автообновление из
        // полоски наблюдения, кнопка «Обновить» и reconnect после обрыва.
        val keys = mutableSetOf<String>()
        val live = Transcript().apply { expandedKeys = keys }
        live.addUserText("вопрос")
        live.apply(thought("Проверю логи."))
        live.apply(tool("t1"))
        live.apply(thought("Теперь почитаю конфиг."))

        val card = live.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertTrue(live.toggleExpanded(card.id), "человек развернул карточку")
        assertEquals(1, keys.size, "намерение записано ровно одним ключом")

        // Та же история, проигранная заново: другой транскрипт, тот же набор.
        val reloaded = Transcript().apply { replaying = true; expandedKeys = keys }
        reloaded.apply(user("вопрос"))
        reloaded.apply(thought("Проверю логи."))
        reloaded.apply(tool("t1"))
        reloaded.apply(thought("Теперь почитаю конфиг."))

        val after = reloaded.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertEquals("Проверю логи.\n\nТеперь почитаю конфиг.", after.text)
        assertTrue(after.expanded, "развернутое состояние доехало до новой ленты")
    }

    @Test
    fun `свёрнутую вручную карточку перезагрузка не раскрывает`() {
        val keys = mutableSetOf<String>()
        val live = Transcript().apply { expandedKeys = keys }
        live.addUserText("вопрос")
        live.apply(thought("думаю"))
        val card = live.snapshot().single { it.kind == ItemKind.THOUGHT }

        assertTrue(live.toggleExpanded(card.id))
        assertTrue(live.toggleExpanded(card.id), "повторный тап сворачивает")
        assertTrue(keys.isEmpty(), "свернули — ключ ушёл, права раскрывать у загрузки нет")

        val reloaded = Transcript().apply { replaying = true; expandedKeys = keys }
        reloaded.apply(user("вопрос"))
        reloaded.apply(thought("думаю"))
        assertFalse(reloaded.snapshot().single { it.kind == ItemKind.THOUGHT }.expanded)
    }

    @Test
    fun `из нескольких блоков развернутым остаётся именно свой`() {
        // Проверка на сам механизм ключа: номер карточки своего рода, а не id.
        // Если бы ключи путались, перезагрузка раскрыла бы все блоки или чужой.
        val keys = mutableSetOf<String>()
        val live = Transcript().apply { expandedKeys = keys }
        live.addUserText("первый")
        live.apply(thought("думаю о первом"))
        live.addUserText("второй")
        live.apply(thought("думаю о втором"))

        val blocks = live.snapshot().filter { it.kind == ItemKind.THOUGHT }
        assertEquals(2, blocks.size)
        assertTrue(live.toggleExpanded(blocks[1].id), "развернули второй блок")

        val reloaded = Transcript().apply { replaying = true; expandedKeys = keys }
        reloaded.apply(user("первый"))
        reloaded.apply(thought("думаю о первом"))
        reloaded.apply(user("второй"))
        reloaded.apply(thought("думаю о втором"))

        val after = reloaded.snapshot().filter { it.kind == ItemKind.THOUGHT }
        assertEquals(listOf(false, true), after.map { it.expanded }, "помнится только второй блок")
    }

    @Test
    fun `развернутая карточка инструмента тоже помнит себя`() {
        // Ломалось вместе с рассуждениями и по той же причине, поэтому лечится
        // тем же механизмом: «Показать детали» обязано пережить перезагрузку.
        val keys = mutableSetOf<String>()
        val live = Transcript().apply { expandedKeys = keys }
        live.addUserText("вопрос")
        live.apply(tool("t1"))
        val card = live.snapshot().single { it.kind == ItemKind.TOOL }
        assertTrue(live.toggleExpanded(card.id))

        val reloaded = Transcript().apply { replaying = true; expandedKeys = keys }
        reloaded.apply(user("вопрос"))
        reloaded.apply(tool("t1"))
        assertTrue(reloaded.snapshot().single { it.kind == ItemKind.TOOL }.expanded)
    }

    @Test
    fun `отмотка забирает память о развернутых карточках под точкой отмотки`() {
        val keys = mutableSetOf<String>()
        val t = Transcript().apply { expandedKeys = keys }
        t.addUserText("первый")
        t.apply(thought("думаю о первом"))
        t.addUserText("второй")
        t.apply(thought("думаю о втором"))

        val blocks = t.snapshot().filter { it.kind == ItemKind.THOUGHT }
        assertTrue(t.toggleExpanded(blocks[1].id))
        assertEquals(1, keys.size)

        val second = t.snapshot().filter { it.kind == ItemKind.USER }[1]
        t.cutFromUserMessage(second.id)

        assertTrue(keys.isEmpty(), "срезанная карточка не должна оставлять ключ: иначе новый блок на том же номере приедет развернутым")
    }

    @Test
    fun `пустая мысль не создаёт карточку`() {
        val t = Transcript()
        t.addUserText("вопрос")
        t.apply(thought(""))

        assertEquals(listOf(ItemKind.USER), kinds(t))
    }

    @Test
    fun `пока работает инструмент, карточка не притворяется думающей`() {
        val t = Transcript()
        t.addUserText("вопрос")
        t.apply(thought("подумаю"))
        t.apply(tool("t1", ToolStatus.IN_PROGRESS))

        val during = t.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertFalse(during.streaming, "рассуждение в этот момент молчит, и «…» на нём лишнее")

        t.apply(thought("и ещё подумаю"))
        assertTrue(t.snapshot().single { it.kind == ItemKind.THOUGHT }.streaming)
    }

    @Test
    fun `правка отмечает сообщение и меняет его для DiffUtil`() {
        val t = Transcript()
        t.addUserText("как дела")
        val plain = t.snapshot().single()
        assertFalse(plain.edited, "обычное сообщение не помечено")

        t.addUserText("как дела", edited = true)
        val edited = t.snapshot().last()
        assertTrue(edited.edited)
        // DiffUtil сравнивает элементы целиком: без участия флага в списке
        // появились бы два «одинаковых» сообщения, и пометка не доехала бы до экрана.
        assertNotEquals(plain, edited)
    }

    @Test
    fun `отмотка убирает сообщение и всё ниже него`() {
        val t = Transcript()
        t.addUserText("первый вопрос")
        t.apply(agent("первый ответ"))
        t.addUserText("второй вопрос")
        t.apply(thought("подумаю"))
        t.apply(agent("второй ответ"))

        val second = t.snapshot().filter { it.kind == ItemKind.USER }.last()
        t.cutFromUserMessage(second.id)

        assertEquals(
            listOf(ItemKind.USER, ItemKind.AGENT),
            kinds(t),
            "от второго вопроса не должно остаться ничего",
        )
        assertEquals("первый вопрос", t.snapshot().first().text)
    }

    @Test
    fun `отмотка отдаёт вложения и не трогает чужие сообщения`() {
        val t = Transcript()
        val note = Attachment(
            id = "a1",
            kind = AttachmentKind.TEXT,
            mimeType = "text/plain",
            label = "log.txt",
            payload = "java.lang.NullPointerException",
            bytes = 29,
        )
        t.addUserText("первый", listOf(note))
        t.apply(agent("ответ"))
        t.addUserText("второй")

        assertEquals(
            emptyList<Attachment>(),
            t.cutFromUserMessage(t.snapshot().last().id),
            "у второго вопроса вложений не было",
        )
        assertEquals(listOf(ItemKind.USER, ItemKind.AGENT), kinds(t))

        // Карточка ответа — не вопрос: по её id отмотка не работает, лента цела.
        val answer = t.snapshot().last()
        assertEquals(emptyList<Attachment>(), t.cutFromUserMessage(answer.id), "срезаем только вопросы")
        assertEquals(listOf(ItemKind.USER, ItemKind.AGENT), kinds(t))

        // Первый вопрос — со своим вложением: отмотка отдаёт его, чтобы правка
        // ушла с теми же файлами, и следом лента пуста.
        assertEquals(listOf(note), t.cutFromUserMessage(t.snapshot().first().id))
        assertEquals(emptyList<ItemKind>(), kinds(t))
        assertEquals(emptyList<Attachment>(), t.cutFromUserMessage(answer.id), "повтор по мёртвому id безопасен")
    }

    @Test
    fun `после отмотки мысль идёт в новую карточку`() {
        val t = Transcript()
        t.addUserText("вопрос")
        t.apply(thought("старая мысль"))

        val question = t.snapshot().single { it.kind == ItemKind.USER }
        assertEquals(0, t.userIndexOf(question.id), "первый вопрос — нулевой среди вопросов")

        t.cutFromUserMessage(question.id)
        t.addUserText("вопрос исправлен")
        t.apply(thought("новая мысль"))

        val block = t.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertEquals("новая мысль", block.text, "курсор старой карточки пережил отмотку — этого быть не должно")
    }

    @Test
    fun `отметка считается только по вопросам`() {
        val t = Transcript()
        t.addUserText("первый")
        t.apply(thought("думаю"))
        t.apply(tool("t1"))
        t.apply(agent("ответ"))
        t.addUserText("второй")

        val items = t.snapshot()
        assertEquals(0, t.userIndexOf(items.first { it.kind == ItemKind.USER }.id))
        assertEquals(1, t.userIndexOf(items.last { it.kind == ItemKind.USER }.id))
        // Карточка инструмента — не вопрос: править по ней нечего, и -1 честнее,
        // чем выдуманный индекс, по которому уехал бы откат истории.
        assertEquals(-1, t.userIndexOf(items.first { it.kind == ItemKind.TOOL }.id))
    }

    @Test
    fun `ход рассуждений не обрезается`() {
        val t = Transcript()
        t.addUserText("длинный ход")
        // Куски заведомо переводят предел, который здесь стоял раньше (30 000
        // символов). Он снят: рассуждения читают целиком, и обрезанный ответ на
        // вопрос «почему агент сделал именно так» бесполезен ровно там, где он
        // нужен. Текст ответа агента, к слову, никогда не резался.
        val chunk = "м".repeat(1_999)
        repeat(40) { t.apply(thought(chunk)) }

        val block = t.snapshot().single { it.kind == ItemKind.THOUGHT }
        assertEquals(40 * chunk.length, block.text.length, "ни один кусок мысли не потерялся")
        assertEquals(0, Regex("обрезано").findAll(block.text).count(), "маркера обрезки быть не должно")
    }

    @Test
    fun `кусок мысли находит свою карточку в глубине ленты`() {
        val t = Transcript()
        t.addUserText("длинный ход")
        t.apply(thought("первая мысль"))
        // Между кусками мысли встало больше карточек, чем окно хвоста. Поиск
        // обязан дойти до полной ленты: иначе вместо дописывания завелась бы
        // вторая карточка рассуждений на один запрос.
        repeat(TAIL_WINDOW + 12) { i -> t.apply(tool("long-$i")) }
        t.apply(thought("продолжение той же мысли"))

        assertEquals(1, t.snapshot().count { it.kind == ItemKind.THOUGHT })
        assertEquals(
            "первая мысль\n\nпродолжение той же мысли",
            t.snapshot().single { it.kind == ItemKind.THOUGHT }.text,
        )
    }

    @Test
    fun `обновление инструмента находит карточку в глубине ленты`() {
        val t = Transcript()
        t.addUserText("длинный ход")
        repeat(TAIL_WINDOW + 12) { i -> t.apply(tool("old-$i")) }
        t.apply(tool("old-0", ToolStatus.IN_PROGRESS))

        val tools = t.snapshot().filter { it.kind == ItemKind.TOOL }
        assertEquals(TAIL_WINDOW + 12, tools.size, "карточка инструмента одна на идентификатор")
        assertEquals(
            ToolStatus.IN_PROGRESS,
            tools.first { it.tool?.id == "old-0" }.tool?.status,
            "свежий статус обязан встать в прежнюю карточку",
        )
    }

    private companion object {
        const val SESSION = "20261223_1"

        /** Размер окна хвоста в `Transcript.indexOfTail` — оттуда и цифра. */
        const val TAIL_WINDOW = 64
    }
}
