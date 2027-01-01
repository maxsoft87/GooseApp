package app.goose.acp

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Фейковый goose-агент для тестов: говорит по ACP v1 ровно то, что говорит
 * настоящий `goose serve` (проверено live-тестом LiveGooseTest).
 *
 * Порядок для хода с разрешением: prompt → чанки → session/request_permission →
 * ждём ответ клиента → ответ на prompt. Ответ клиента сохраняется в
 * [permissionAnswers], чтобы тест мог проверить точную форму `outcome`.
 */
class FakeAgent(
    val sessionId: String = "sess-1",
    private val protocolVersion: Int = 1,
) : WebSocketListener() {

    val raw = CopyOnWriteArrayList<String>()

    /** Что фейк отправил клиенту — для диагностики в сообщениях об ошибках. */
    val sent = CopyOnWriteArrayList<String>()

    /** Первый запрос по каждому методу — для проверок и для ответов. */
    private val requests = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()
    private var socket: WebSocket? = null
    private var promptId: JsonElement? = null
    private var permissionId: JsonElement? = null

    @Volatile var permissionAnswers: JsonObject? = null
        private set

    @Volatile var cancelNotifications: Int = 0
        private set

    /** Если задано — ближайший prompt отвечает ошибкой, ничего не транслируя. */
    @Volatile var promptFailure: Pair<Int, String>? = null

    /**
     * Если задано — ближайший `session/load` отвечает ошибкой и ничего не
     * реплеит. Так проверяют, что оборванный проигрыш не подменяет историю.
     */
    @Volatile var loadFailure: Pair<Int, String>? = null

    /** Методы, на которые фейк молчит — для проверки клиентского таймаута. */
    val silentMethods = java.util.concurrent.CopyOnWriteArraySet<String>()

    /**
     * Что фейк отвечает на `_goose/unstable/session/info`: сколько записей в
     * истории и чей ход сейчас идёт на сервере.
     */
    @Volatile var messageCount: Long? = 0L

    @Volatile var activeRunId: String? = null

    /** Сервер без session/info: фейк отвечает method not found. */
    @Volatile var infoUnsupported = false

    /**
     * Раздача списка чатов по курсору. `listNextCursor` добавляет хвост
     * второй страницы, сам хвост — в [listTail].
     */
    @Volatile var listNextCursor: String? = null

    @Volatile var listTail: List<JsonObject> = emptyList()

    val receivedMethods: List<String> get() = raw.mapNotNull { methodOf(it) }

    fun request(method: String): JsonObject? = requests[method]

    /* ------------------------------------------------------------------ */

    override fun onOpen(webSocket: WebSocket, response: Response) {
        socket = webSocket
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        raw += text
        val obj = runCatching { JSON.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val method = obj.str("method")
        val id = obj["id"]

        if (method == null) {
            // Ответ клиента на наш session/request_permission.
            if (id != null && id == permissionId) {
                permissionAnswers = obj
                finishPrompt()
            }
            return
        }

        requests.putIfAbsent(method, obj)
        if (method in silentMethods) return
        when (method) {
            "initialize" -> reply(id, initializeResult())
            "session/new" -> {
                reply(id, sessionResult())
                sendCommands()
            }
            "session/load" -> {
                val failure = loadFailure
                if (failure != null) {
                    loadFailure = null
                    fail(id, failure.first, failure.second)
                } else {
                    replayHistory()
                    reply(id, sessionResult())
                }
            }
            "session/list" -> reply(id, listResult(obj.obj("params")?.str("cursor")))
            "_goose/unstable/session/info" -> infoResult(id)
            "session/prompt" -> {
                promptId = id
                val failure = promptFailure
                if (failure != null) {
                    promptFailure = null
                    fail(id, failure.first, failure.second)
                } else {
                    streamAgentTurn()
                }
            }
            "session/set_mode", "session/delete" ->
                reply(id, buildJsonObject { })
            "session/set_config_option" -> setConfigOption(id, obj)
            else -> fail(id, RpcCodes.METHOD_NOT_FOUND, "fake: $method")
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
    }

    /**
     * Просим клиента ответить на запрос от агента. Так проверяют и метод,
     * которого клиент не знает, и отказ клиента от методов fs и terminal.
     */
    fun ask(method: String, id: String = "srv-9", params: JsonObject? = null) {
        send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", JSON.parseToJsonElement("\"$id\""))
                put("method", method)
                if (params != null) put("params", params) else putJsonObject("params") { }
            },
        )
    }

    /**
     * Рвём соединение так, чтобы клиент увидел обрыв, а не свой shutdown.
     * `WebSocket.cancel()` на серверной стороне MockWebServer падает с NPE,
     * поэтому сначала штатный close — клиент получает onClosing/onClosed.
     */
    fun dropConnection(code: Int = 1011) {
        val ws = socket
        socket = null
        try {
            ws?.close(code, "fake drop")
        } catch (_: Exception) {
            runCatching { ws?.cancel() }
        }
    }

    /** Сырой кадр от агента — проверяем стойкость клиента к мусору и будущим версиям. */
    fun sendText(text: String) {
        socket?.send(text)
    }

    /** Ответ на prompt с ошибкой — проверяем, что клиент несёт её в UI. */
    fun failNextPrompt(code: Int, message: String) {
        val id = promptId ?: return
        fail(id, code, message)
    }

    /* ------------------------------------------------------------------ *
     * Ответы
     * ------------------------------------------------------------------ */

    private fun initializeResult(): JsonObject = buildJsonObject {
        put("protocolVersion", protocolVersion)
        putJsonObject("agentInfo") {
            put("name", "goose")
            put("title", "Goose")
            put("version", "1.64.0")
        }
        putJsonObject("agentCapabilities") {
            put("loadSession", true)
            putJsonObject("sessionCapabilities") {
                putJsonObject("list") { }
                putJsonObject("delete") { }
                putJsonObject("close") { }
            }
            putJsonObject("promptCapabilities") {
                put("image", true)
                put("embeddedContext", true)
            }
        }
        put("authMethods", buildJsonArray {
            add(buildJsonObject {
                put("type", "agent")
                put("id", "goose-provider")
                put("name", "Configure Provider")
            })
        })
    }

    private fun sessionResult(): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        putJsonObject("modes") {
            put("currentModeId", "auto")
            put("availableModes", buildJsonArray {
                add(buildJsonObject { put("id", "auto"); put("name", "Auto") })
                add(buildJsonObject { put("id", "chat"); put("name", "Chat") })
            })
        }
        put("configOptions", buildJsonArray {
            add(buildJsonObject {
                put("id", "model")
                put("name", "Model")
                put("category", "model")
                put("type", "select")
                put("currentValue", "claude-sonnet-4-5")
                // goose отдаёт группы — клиент обязан развернуть их в плоский список
                put("options", buildJsonArray {
                    add(buildJsonObject {
                        put("group", "Anthropic")
                        put("options", buildJsonArray {
                            add(buildJsonObject { put("value", "claude-sonnet-4-5"); put("name", "Sonnet 4.5") })
                            add(buildJsonObject { put("value", "claude-haiku-4-5"); put("name", "Haiku 4.5") })
                        })
                    })
                })
            })
        })
    }

    /**
     * Ответ на session/set_config_option — как у живого goose: `value` обязан быть
     * плоским скаляром (ServerParams — untagged enum SessionConfigOptionValue),
     * а в ответе приходит ПОЛНЫЙ свежий список configOptions.
     */
    private fun setConfigOption(id: JsonElement?, request: JsonObject) {
        val params = request.obj("params")
        val value = params?.get("value")
        if (value != null && value !is JsonPrimitive) {
            // Ровно тот ответ, что даёт goose 1.64.0 на вложенный объект вместо скаляра.
            if (id == null) return
            send(buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                putJsonObject("error") {
                    put("code", RpcCodes.INVALID_PARAMS)
                    put("message", "Invalid params")
                    putJsonObject("data") {
                        put("error", "data did not match any variant of untagged enum SessionConfigOptionValue")
                        put("phase", "deserialization")
                    }
                }
            })
            return
        }

        val configId = params?.str("configId")
        val applied = (value as? JsonPrimitive)?.content
        val fresh = configOptionsWith(configId, applied)
        reply(id, buildJsonObject { put("configOptions", JsonArray(fresh)) })
    }

    private fun configOptionsWith(configId: String?, applied: String?): List<JsonObject> = buildList {
        add(buildJsonObject {
            put("id", "provider")
            put("name", "Provider")
            put("type", "select")
            put("currentValue", if (configId == "provider") applied ?: "anthropic" else "anthropic")
            put("options", buildJsonArray {
                add(buildJsonObject { put("value", "anthropic"); put("name", "Anthropic") })
                add(buildJsonObject { put("value", "openai"); put("name", "OpenAI") })
            })
        })
        add(buildJsonObject {
            put("id", "model")
            put("name", "Model")
            put("category", "model")
            put("type", "select")
            put("currentValue", if (configId == "model") applied ?: "claude-sonnet-4-5" else "claude-sonnet-4-5")
            put("options", buildJsonArray {
                add(buildJsonObject { put("value", "claude-sonnet-4-5"); put("name", "Sonnet 4.5") })
                add(buildJsonObject { put("value", "claude-haiku-4-5"); put("name", "Haiku 4.5") })
            })
        })
        add(buildJsonObject {
            put("id", "thinking")
            put("name", "Thinking")
            put("category", "thought_level")
            put("type", "boolean")
            put("currentValue", if (configId == "thinking") applied ?: "false" else "false")
        })
    }

    private fun listResult(cursor: String? = null): JsonObject = buildJsonObject {
        // Goose режет список по курсору: первая страница идёт без него,
        // хвост — только когда клиент прислал курсор обратно.
        val rows = if (cursor == null) {
            buildList {
                add(buildJsonObject {
                    put("sessionId", sessionId)
                    put("cwd", "/srv/project")
                    put("title", "Тестовая сессия")
                    put("updatedAt", "2026-12-21T10:00:00Z")
                })
            }
        } else {
            listTail
        }
        put("sessions", buildJsonArray { rows.forEach { add(it) } })
        if (cursor == null) {
            listNextCursor?.let { put("nextCursor", it) }
        }
    }

    /**
     * Ответ `_goose/unstable/session/info` в форме goose 1.65: сама запись
     * сессии в `session`, счётчик реплик и чужой активный прогон — в `_meta`.
     */
    private fun infoResult(id: JsonElement?) {
        if (infoUnsupported) {
            fail(id, RpcCodes.METHOD_NOT_FOUND, "fake: no session info")
            return
        }
        reply(
            id,
            buildJsonObject {
                putJsonObject("session") {
                    put("sessionId", sessionId)
                    put("cwd", "/srv/project")
                    put("title", "Тестовая сессия")
                    put("updatedAt", "2026-12-21T10:00:00Z")
                    putJsonObject("_meta") {
                        messageCount?.let { put("messageCount", it) }
                        putJsonObject("goose") {
                            activeRunId?.let { put("activeRunId", it) }
                        }
                    }
                }
            },
        )
    }

    /* ------------------------------------------------------------------ *
     * Активная часть: чанки, разрешения, реплей
     * ------------------------------------------------------------------ */

    private fun streamAgentTurn() {
        update { put("sessionUpdate", "agent_message_chunk"); textChunk("Прив") }
        update { put("sessionUpdate", "agent_message_chunk"); textChunk("ет") }
        update {
            put("sessionUpdate", "tool_call")
            put("toolCallId", "t-1")
            put("title", "read file README.md")
            put("kind", "read")
            put("status", "pending")
        }
        askPermission()
    }

    private fun askPermission() {
        val id = JSON.parseToJsonElement("\"srv-1\"")
        permissionId = id
        send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", "session/request_permission")
                putJsonObject("params") {
                    put("sessionId", sessionId)
                    putJsonObject("toolCall") {
                        put("toolCallId", "t-1")
                        put("title", "read file README.md")
                        put("kind", "read")
                        put("status", "pending")
                    }
                    put("options", buildJsonArray {
                        add(option("allow_always", "Allow always", "allow_always"))
                        add(option("allow_once", "Allow once", "allow_once"))
                        add(option("reject_once", "Deny once", "reject_once"))
                    })
                }
            },
        )
        // Разрешение могут не дать никогда — тест на таймауте, а не на зависании.
    }

    private fun option(id: String, name: String, kind: String) = buildJsonObject {
        put("optionId", id)
        put("name", name)
        put("kind", kind)
    }

    private fun finishPrompt() {
        val id = promptId ?: return
        update {
            put("sessionUpdate", "tool_call_update")
            put("toolCallId", "t-1")
            put("status", "completed")
        }
        update { put("sessionUpdate", "agent_message_chunk"); textChunk("готово") }
        update {
            put("sessionUpdate", "usage_update")
            put("used", 1200L)
            put("size", 200_000L)
        }
        reply(id, buildJsonObject {
            put("stopReason", "end_turn")
            putJsonObject("usage") { put("totalTokens", 1200L) }
        })
    }

    private fun replayHistory() {
        update { put("sessionUpdate", "user_message_chunk"); textChunk("вопрос из истории") }
        update { put("sessionUpdate", "agent_message_chunk"); textChunk("ответ из истории") }
        update {
            put("sessionUpdate", "unknown_from_the_future")
            put("payload", "клиент должен это пережить")
        }
    }

    private fun sendCommands() {
        update {
            put("sessionUpdate", "available_commands_update")
            put("availableCommands", buildJsonArray {
                add(buildJsonObject {
                    put("name", "compact")
                    put("description", "Свернуть историю")
                })
                add(buildJsonObject {
                    put("name", "review")
                    put("description", "Ревью диффа")
                    putJsonObject("input") { put("hint", "путь") }
                })
            })
        }
    }

    /* ------------------------------------------------------------------ */

    private fun update(builder: JsonObjectBuilder.() -> Unit) {
        send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "session/update")
                putJsonObject("params") {
                    put("sessionId", sessionId)
                    putJsonObject("update", builder)
                }
            },
        )
    }

    private fun JsonObjectBuilder.textChunk(text: String) {
        putJsonObject("content") {
            put("type", "text")
            put("text", text)
        }
    }

    private fun reply(id: JsonElement?, result: JsonObject) {
        if (id == null) return
        send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        })
    }

    private fun fail(id: JsonElement?, code: Int, message: String) {
        if (id == null) return
        send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        })
    }

    private fun send(element: JsonObject) {
        val text = JSON.encodeToString(element)
        sent += text
        socket?.send(text)
    }

    companion object {
        val JSON: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private fun methodOf(text: String): String? =
            runCatching { JSON.parseToJsonElement(text).jsonObject.str("method") }.getOrNull()
    }
}
