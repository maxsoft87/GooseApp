package app.goose.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * Модель данных ACP v1.
 *
 * Всё разобрано вручную из JsonElement: протокол расширяется, а клиент обязан
 * переживать неизвестные поля и неизвестные варианты. Каждый тип хранит ещё и
 * исходный [raw], чтобы UI мог дотянуться до того, что мы не предвидели.
 */

/** Причины остановки хода агента. */
enum class StopReason {
    END_TURN, MAX_TOKENS, MAX_TURN_REQUESTS, REFUSAL, CANCELLED, UNKNOWN;

    companion object {
        fun from(value: String?): StopReason = when (value) {
            "end_turn" -> END_TURN
            "max_tokens" -> MAX_TOKENS
            "max_turn_requests" -> MAX_TURN_REQUESTS
            "refusal" -> REFUSAL
            "cancelled" -> CANCELLED
            else -> UNKNOWN
        }
    }
}

/** Статус инструмента в карточке tool_call. */
enum class ToolStatus {
    PENDING, IN_PROGRESS, COMPLETED, FAILED, UNKNOWN;

    val isDone: Boolean get() = this == COMPLETED || this == FAILED

    companion object {
        fun from(value: String?): ToolStatus = when (value) {
            "pending" -> PENDING
            "in_progress" -> IN_PROGRESS
            "completed" -> COMPLETED
            "failed" -> FAILED
            else -> UNKNOWN
        }
    }
}

/** Род инструмента — подсказка для иконки/подписи карточки. */
enum class ToolKind {
    READ, EDIT, DELETE, MOVE, SEARCH, EXECUTE, THINK, FETCH, SWITCH_MODE, OTHER, UNKNOWN;

    companion object {
        fun from(value: String?): ToolKind = when (value) {
            "read" -> READ
            "edit" -> EDIT
            "delete" -> DELETE
            "move" -> MOVE
            "search" -> SEARCH
            "execute" -> EXECUTE
            "think" -> THINK
            "fetch" -> FETCH
            "switch_mode" -> SWITCH_MODE
            "other" -> OTHER
            else -> UNKNOWN
        }
    }
}

/** Статус пункта плана. */
enum class PlanStatus {
    PENDING, IN_PROGRESS, COMPLETED, FAILED, UNKNOWN;

    companion object {
        fun from(value: String?): PlanStatus = when (value) {
            "pending" -> PENDING
            "in_progress" -> IN_PROGRESS
            "completed" -> COMPLETED
            "failed" -> FAILED
            else -> UNKNOWN
        }
    }
}

enum class PermissionKind(val isAllow: Boolean) {
    ALLOW_ONCE(true), ALLOW_ALWAYS(true), REJECT_ONCE(false), REJECT_ALWAYS(false), UNKNOWN(false);

    companion object {
        fun from(value: String?): PermissionKind = when (value) {
            "allow_once" -> ALLOW_ONCE
            "allow_always" -> ALLOW_ALWAYS
            "reject_once" -> REJECT_ONCE
            "reject_always" -> REJECT_ALWAYS
            else -> UNKNOWN
        }
    }
}

data class Implementation(val name: String?, val title: String?, val version: String?) {
    fun label(): String = listOfNotNull(title ?: name, version?.let { "v$it" }).joinToString(" ")

    companion object {
        fun from(obj: JsonObject?) = if (obj == null) null else Implementation(
            name = obj.str("name"),
            title = obj.str("title"),
            version = obj.str("version"),
        )
    }
}

/** Возможности агента, которые важны клиенту. */
data class AgentCapabilities(
    val loadSession: Boolean,
    val canList: Boolean,
    val canDelete: Boolean,
    val canClose: Boolean,
    val image: Boolean,
    val embeddedContext: Boolean,
) {
    companion object {
        val EMPTY = AgentCapabilities(false, false, false, false, false, false)

        fun from(obj: JsonObject?): AgentCapabilities {
            if (obj == null) return EMPTY
            val session = obj.obj("sessionCapabilities")
            val prompt = obj.obj("promptCapabilities")
            return AgentCapabilities(
                loadSession = obj.boolValue("loadSession") == true,
                canList = session?.containsKey("list") == true,
                canDelete = session?.containsKey("delete") == true,
                canClose = session?.containsKey("close") == true,
                image = prompt?.boolValue("image") == true,
                embeddedContext = prompt?.boolValue("embeddedContext") == true,
            )
        }
    }
}

data class AuthMethod(val id: String, val name: String, val description: String?)

data class InitializeResult(
    val protocolVersion: Long,
    val agentInfo: Implementation?,
    val capabilities: AgentCapabilities,
    val authMethods: List<AuthMethod>,
) {
    companion object {
        fun from(obj: JsonObject) = InitializeResult(
            protocolVersion = obj.longValue("protocolVersion") ?: 0,
            agentInfo = Implementation.from(obj.obj("agentInfo")),
            capabilities = AgentCapabilities.from(obj.obj("agentCapabilities")),
            authMethods = obj.objects("authMethods").mapNotNull { method ->
                // AuthMethod — externally tagged: {"type":"agent","id":...,"name":...}
                val id = method.str("id") ?: return@mapNotNull null
                AuthMethod(
                    id = id,
                    name = method.str("name") ?: id,
                    description = method.str("description"),
                )
            },
        )
    }
}

/** Строка из session/list. */
data class SessionInfo(
    val sessionId: String,
    val cwd: String,
    val title: String?,
    val updatedAt: String?,
) {
    companion object {
        fun from(obj: JsonObject) = SessionInfo(
            sessionId = obj.str("sessionId") ?: "",
            cwd = obj.str("cwd") ?: "",
            title = obj.str("title"),
            updatedAt = obj.str("updatedAt"),
        )
    }
}

data class SessionListPage(val sessions: List<SessionInfo>, val nextCursor: String?)

/**
 * Дешёвые признаки жизни сессии из `_goose/unstable/session/info`.
 *
 * Нужны потому, что goose не рассылает ход одной сессии нескольким клиентам:
 * живой прогон показал, что второй сокет, открывший ту же сессию через
 * `session/load`, не получил ни одного `session/update`, пока первый клиент
 * стримил ответ. Единственный способ видеть задачу, запущенную на ПК, —
 * опрашивать сервер и перезапрашивать историю. Чтобы опрос не стоил полной
 * загрузки чата, сервер отдаёт два дешёвых поля:
 *
 * - `activeRunId` — идёт ли сейчас ход (проверено: он появляется, когда задачу
 *   запустил другой клиент, и гаснет после `end_turn`);
 * - `messageCount` — сколько записей в истории; во время хода с инструментами
 *   он растёт 1 → 3 → 5 → 7 → 9, то есть по одной на каждое завершённое
 *   сообщение, и по нему видно, что чат изменился, не читая саму историю.
 *
 * Все поля могут быть null: старый сервер метода не знает или не кладёт `_meta`.
 */
data class SessionSignals(
    val messageCount: Long?,
    val activeRunId: String?,
    val updatedAt: String?,
    val title: String?,
    val cwd: String?,
)

/** Режим сессии (agent / approve / chat и т.п. — что отдаст goose). */
data class SessionMode(val id: String, val name: String, val description: String?)

data class ModesInfo(val currentModeId: String, val availableModes: List<SessionMode>)

/**
 * Отметка реплики пользователя в серверной истории: когда она задана и что в
 * ней было. `createdAt` — unix-секунды из поля `created`, на том же языке goose
 * принимает `_goose/unstable/session/conversation/truncate`.
 */
data class UserMark(val createdAt: Long, val text: String)

/** Пункт выбора в config_option типа select. */
data class ConfigChoice(val id: String, val name: String)

/**
 * Настройка сессии из `configOptions`: у goose там живёт в том числе выбор
 * провайдера/модели, поэтому клиент обязан уметь показывать это списком.
 */
data class ConfigOption(
    val id: String,
    val name: String,
    val description: String?,
    val category: String?,
    val type: String,
    val currentValue: String?,
    val options: List<ConfigChoice>,
) {
    val isModelish: Boolean
        get() = category == "model" || id.contains("model", ignoreCase = true)

    companion object {
        fun from(obj: JsonObject): ConfigOption? {
            val id = obj.str("id") ?: return null
            return ConfigOption(
                id = id,
                name = obj.str("name") ?: id,
                description = obj.str("description"),
                category = obj.str("category"),
                type = obj.str("type") ?: "select",
                currentValue = valueText(obj["currentValue"]),
                options = parseChoices(obj["options"]),
            )
        }

        /** currentValue у boolean-опции — bool, у select — строка. */
        private fun valueText(element: JsonElement?): String? = when (element) {
            null, is JsonNull -> null
            is JsonPrimitive -> element.contentOrNullSafe()
            else -> element.toString()
        }

        /** options бывает плоским списком либо группами {group, options:[...]} — разворачиваем. */
        private fun parseChoices(element: JsonElement?): List<ConfigChoice> {
            val items = element as? JsonArray ?: return emptyList()
            val out = mutableListOf<ConfigChoice>()
            for (item in items.filterIsInstance<JsonObject>()) {
                val nested = item.arr("options")
                if (nested != null) {
                    out += parseChoices(nested)
                    continue
                }
                val value = item.str("value") ?: item.str("id") ?: continue
                out += ConfigChoice(id = value, name = item.str("name") ?: value)
            }
            return out
        }
    }
}

/** Slash-команда из available_commands_update. */
data class AvailableCommand(val name: String, val description: String, val takesInput: Boolean)

data class PlanEntry(val content: String, val status: PlanStatus, val priority: String?)

data class Usage(val used: Long, val size: Long?, val costAmount: Double?, val costCurrency: String?) {
    fun percent(): Int? {
        val total = size?.takeIf { it > 0 } ?: return null
        return ((used.toDouble() / total) * 100).toInt().coerceIn(0, 100)
    }
}

/**
 * Инструмент в ленте. Собирается из tool_call и последующих tool_call_update:
 * update приходит с заполненными только изменёнными полями.
 */
data class ToolCallView(
    val id: String,
    val title: String,
    val name: String?,
    val kind: ToolKind,
    val status: ToolStatus,
    val text: String?,
    val diffPath: String?,
    val diffOld: String?,
    val diffNew: String?,
    val locations: List<String>,
    val rawInputSummary: String?,
    val rawOutputSummary: String?,
) {
    /** Что показать одной строкой под заголовком карточки. */
    fun subtitle(): String? = listOfNotNull(diffPath, rawInputSummary, text)
        .firstOrNull { it.isNotBlank() }

    fun body(): String? = listOfNotNull(
        diffNew?.let { new ->
            val old = diffOld
            if (old.isNullOrBlank()) new else diffToMarkdown(old, new)
        },
        text,
        rawOutputSummary,
    ).filter { it.isNotBlank() }.joinToString("\n\n")

    companion object {
        fun from(obj: JsonObject): ToolCallView? {
            val id = obj.str("toolCallId") ?: return null
            val contents = obj.arr("content") ?: JsonArray(emptyList())
            var text: String? = null
            var diffPath: String? = null
            var diffOld: String? = null
            var diffNew: String? = null
            for (item in contents.filterIsInstance<JsonObject>()) {
                when (item.str("type")) {
                    "diff" -> {
                        diffPath = item.str("path")
                        diffOld = item.str("oldText")
                        diffNew = item.str("newText")
                    }
                    else -> {
                        // {"type":"content","content":{...}} и всё неизвестное — в текст
                        val block = if (item.str("type") == "content") item.obj("content") ?: item else item
                        contentBlockText(block)?.let { chunk ->
                            text = if (text == null) chunk else "$text\n$chunk"
                        }
                    }
                }
            }
            return ToolCallView(
                id = id,
                title = obj.str("title") ?: "",
                name = obj.str("name"),
                kind = ToolKind.from(obj.str("kind")),
                status = ToolStatus.from(obj.str("status")),
                text = clampToolText(text),
                diffPath = diffPath,
                diffOld = clampToolText(diffOld),
                diffNew = clampToolText(diffNew),
                locations = obj.objects("locations").mapNotNull { it.str("path") },
                rawInputSummary = summarize(obj["rawInput"]),
                rawOutputSummary = summarize(obj["rawOutput"]),
            )
        }

        /** tool_call_update содержит только изменённые поля — дописываем к старому. */
        fun merge(old: ToolCallView?, update: JsonObject): ToolCallView? {
            val next = from(update) ?: return old
            if (old == null) return next
            return next.copy(
                title = update.str("title") ?: old.title,
                name = update.str("name") ?: old.name,
                kind = if (update.str("kind") != null) next.kind else old.kind,
                status = if (update.str("status") != null) next.status else old.status,
                text = next.text ?: old.text,
                diffPath = next.diffPath ?: old.diffPath,
                diffOld = next.diffOld ?: old.diffOld,
                diffNew = next.diffNew ?: old.diffNew,
                locations = next.locations.ifEmpty { old.locations },
                rawInputSummary = next.rawInputSummary ?: old.rawInputSummary,
                rawOutputSummary = next.rawOutputSummary ?: old.rawOutputSummary,
            )
        }
    }
}

/** Запрос подтверждения на инструмент. */
data class PermissionOption(val id: String, val name: String, val kind: PermissionKind)

data class PermissionRequest(
    /** id JSON-RPC-запроса, с которым агент попросил разрешение. */
    val requestId: RpcId,
    val sessionId: String,
    val toolCall: ToolCallView?,
    val options: List<PermissionOption>,
) {
    val title: String get() = toolCall?.title?.takeIf { it.isNotBlank() } ?: toolCall?.name ?: "Инструмент"

    fun option(kind: PermissionKind): PermissionOption? = options.firstOrNull { it.kind == kind }
}

/* ---------------------------------------------------------------------------
 * Контент
 * ------------------------------------------------------------------------ */

/**
 * Текст из ContentBlock. Возвращает null для неизвестных блоков — их мы
 * не показываем, но и не падаем.
 */
fun contentBlockText(block: JsonObject?): String? {
    if (block == null) return null
    return when (block.str("type")) {
        "text" -> block.str("text")
        "resource_link" -> block.str("name") ?: block.str("uri")
        "image" -> block.str("uri") ?: "[изображение]"
        "audio" -> block.str("uri") ?: "[аудио]"
        "resource" -> embeddedResourceText(block.obj("resource"))
        else -> block.str("text")
    }
}

private fun embeddedResourceText(resource: JsonObject?): String? {
    if (resource == null) return null
    resource.str("text")?.let { return it }
    val uri = resource.str("uri") ?: return null
    return "Содержимое $uri не отображается (base64)"
}

/** Сборка текстового блока для session/prompt. */
fun textBlock(text: String): JsonObject = buildJsonObject {
    put("type", "text")
    put("text", text)
}

/**
 * Картинка, готовая к отправке: base64 без переносов и MIME-тип.
 *
 * Тип живёт в :acp, а не в приложении, чтобы форма кадра проверялась юнит-тестом
 * без Android'а: base64 сюда приезжает уже упакованным (см. ImagePrep в :app).
 */
data class PromptImage(val base64: String, val mimeType: String) {
    init {
        require(base64.isNotBlank()) { "пустой base64 в image-блоке" }
        require(mimeType.isNotBlank()) { "у image-блока обязан быть mimeType" }
    }
}

/**
 * Сборка блока изображения для session/prompt.
 *
 * Форма — ContentBlock::Image из спецификации ACP: тег `type`, base64 в `data`
 * и `mimeType` в camelCase. Goose принимает такой блок, когда объявил
 * `image=true` в promptCapabilities ([AgentCapabilities.image]); с моделью без
 * зрения сервер ответит своей ошибкой — кадр при этом корректный.
 */
fun imageBlock(image: PromptImage): JsonObject = buildJsonObject {
    put("type", "image")
    put("mimeType", image.mimeType)
    put("data", image.base64)
}

/** Короткая человекочитаемая сводка по произвольному JSON (для карточки). */
/**
 * Потолок текста в карточке инструмента.
 *
 * Goose кладёт в один `tool_call` вывод целых файлов: по живой базе — 11
 * сообщений тяжелее 1 МБ, рекордное 3 419 552 символа. На телефоне такая
 * карточка стоит втрое дороже своего размера (Kotlin String — UTF-16), а
 * при открытии чата проигрывается целиком: на чате в 90 МБ это верный
 * OutOfMemory, то есть «диалог загрузился не весь». Тело инструмента — не
 * ответ агента, его читают редко и всегда можно открыть на том же ПК, поэтому
 * режем, но честно: цифра в маркере настоящая.
 */
const val TOOL_TEXT_LIMIT = 8_000

/** Отрезать хвост длинного текста карточки, сохранив размер оригинала в маркере. */
fun clampToolText(value: String?, limit: Int = TOOL_TEXT_LIMIT): String? {
    if (value == null || value.length <= limit) return value
    return value.take(limit) + "\n…[обрезано: всего ${value.length} символов]"
}

fun summarize(element: JsonElement?, limit: Int = 2000): String? {
    if (element == null || element is JsonNull) return null
    val text = when (element) {
        is JsonPrimitive -> element.contentOrNullSafe() ?: return null
        else -> {
            val pretty = element.toString()
            // Для частых у goose {"command":"..."} и подобных показываем значения.
            val joined = flattenValues(element)
            joined.ifBlank { pretty }
        }
    }
    val oneLine = text.replace('\t', ' ').let {
        if (it.length <= limit) it else it.take(limit) + "…"
    }
    return oneLine.ifBlank { null }
}

private fun flattenValues(element: JsonElement, depth: Int = 0): String {
    val result = when (element) {
        is JsonNull -> ""
        is JsonPrimitive -> element.contentOrNullSafe() ?: ""
        is JsonArray -> element.joinToString(" ") { flattenValues(it, depth + 1) }
        is JsonObject -> element.entries.joinToString(" ") { entry ->
            val value = entry.value
            when (value) {
                is JsonObject, is JsonArray -> "${entry.key} ${flattenValues(value, depth + 1)}"
                is JsonNull -> ""
                is JsonPrimitive -> {
                    val v = value.contentOrNullSafe().orEmpty()
                    if (v.isBlank()) "" else "${entry.key}=$v"
                }
            }
        }
    }
    return if (result.length <= 4000) result else result.take(4000)
}

/** Очень простой рендер unified-подобного диффа в markdown. */
fun diffToMarkdown(old: String, new: String): String {
    val oldLines = old.lines()
    val newLines = new.lines()
    val sb = StringBuilder("```diff\n")
    var i = 0
    var j = 0
    var budget = 400
    while ((i < oldLines.size || j < newLines.size) && budget-- > 0) {
        val o = oldLines.getOrNull(i)
        val n = newLines.getOrNull(j)
        when {
            o == n -> {
                sb.append(' ').append(o).append('\n'); i++; j++
            }
            o != null && n != null && oldLines.subList(i, oldLines.size).contains(n) &&
                oldLines.subList(i, minOf(oldLines.size, i + 6)).contains(n) -> {
                sb.append('-').append(o).append('\n'); i++
            }
            o != null && newLines.subList(j, minOf(newLines.size, j + 6)).contains(o) -> {
                sb.append('+').append(n).append('\n'); j++
            }
            else -> {
                if (o != null) sb.append('-').append(o).append('\n')
                if (n != null) sb.append('+').append(n).append('\n')
                i++; j++
            }
        }
    }
    sb.append("```")
    return sb.toString()
}
