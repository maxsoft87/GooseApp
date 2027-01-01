package app.goose.mobile

import app.goose.acp.PlanEntry
import app.goose.acp.ToolCallView
import app.goose.acp.ToolKind
import app.goose.acp.ToolStatus
import app.goose.acp.Update
import app.goose.acp.clampToolText

/** Тип строки транскрипта — от него зависит layout в [ChatAdapter]. */
enum class ItemKind { USER, AGENT, THOUGHT, TOOL, PLAN, ERROR, NOTICE }

/**
 * Одна строка чата. Держим всё плоско: DiffUtil сравнивает по id и содержимому,
 * и ему незачем знать про протокол.
 */
data class ChatItem(
    val id: String,
    val kind: ItemKind,
    val text: String = "",
    val tool: ToolCallView? = null,
    val entries: List<PlanEntry> = emptyList(),
    val streaming: Boolean = false,
    val expanded: Boolean = false,
    val attachments: List<Attachment> = emptyList(),
    /** Сообщение правили: в ленте показываем пометку «изменено». */
    val edited: Boolean = false,
) {
    val hasDetails: Boolean get() = kind == ItemKind.THOUGHT || tool?.body()?.isNotBlank() == true
}

/**
 * Собирает поток `session/update` в список сообщений.
 *
 * Правила, которые важны именно для goose:
 *  - `user_message_chunk` сервер эхом шлёт и вживую. Своё сообщение мы рисуем
 *    сами в момент отправки, поэтому живой эх игнорируем, а при `session/load`
 *    (режим replay) — принимаем, иначе история была бы без вопросов.
 *  - куски агентского текста склеиваются в одно сообщение, пока между ними не
 *    встал инструмент или план;
 *  - куски мысли, в отличие от текста, склеиваются в одну карточку на весь ход:
 *    goose думает обрывками вокруг каждого инструмента, и десять карточек по
 *    два слова на один запрос читаются хуже, чем одна свернутая.
 */
class Transcript {

    private val items = mutableListOf<ChatItem>()

    /** true, пока идёт session/load: в этот раз эх пользователя легален. */
    var replaying: Boolean = false

    private var seq = 0L
    private var openUser: String? = null
    private var openAgent: String? = null
    private var openPlan: String? = null

    /**
     * Блок рассуждений текущего хода — один на запрос, а не на кусок.
     *
     * Goose думает обрывками вокруг каждого вызова инструмента:
     * мысль → текст → инструмент → снова мысль. Если закрывать карточку на каждой
     * границе (как было), один запрос превращается в десяток карточек
     * «Ход рассуждений» по два слова, и читать их по порядку невозможно.
     */
    private var turnThought: String? = null

    /**
     * true, если после последнего куска мысли в ленте встало что-то ещё
     * (текст, инструмент, план). Нужен только для одного: склеивая куски в одну
     * карточку, не превращать «подумаю X» + «а теперь Y» в одно слово.
     */
    private var thoughtGap = false

    fun snapshot(): List<ChatItem> = items.toList()

    fun clear() {
        items.clear()
        openUser = null
        openAgent = null
        openPlan = null
        turnThought = null
        thoughtGap = false
    }

    /**
     * Локальное сообщение пользователя (до ответа сервера).
     *
     * Текст может быть пустым: ход состоит и из одной картинки. Вложения
     * храним рядом с сообщением, чтобы миниатюры жили в ленте, а не только в
     * поле ввода.
     */
    fun addUserText(text: String, attachments: List<Attachment> = emptyList(), edited: Boolean = false) {
        startTurn()
        items += ChatItem(
            id = nextId(),
            kind = ItemKind.USER,
            text = text,
            attachments = attachments,
            edited = edited,
        )
    }

    /** Сообщение по id — нужно диалогу правки, чтобы достать прежний текст. */
    fun itemById(id: String): ChatItem? = items.firstOrNull { it.id == id }

    /**
     * Номер сообщения пользователя среди таких же, с нуля; -1, если id не
     * сообщение пользователя.
     *
     * По нему правка ищет эту же реплику в серверной истории: goose пишет туда
     * и служебные `<turn-context>…`, но их в ленте нет, поэтому считать надо
     * только по видимым вопросам, а не по индексу в `items`.
     */
    fun userIndexOf(id: String): Int {
        val index = items.indexOfFirst { it.id == id && it.kind == ItemKind.USER }
        if (index < 0) return -1
        return items.subList(0, index).count { it.kind == ItemKind.USER }
    }

    /**
     * Отмотать ленту к своему сообщению: его самого и всё ниже него не было.
     *
     * Возвращает вложения срезанного сообщения — правка не должна их съедать.
     * Пустой список у сообщения без вложений, поэтому отличить «не то сообщение»
     * здесь нельзя; для этого есть [userIndexOf].
     *
     * Курсоры открытого хода сбрасываем все, включая карточку рассуждений:
     * после отмотки следующий кусок обязан создать новые сообщения, а не
     * дописываться в срезанные.
     */
    fun cutFromUserMessage(id: String): List<Attachment> {
        val index = items.indexOfFirst { it.id == id && it.kind == ItemKind.USER }
        if (index < 0) return emptyList()
        val attachments = items[index].attachments
        items.subList(index, items.size).clear()
        openUser = null
        openAgent = null
        openPlan = null
        turnThought = null
        thoughtGap = false
        return attachments
    }

    /**
     * Служебная строка: соединились, остановили, переподключились.
     *
     * Ходом не считается: переподключение случается и посередине запроса, а
     * рассуждение этого запроса должно остаться в своей карточке.
     */
    fun addNotice(text: String) {
        closeUser()
        closeAgent()
        interruptThought()
        items += ChatItem(id = nextId(), kind = ItemKind.NOTICE, text = text)
    }

    fun addError(text: String) {
        closeUser()
        closeAgent()
        interruptThought()
        items += ChatItem(id = nextId(), kind = ItemKind.ERROR, text = text)
    }

    /** Вернуло true, если список изменился — ради одного rebuild adapter'а. */
    fun apply(update: Update): Boolean = when (update) {
        is Update.UserText -> if (replaying) {
            // Сообщение пользователя — это и начало нового хода. На реплее всей
            // истории `TurnEnded` не приезжает (он бывает только вживую), так что
            // границ хода здесь больше никто не поставил бы, и мысли всех запросов
            // склеились бы в одну карточку.
            if (openUser == null) startTurn()
            appendInto(openUser, ItemKind.USER, update.text) { openUser = it }
            true
        } else {
            false
        }

        is Update.AgentText -> {
            interruptThought()
            closeUser()
            appendInto(openAgent, ItemKind.AGENT, update.text) { openAgent = it }
            true
        }

        is Update.Thought -> {
            closeAgent()
            closeUser()
            appendThought(update.text)
            true
        }

        is Update.Tool -> {
            closeAgent()
            interruptThought()
            closeUser()
            upsertTool(update.tool)
            true
        }

        is Update.Plan -> {
            closeAgent()
            interruptThought()
            closeUser()
            setPlan(update.entries)
            true
        }

        is Update.Notice -> {
            addError(if (update.description.isNullOrBlank()) update.title else "${update.title}: ${update.description}")
            true
        }

        else -> false
    }

    /** Ход закончился: курсор мигания больше не нужен. */
    fun finishStreaming(): Boolean {
        var changed = false
        for (i in items.indices) {
            if (items[i].streaming) {
                items[i] = items[i].copy(streaming = false)
                changed = true
            }
        }
        openAgent = null
        openUser = null
        // turnThought не сбрасываем: переподключение или отмена случаются
        // посередине хода, а рассуждение этого хода живёт в одной карточке.
        // Границу хода ставит следующее сообщение пользователя.
        return changed
    }

    fun toggleExpanded(id: String): Boolean {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return false
        items[index] = items[index].copy(expanded = !items[index].expanded)
        return true
    }

    // --- внутреннее -------------------------------------------------------

    private fun nextId(): String = "m${++seq}"

    private fun closeUser() {
        openUser?.let { id -> replace(id) { it.copy(streaming = false) } }
        openUser = null
    }

    private fun closeAgent() {
        openAgent?.let { id -> replace(id) { it.copy(streaming = false) } }
        openAgent = null
    }

    /**
     * Начало нового хода: следующая мысль должна встать в новую карточку.
     *
     * Вызывается из двух мест — локальная отправка (вживую) и первое сообщение
     * пользователя на реплее истории. Больше границу поставить некому:
     * `TurnEnded` в транскрипт не доходит, а `session/load` приезжает целиком.
     */
    private fun startTurn() {
        turnThought = null
        thoughtGap = false
    }

    /**
     * После мысли в ленте встало что-то ещё: текст, инструмент, план, служебная
     * строка. Следствия два:
     *  - курсор мигания с карточки снимается — в этот момент она молчит, а «…»
     *    на ней читается как «гусыня ещё думает»;
     *  - следующий кусок мысли отделяется абзацем, а не приклеивается вплотную.
     *
     * Саму карточку не закрываем: ход не кончился, и следующая мысль того же
     * запроса должна прийти в неё же.
     */
    private fun interruptThought() {
        thoughtGap = true
        val id = turnThought ?: return
        replace(id) { if (it.streaming) it.copy(streaming = false) else it }
    }

    /**
     * Кусок мысли в карточку текущего хода.
     *
     * Карточка создаётся один раз на ход и дальше только растёт, поэтому
     * состояние `expanded` (развернул её пользователь или нет) сохраняется
     * само — его не нужно никуда переносить между кусками.
     */
    private fun appendThought(text: String) {
        if (text.isEmpty()) return
        val id = turnThought
        if (id != null) {
            val index = indexOfTail { it.id == id }
            if (index >= 0) {
                val old = items[index]
                // Дальше не растём: см. [THOUGHT_TEXT_LIMIT]. Маркер обрезки
                // ставит clampToolText, и стоит он ровно один раз: как только
                // длина дошла до предела, новые куски сюда уже не приходят.
                if (old.text.length >= THOUGHT_TEXT_LIMIT) return
                val sep = if (thoughtGap && old.text.isNotEmpty() && !old.text.endsWith("\n")) "\n\n" else ""
                items[index] = old.copy(
                    text = clampToolText(old.text + sep + text, THOUGHT_TEXT_LIMIT) ?: (old.text + sep + text),
                    streaming = true,
                )
                thoughtGap = false
                return
            }
        }
        val fresh = ChatItem(
            id = nextId(),
            kind = ItemKind.THOUGHT,
            text = clampToolText(text, THOUGHT_TEXT_LIMIT) ?: text,
            streaming = true,
        )
        items += fresh
        turnThought = fresh.id
        thoughtGap = false
    }

    /**
     * Индекс карточки по условию, перебирая ленту с конца.
     *
     * Поиск работает на каждый пришедший кусок: ответ ищут по id открытой
     * карточки, карточку инструмента — по идентификатору инструмента, и на
     * проигрыше гигантской истории таких проходов тысячи. Карточка, которую
     * сейчас дописывают, почти всегда стоит рядом с концом ленты, поэтому
     * первые [TAIL_SCAN] позиций смотрим напрямую: на обычном ходе это одна
     * проверка вместо прохода по всему чату. Дальше — обычный полный поиск, он
     * был единственным и раньше, так что поведение от этого не меняется.
     */
    private fun indexOfTail(predicate: (ChatItem) -> Boolean): Int {
        for (offset in 0 until minOf(items.size, TAIL_SCAN)) {
            val index = items.lastIndex - offset
            if (predicate(items[index])) return index
        }
        if (items.size <= TAIL_SCAN) return -1
        return items.indexOfFirst(predicate)
    }

    private fun replace(id: String, block: (ChatItem) -> ChatItem) {
        val index = indexOfTail { it.id == id }
        if (index >= 0) items[index] = block(items[index])
    }

    private fun appendInto(openId: String?, kind: ItemKind, text: String, setOpen: (String) -> Unit) {
        if (text.isEmpty()) return
        val id = openId
        if (id != null) {
            val index = indexOfTail { it.id == id && it.kind == kind }
            if (index >= 0) {
                val old = items[index]
                items[index] = old.copy(text = old.text + text, streaming = true)
                return
            }
        }
        val fresh = ChatItem(id = nextId(), kind = kind, text = text, streaming = true)
        items += fresh
        setOpen(fresh.id)
    }

    private fun upsertTool(tool: ToolCallView) {
        val index = indexOfTail { it.kind == ItemKind.TOOL && it.tool?.id == tool.id }
        if (index < 0) {
            items += ChatItem(id = nextId(), kind = ItemKind.TOOL, tool = tool)
            return
        }
        val old = items[index]
        items[index] = old.copy(tool = mergeViews(old.tool, tool), expanded = old.expanded)
    }

    private fun setPlan(entries: List<PlanEntry>) {
        if (entries.isEmpty()) {
            openPlan?.let { id -> items.removeAll { it.id == id } }
            openPlan = null
            return
        }
        val id = openPlan
        if (id != null && indexOfTail { it.id == id } >= 0) {
            replace(id) { it.copy(entries = entries) }
            return
        }
        val fresh = ChatItem(id = nextId(), kind = ItemKind.PLAN, entries = entries)
        items += fresh
        openPlan = fresh.id
    }

    private fun mergeViews(old: ToolCallView?, next: ToolCallView): ToolCallView {
        if (old == null) return next
        return next.copy(
            id = next.id.ifBlank { old.id },
            title = next.title.ifBlank { old.title },
            name = next.name ?: old.name,
            kind = if (next.kind == ToolKind.UNKNOWN) old.kind else next.kind,
            status = if (next.status == ToolStatus.UNKNOWN) old.status else next.status,
            text = next.text ?: old.text,
            diffPath = next.diffPath ?: old.diffPath,
            diffOld = next.diffOld ?: old.diffOld,
            diffNew = next.diffNew ?: old.diffNew,
            locations = next.locations.ifEmpty { old.locations },
            rawInputSummary = next.rawInputSummary ?: old.rawInputSummary,
            rawOutputSummary = next.rawOutputSummary ?: old.rawOutputSummary,
        )
    }

    companion object {
        /**
         * Предел текста рассуждений в одной карточке.
         *
         * Рассуждения — внутренняя кухня агента: карточка свёрнута по умолчанию,
         * и человек читает её выборочно. Между тем в длинном ходе Goose набирает
         * мысли одними кусками: в реальной сессии на 36 тысяч записей это
         * мегабайты UTF-16 в одном ChatItem, которые ещё и копируются при каждой
         * перерисовке. Ответ агента и тела инструментов под своими пределами,
         * текст ответа намеренно не режем — его читают целиком.
         */
        const val THOUGHT_TEXT_LIMIT = 30_000

        /**
         * Сколько последних карточек просматривает [indexOfTail] до полного
         * поиска. Ход goose чередует карточку рассуждений, карточки инструментов
         * и ответ — их обычно меньше десятка, так что запас здесь на порядок, а
         * стоит он максимум шестьдесят сравнений.
         */
        private const val TAIL_SCAN = 64
    }
}
