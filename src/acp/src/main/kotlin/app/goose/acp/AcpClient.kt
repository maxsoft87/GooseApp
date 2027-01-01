package app.goose.acp

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Ошибка клиента до отправки запроса: нет соединения, сервер не инициализирован. */
class AcpLocalException(message: String) : Exception(message)

/** Сводка состояния подключения для индикатора и экрана настроек. */
data class LinkInfo(
    val state: LinkState = LinkState.CLOSED,
    val agent: Implementation? = null,
    val capabilities: AgentCapabilities = AgentCapabilities.EMPTY,
    val needsAuth: Boolean = false,
    val lastError: String? = null,
) {
    val ready: Boolean get() = state.isUsable && agent != null
}

/**
 * Клиент Agent Client Protocol поверх [AcpTransport].
 *
 * Реализован стандартный ACP v1, плюс немного goose-методов из семейства
 * `_goose/unstable/…`: смена рабочей директории, сведения о сессии, экспорт
 * истории и её откат ради правки сообщения. Каждый из них завязан на ответ
 * сервера, а не на capabilities (goose их не объявляет), поэтому держим их
 * отдельно и по одному, чтобы обновление сервера не ломало основной путь.
 *
 * Порядок работы: [start] → дождаться [LinkInfo.ready] → [newSession] или
 * [loadSession] → [prompt]. События прилетают в [events].
 */
class AcpClient(
    private val transport: AcpTransport,
    private val scope: CoroutineScope,
    private val clientName: String = "goose-mobile",
    private val clientVersion: String = "1.0.0",
    private val defaultTimeoutMs: Long = 30_000,
) {
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<RpcId, CompletableDeferred<JsonElement>>()
    /** Запросы разрешения, ожидающие ответа пользователя: id запроса → id сессии. */
    private val waitingPermissions = ConcurrentHashMap<RpcId, String>()

    private val _events = MutableSharedFlow<AcpEvent>(extraBufferCapacity = 4096)
    val events: SharedFlow<AcpEvent> = _events.asSharedFlow()

    private val _link = MutableStateFlow(LinkInfo())
    val link: StateFlow<LinkInfo> = _link.asStateFlow()

    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    /** Сессии с незавершённым ходом агента. */
    val busy: StateFlow<Set<String>> = _busy.asStateFlow()

    private var collector: Job? = null
    @Volatile private var initDone = false

    val agentInfo: Implementation? get() = _link.value.agent
    val capabilities: AgentCapabilities get() = _link.value.capabilities

    fun start() {
        if (collector == null) {
            collector = scope.launch {
                transport.events.collect { event -> onTransportEvent(event) }
            }
            scope.launch {
                transport.state.collect { state ->
                    _link.value = _link.value.copy(state = state)
                }
            }
        }
        transport.start()
    }

    suspend fun stop() {
        collector?.cancel()
        collector = null
        transport.shutdown()
        failPending("Клиент остановлен")
        initDone = false
        _link.value = LinkInfo()
        _busy.value = emptySet()
    }

    /** Переподключиться вручную (кнопка в UI). */
    fun reconnect() {
        initDone = false
        transport.start()
    }

    /* ------------------------------------------------------------------ *
     * Транспорт
     * ------------------------------------------------------------------ */

    private fun onTransportEvent(event: TransportEvent) {
        when (event) {
            is TransportEvent.Opened -> {
                _link.value = _link.value.copy(state = LinkState.OPEN, lastError = null)
                initDone = false
                // initialize обязан идти в отдельной корутине: call() ждёт ответа,
                // а ответ приходит этим же коллектором.
                scope.launch { handshake() }
            }
            is TransportEvent.Closed -> {
                initDone = false
                _link.value = _link.value.copy(
                    state = if (event.fatal) LinkState.CLOSED else LinkState.RECONNECTING,
                    lastError = event.reason,
                )
                failPending(event.reason)
                val active = _busy.value
                _busy.value = emptySet()
                active.forEach { sessionId ->
                    push(AcpEvent.TurnFailed(sessionId, "Связь потеряна: ${event.reason}", 0))
                }
                waitingPermissions.clear()
                push(AcpEvent.Disconnected(event.reason, event.fatal, event.retryInMs))
            }
            is TransportEvent.Frame -> onFrame(event.frame)
        }
    }

    private suspend fun handshake() {
        try {
            val result = initialize()
            initDone = true
            _link.value = _link.value.copy(
                state = LinkState.OPEN,
                agent = result.agentInfo,
                capabilities = result.capabilities,
                needsAuth = false,
                lastError = null,
            )
            push(
                AcpEvent.Connected(
                    protocolVersion = result.protocolVersion,
                    agentInfo = result.agentInfo,
                    capabilities = result.capabilities,
                    authMethods = result.authMethods,
                ),
            )
        } catch (t: Throwable) {
            initDone = false
            val reason = t.displayMessage()
            _link.value = _link.value.copy(lastError = reason)
            push(AcpEvent.Disconnected(reason, fatal = false, retryInMs = null))
        }
    }

    private fun onFrame(frame: RpcFrame) {
        when (frame) {
            is RpcFrame.Success -> {
                val id = frame.id ?: return
                pending.remove(id)?.complete(frame.result ?: JsonObject(emptyMap()))
            }
            is RpcFrame.Failure -> {
                val id = frame.id ?: return
                waitingPermissions.remove(id)
                pending.remove(id)?.completeExceptionally(AcpRemoteException(frame.error))
            }
            is RpcFrame.Request -> handleAgentRequest(frame)
            is RpcFrame.Notification -> handleAgentNotification(frame)
        }
    }

    private fun failPending(reason: String) {
        if (pending.isEmpty()) return
        val snapshot = pending.toMap()
        pending.clear()
        snapshot.forEach { (_, deferred) ->
            deferred.completeExceptionally(AcpLocalException("Соединение потеряно ($reason)"))
        }
    }

    /* ------------------------------------------------------------------ *
     * Запросы агента к клиенту
     * ------------------------------------------------------------------ */

    private fun handleAgentRequest(frame: RpcFrame.Request) {
        when (frame.method) {
            "session/request_permission" -> requestPermission(frame)
            "elicitation/create" -> respond(frame) {
                buildJsonObject { put("action", "decline") }
            }
            "fs/read_text_file", "fs/write_text_file" -> fail(
                frame,
                RpcCodes.METHOD_NOT_FOUND,
                "Мобильный клиент не предоставляет файловую систему клиента",
            )
            "terminal/create", "terminal/output", "terminal/release", "terminal/wait_for_exit", "terminal/kill" ->
                fail(frame, RpcCodes.METHOD_NOT_FOUND, "Мобильный клиент не предоставляет терминал")
            else -> {
                push(AcpEvent.Verbose("Неизвестный запрос от агента: ${frame.method}"))
                fail(frame, RpcCodes.METHOD_NOT_FOUND, "Метод не поддерживается: ${frame.method}")
            }
        }
    }

    private fun requestPermission(frame: RpcFrame.Request) {
        val params = frame.params
        val sessionId = params?.str("sessionId") ?: run {
            fail(frame, RpcCodes.INVALID_PARAMS, "Нет sessionId в запросе разрешения")
            return
        }
        val options = params.objects("options").mapNotNull { option ->
            val id = option.str("optionId") ?: return@mapNotNull null
            PermissionOption(
                id = id,
                name = option.str("name") ?: id,
                kind = PermissionKind.from(option.str("kind")),
            )
        }
        if (options.isEmpty()) {
            // Без вариантов отвечать нечем — сразу отмена, чтобы агент не висел.
            sendOutcome(frame.id, null)
            return
        }
        waitingPermissions[frame.id] = sessionId
        push(
            AcpEvent.PermissionNeeded(
                PermissionRequest(
                    requestId = frame.id,
                    sessionId = sessionId,
                    toolCall = params.obj("toolCall")?.let { ToolCallView.from(it) },
                    options = options,
                ),
            ),
        )
    }

    /**
     * Ответ на [AcpEvent.PermissionNeeded]. optionId == null означает «отменено»
     * (так обязано быть, когда пользователь жмёт «стоп»).
     */
    fun answerPermission(requestId: RpcId, optionId: String?) {
        if (waitingPermissions.remove(requestId) == null) return
        sendOutcome(requestId, optionId)
    }

    private fun sendOutcome(requestId: RpcId, optionId: String?) {
        // RequestPermissionResponse { outcome: RequestPermissionOutcome }, а сам
        // outcome — internally tagged: {"outcome":"selected","optionId":"…"}.
        respond(requestId) {
            buildJsonObject {
                put("outcome", buildJsonObject {
                    if (optionId == null) {
                        put("outcome", "cancelled")
                    } else {
                        put("outcome", "selected")
                        put("optionId", optionId)
                    }
                })
            }
        }
    }

    private fun handleAgentNotification(frame: RpcFrame.Notification) {
        when (frame.method) {
            "session/update" -> {
                val params = frame.params ?: return
                val sessionId = params.str("sessionId") ?: return
                val update = Update.decode(sessionId, params.obj("update")) ?: return
                push(AcpEvent.SessionUpdate(update))
            }
            else -> push(AcpEvent.Verbose("Уведомление: ${frame.method}"))
        }
    }

    private inline fun respond(frame: RpcFrame.Request, builder: () -> JsonObject) {
        respond(frame.id, builder())
    }

    private inline fun respond(id: RpcId, builder: () -> JsonObject) {
        respond(id, builder())
    }

    private fun respond(id: RpcId, result: JsonObject) {
        transport.send(RpcFrame.Success(id, result))
    }

    private fun fail(frame: RpcFrame.Request, code: Int, message: String) {
        transport.send(RpcFrame.Failure(frame.id, RpcErrorData(code, message)))
    }

    /* ------------------------------------------------------------------ *
     * Общие запросы
     * ------------------------------------------------------------------ */

    private suspend fun call(method: String, params: JsonObject?, timeoutMs: Long?): JsonElement {
        if (!transport.state.value.isUsable) {
            throw AcpLocalException("Нет соединения с сервером")
        }
        val id = RpcId.Num(nextId.getAndIncrement())
        val deferred = CompletableDeferred<JsonElement>()
        pending[id] = deferred
        try {
            val sent = transport.send(RpcFrame.Request(id, method, params))
            if (!sent) {
                pending.remove(id)
                throw AcpLocalException("Нет соединения: кадр не отправлен")
            }
            val result = if (timeoutMs == null) {
                deferred.await()
            } else {
                withTimeoutOrNull(timeoutMs) { deferred.await() }
            }
            if (result == null) {
                // Вежливо просим агента отменить именно этот запрос.
                transport.send(
                    RpcFrame.Notification(
                        "$/cancel_request",
                        buildJsonObject { put("requestId", id.toElement()) },
                    ),
                )
                throw AcpLocalException("Сервер не ответил за ${timeoutMs!! / 1000} с на «$method»")
            }
            return result
        } catch (t: Throwable) {
            pending.remove(id)
            throw t
        }
    }

    private suspend fun notify(method: String, params: JsonObject?) {
        if (!transport.state.value.isUsable) return
        transport.send(RpcFrame.Notification(method, params))
    }

    private fun push(event: AcpEvent) {
        _events.tryEmit(event)
    }

    /* ------------------------------------------------------------------ *
     * Методы ACP v1
     * ------------------------------------------------------------------ */

    suspend fun initialize(): InitializeResult {
        val params = buildJsonObject {
            put("protocolVersion", 1)
            put("clientCapabilities", buildJsonObject {
                put("fs", buildJsonObject {
                    put("readTextFile", false)
                    put("writeTextFile", false)
                })
                put("terminal", false)
            })
            put("clientInfo", buildJsonObject {
                put("name", clientName)
                put("title", "Goose Mobile")
                put("version", clientVersion)
            })
        }
        val result = call("initialize", params, timeoutMs = 15_000)
        return InitializeResult.from(result as? JsonObject ?: JsonObject(emptyMap()))
    }

    /** Агент просит авторизоваться (у goose метод «goose-provider»). */
    suspend fun authenticate(methodId: String, env: Map<String, String> = emptyMap()) {
        val params = buildJsonObject {
            put("methodId", methodId)
            if (env.isNotEmpty()) {
                put("env", buildJsonObject { env.forEach { (k, v) -> put(k, v) } })
            }
        }
        call("authenticate", params, timeoutMs = 30_000)
    }

    data class NewSession(val sessionId: String, val snapshot: SessionSnapshot)

    suspend fun newSession(cwd: String): SessionSnapshot {
        val params = buildJsonObject {
            put("cwd", cwd)
            put("mcpServers", JsonArray(emptyList()))
        }
        val result = call("session/new", params, timeoutMs = 30_000) as? JsonObject
            ?: throw AcpLocalException("Пустой ответ на session/new")
        val sessionId = result.str("sessionId")
            ?: throw AcpLocalException("Сервер не вернул sessionId")
        return snapshotOf(sessionId, result)
    }

    /**
     * Загрузить существующую сессию. Goose проигрывает историю теми же
     * session/update, поэтому вокруг ставим рамки [AcpEvent.ReplayStarted] и
     * [AcpEvent.ReplayFinished], чтобы UI мог очистить транскрипт.
     */
    /**
     * Запрос истории сессии.
     *
     * Рамки [AcpEvent.ReplayStarted]/[AcpEvent.ReplayFinished] окружают проигрыш
     * на обоих путях — и когда `session/load` ответил, и когда нет. Второй путь
     * важнее, чем кажется: куски истории приходят отдельными уведомлениями, и
     * без закрытия рамки клиент остался бы с черновиком, в который верят до
     * следующих событий.
     *
     * [AcpEvent.ReplayFinished.aborted] говорит, что до конца мы не дошли:
     * таймаут на большой истории, обрыв транспорта или отмена корутины того,
     * кто ждал ответ.
     */
    suspend fun loadSession(sessionId: String, cwd: String): SessionSnapshot {
        push(AcpEvent.ReplayStarted(sessionId))
        try {
            val params = buildJsonObject {
                put("sessionId", sessionId)
                put("cwd", cwd)
                put("mcpServers", JsonArray(emptyList()))
            }
            val result = call("session/load", params, timeoutMs = 60_000) as? JsonObject
                ?: JsonObject(emptyMap())
            val snapshot = snapshotOf(sessionId, result)
            push(AcpEvent.ReplayFinished(sessionId))
            return snapshot
        } catch (t: Throwable) {
            push(AcpEvent.ReplayFinished(sessionId, aborted = true))
            throw t
        }
    }

    suspend fun listSessions(cwd: String? = null, cursor: String? = null): SessionListPage {
        val params = buildJsonObject {
            if (!cwd.isNullOrBlank()) put("cwd", cwd)
            if (!cursor.isNullOrBlank()) put("cursor", cursor)
        }
        val result = call("session/list", params, timeoutMs = defaultTimeoutMs) as? JsonObject
            ?: return SessionListPage(emptyList(), null)
        return SessionListPage(
            sessions = result.objects("sessions").mapNotNull { obj ->
                SessionInfo.from(obj).takeIf { it.sessionId.isNotBlank() }
            },
            nextCursor = result.str("nextCursor"),
        )
    }

    /**
     * Сменить рабочую директорию уже открытой сессии.
     *
     * Метод из семейства `_goose/unstable/…`: goose не объявляет его в capabilities, поэтому
     * про возможность судить нечем — только по ответу. Форму проверял живым
     * прогоном на goose 1.64.0: поля `sessionId` + `workingDir` (camelCase,
     * `working_dir` сервер отвергает как «missing field `workingDir`»), успешный
     * ответ — пустой объект `{}`.
     *
     * Существование пути проверять не нужно: сервер проверяет сам и отвечает
     * `-32602 Invalid params` с пояснением «invalid directory path». Клиент
     * показывает этот ответ как есть.
     *
     * Применяется к живой сессии сразу, без пересоздания и без session/load.
     */
    suspend fun updateWorkingDir(sessionId: String, workingDir: String) {
        call(
            "_goose/unstable/session/working-dir/update",
            buildJsonObject {
                put("sessionId", sessionId)
                put("workingDir", workingDir)
            },
            timeoutMs = defaultTimeoutMs,
        )
    }

    /**
     * Запись сессии с сервера (`_goose/unstable/session/info`).
     *
     * Метод goose не объявляет в capabilities, поэтому про возможность судить
     * нечем: на неизвестном сервере прилетает `METHOD_NOT_FOUND`, и решение,
     * что с этим делать, принимает вызывающий — одному хватит null, другому
     * важно перестать опрашивать сервер совсем.
     */
    private suspend fun sessionInfo(sessionId: String): JsonObject? {
        val result = call(
            "_goose/unstable/session/info",
            buildJsonObject { put("sessionId", sessionId) },
            timeoutMs = defaultTimeoutMs,
        ) as? JsonObject ?: return null
        return result.obj("session")
    }

    /**
     * Рабочая директория сессии по мнению сервера (`_goose/unstable/session/info`).
     *
     * Это проба, а не требование: не ответила — возвращаем null и живём с тем,
     * что уже знаем.
     */
    suspend fun sessionWorkingDir(sessionId: String): String? =
        runCatching { sessionInfo(sessionId)?.str("cwd")?.takeIf { it.isNotBlank() } }.getOrNull()

    /**
     * Признаки жизни сессии: идёт ли ход и сколько в истории сообщений.
     *
     * Единственный дешёвый способ заметить, что чат изменил другой клиент, —
     * полная перезагрузка истории на каждый опрос стоила бы десятки мегабайт.
     *
     * Бросает [AcpRemoteException] с [RpcCodes.METHOD_NOT_FOUND], если сервер о
     * таком методе не слышал (goose до 1.65), и остальные ошибки транспорта —
     * вызывающий сам решает, отказаться от наблюдения или пропустить такт.
     */
    suspend fun sessionSignals(sessionId: String): SessionSignals {
        val session = sessionInfo(sessionId) ?: return SessionSignals(null, null, null, null, null)
        val meta = session.obj("_meta")
        return SessionSignals(
            messageCount = meta?.longValue("messageCount"),
            activeRunId = meta?.obj("goose")?.str("activeRunId")?.takeIf { it.isNotBlank() },
            updatedAt = session.str("updatedAt"),
            title = session.str("title")?.takeIf { it.isNotBlank() },
            cwd = session.str("cwd")?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * Отметки реплик пользователя из серверной истории
     * (`_goose/unstable/session/export`).
     *
     * Export кладёт в `data` строку с полной записью сессии, и внутри неё
     * `conversation` — массив записей `{id, role, created, content, metadata}`,
     * где `created` те же unix-секунды, которыми сервер режет историю.
     *
     * Служебные user-записи отбрасываем: goose пишет `<turn-context>…` с
     * `metadata.userVisible = false`, и их в ленте нет. Порядок оставшихся ровно
     * такой, какой пользователь видит, поэтому k-я отметка соответствует k-му
     * сообщению пользователя в транскрипте приложения.
     *
     * Пустой список — сервер метода не знает или история не читается: правка
     * тогда уходит как новое сообщение, и мы честно об этом говорим.
     */
    suspend fun userMessageMarks(sessionId: String): List<UserMark> {
        val result = call(
            "_goose/unstable/session/export",
            buildJsonObject { put("sessionId", sessionId) },
            timeoutMs = defaultTimeoutMs,
        ) as? JsonObject ?: return emptyList()
        val raw = result.str("data") ?: return emptyList()
        val conversation = runCatching { AcpJson.parseToJsonElement(raw) as? JsonObject }
            .getOrNull()?.arr("conversation") ?: return emptyList()
        return conversation.filterIsInstance<JsonObject>().mapNotNull { entry ->
            if (entry.str("role") != "user") return@mapNotNull null
            if (entry.obj("metadata")?.boolValue("userVisible") == false) return@mapNotNull null
            val text = (entry.arr("content") ?: JsonArray(emptyList()))
                .filterIsInstance<JsonObject>()
                .firstOrNull { it.str("type") == "text" }
                ?.str("text") ?: return@mapNotNull null
            UserMark(createdAt = entry.longValue("created") ?: return@mapNotNull null, text = text)
        }
    }

    /**
     * Забыть серверную историю начиная с `fromUnixSeconds`
     * (`_goose/unstable/session/conversation/truncate`).
     *
     * Это опора правки сообщения: без отката агент отвечал бы, помня то, что
     * пользователь уже убрал из чата.
     *
     * `truncateFrom` — не индекс и не id, а unix-секунды: замерено на goose
     * 1.65.0 на трёх ходах с метками 1798762166 / 1798762204 / 1798762215 —
     * после `truncate(1798762215)` из девяти записей истории осталось шесть, то
     * есть удаляются записи с `created >= truncateFrom`, а первые два хода
     * остаются на месте.
     *
     * Шаг — секунда, и это поле сервера, а не наша экономия: если ответ агента
     * уложился в ту же секунду, что и правый вопрос, он уйдёт вместе с ним.
     * Отсюда порядок вызова: сначала [userMessageMarks] и сверка текста, и только
     * потом truncate.
     */
    suspend fun truncateConversation(sessionId: String, fromUnixSeconds: Long) {
        call(
            "_goose/unstable/session/conversation/truncate",
            buildJsonObject {
                put("sessionId", sessionId)
                put("truncateFrom", fromUnixSeconds)
            },
            timeoutMs = defaultTimeoutMs,
        )
    }

    suspend fun deleteSession(sessionId: String) {
        call(
            "session/delete",
            buildJsonObject { put("sessionId", sessionId) },
            timeoutMs = defaultTimeoutMs,
        )
    }

    suspend fun closeSession(sessionId: String) {
        notify("session/close", buildJsonObject { put("sessionId", sessionId) })
    }

    /** Остановить ход агента. Все ожидающие разрешения по этой сессии отменяются. */
    suspend fun cancel(sessionId: String) {
        val forSession = waitingPermissions.entries.filter { it.value == sessionId }.map { it.key }
        forSession.forEach { id ->
            waitingPermissions.remove(id)
            sendOutcome(id, null)
        }
        notify("session/cancel", buildJsonObject { put("sessionId", sessionId) })
    }

    /**
     * Основной запрос. Таймаута нет: агент может думать долго, соединение держит
     * WebSocket ping.
     */
    suspend fun prompt(sessionId: String, blocks: List<JsonObject>): PromptOutcome {
        val params = buildJsonObject {
            put("sessionId", sessionId)
            put("prompt", JsonArray(blocks))
        }
        push(AcpEvent.TurnStarted(sessionId))
        _busy.value = _busy.value + sessionId
        try {
            val result = call("session/prompt", params, timeoutMs = null) as? JsonObject
                ?: JsonObject(emptyMap())
            val outcome = PromptOutcome(
                stopReason = StopReason.from(result.str("stopReason")),
                usage = decodeUsage(result.obj("usage")),
            )
            push(AcpEvent.TurnEnded(sessionId, outcome.stopReason, outcome.usage))
            return outcome
        } catch (t: AcpRemoteException) {
            if (RpcCodes.isAuth(t.code)) {
                _link.value = _link.value.copy(needsAuth = true)
            }
            push(AcpEvent.TurnFailed(sessionId, t.displayMessage(), t.code))
            return PromptOutcome(StopReason.REFUSAL, null)
        } catch (t: Throwable) {
            push(AcpEvent.TurnFailed(sessionId, t.displayMessage(), -1))
            throw t
        } finally {
            _busy.value = _busy.value - sessionId
        }
    }

    suspend fun setMode(sessionId: String, modeId: String) {
        call(
            "session/set_mode",
            buildJsonObject {
                put("sessionId", sessionId)
                put("modeId", modeId)
            },
            timeoutMs = defaultTimeoutMs,
        )
    }

    /**
     * Выбрать значение select-настройки (там живёт модель у goose).
     *
     * Форма `value` подтверждена живым goose 1.64.0: это ПЛОСКИЙ скаляр. Вложенный
     * объект `{"value":"…"}` сервер отвергает на десериализации:
     * `-32602 … data did not match any variant of untagged enum SessionConfigOptionValue`.
     *
     * Ответ содержит полный свежий список `configOptions` (смена provider каскадно
     * меняет список моделей), поэтому его возвращаем, а не игнорируем.
     */
    suspend fun setConfigOption(sessionId: String, configId: String, value: String): List<ConfigOption> =
        applyConfigResult(
            call(
                "session/set_config_option",
                buildJsonObject {
                    put("sessionId", sessionId)
                    put("configId", configId)
                    put("value", value)
                },
                timeoutMs = defaultTimeoutMs,
            ),
        )

    /** Тот же метод, но для boolean-настроек (тоже плоский скаляр). */
    suspend fun setConfigBool(sessionId: String, configId: String, value: Boolean): List<ConfigOption> =
        applyConfigResult(
            call(
                "session/set_config_option",
                buildJsonObject {
                    put("sessionId", sessionId)
                    put("configId", configId)
                    put("value", value)
                },
                timeoutMs = defaultTimeoutMs,
            ),
        )

    /** configOptions из ответа на set_config_option; пустой список — если сервер их не вернул. */
    private fun applyConfigResult(result: JsonElement): List<ConfigOption> =
        (result as? JsonObject)?.objects("configOptions")?.mapNotNull { ConfigOption.from(it) }.orEmpty()

    /** Запрос в обвязке «на будущее»: нестандартные методы клиентом не используются. */
    suspend fun rawRequest(method: String, params: JsonObject?, timeoutMs: Long? = defaultTimeoutMs): JsonElement =
        call(method, params, timeoutMs)

    private fun snapshotOf(sessionId: String, result: JsonObject): SessionSnapshot {
        val modes = result.obj("modes")?.let { state ->
            ModesInfo(
                currentModeId = state.str("currentModeId") ?: "",
                availableModes = state.objects("availableModes").mapNotNull { mode ->
                    val id = mode.str("id") ?: return@mapNotNull null
                    SessionMode(id, mode.str("name") ?: id, mode.str("description"))
                },
            )
        }
        val options = result.objects("configOptions").mapNotNull { ConfigOption.from(it) }
        return SessionSnapshot(sessionId = sessionId, modes = modes, configOptions = options)
    }

    private fun decodeUsage(obj: JsonObject?): Usage? {
        if (obj == null) return null
        val used = obj.longValue("totalTokens") ?: obj.longValue("used") ?: 0
        return Usage(
            used = used,
            size = obj.longValue("size"),
            costAmount = obj.obj("cost")?.dblValue("amount"),
            costCurrency = obj.obj("cost")?.str("currency"),
        )
    }

    companion object {
        /** Помощник для сборки prompt-блоков из текста пользователя. */
        fun blocksOf(text: String): List<JsonObject> = listOf(textBlock(text))

        /**
         * Текст плюс картинки одним ходом.
         *
         * Порядок блоков зафиксирован: сначала текст, потом вложения — так
         * сервер видит подпись пользователя до двоичного содержимого, и
         * история прокручивается в том же порядке, в каком её читает человек.
         * Пустой текст не отправляем отдельным блоком: блок с `""` — мусор в
         * истории, а ход с одними картинками легален.
         */
        fun blocksOf(text: String, images: List<PromptImage>): List<JsonObject> {
            val blocks = mutableListOf<JsonObject>()
            if (text.isNotBlank()) blocks += textBlock(text)
            images.forEach { blocks += imageBlock(it) }
            return blocks
        }
    }
}
