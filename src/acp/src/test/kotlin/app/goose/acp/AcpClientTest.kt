package app.goose.acp

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Тесты клиента против фейкового goose-агента поверх настоящего WebSocket
 * (MockWebServer). Проверяем договор: форму запросов, точную форму ответов и
 * то, что клиент не падает на чужих и неизвестных кадрах.
 *
 * Виртуальное время `runTest` здесь сознательно не используется: транспорт —
 * реальный I/O на нитях OkHttp, виртуальные таймеры только мешают. Ждём
 * поллингом с дедлайном [TIMEOUT_MS].
 */
class AcpClientTest {

    /* ------------------------------------------------------------------ *
     * Рукопожатие
     * ------------------------------------------------------------------ */

    @Test
    fun `initialize handshake fills link and reports agent info`() = fixture { agent ->
        awaitReady()

        val connected = awaitEvent<AcpEvent.Connected>()
        assertEquals(1L, connected.protocolVersion)
        assertEquals("goose", connected.agentInfo?.name)
        assertEquals("1.64.0", connected.agentInfo?.version)
        assertEquals("Goose v1.64.0", connected.agentInfo?.label())

        val caps = connected.capabilities
        assertTrue(caps.loadSession, "goose умеет session/load")
        assertTrue(caps.canList)
        assertTrue(caps.canDelete)
        assertTrue(caps.canClose)
        assertTrue(caps.image)
        assertTrue(caps.embeddedContext)

        assertEquals(listOf("goose-provider"), connected.authMethods.map { it.id })
        assertEquals("Configure Provider", connected.authMethods.first().name)

        // Наш запрос: protocolVersion обязан быть ЧИСЛОМ 1, возможности — выключены.
        val init = agent.paramsOf("initialize")
        assertEquals(1, init.intValue("protocolVersion"))
        val clientCaps = assertNotNull(init.obj("clientCapabilities"))
        val fs = assertNotNull(clientCaps.obj("fs"))
        assertEquals(false, fs.boolValue("readTextFile"))
        assertEquals(false, fs.boolValue("writeTextFile"))
        assertEquals(false, clientCaps.boolValue("terminal"))
        assertEquals("goose-mobile", assertNotNull(init.obj("clientInfo")).str("name"))

        assertTrue(client.link.value.ready)
        assertEquals(LinkState.OPEN, client.link.value.state)
        assertFalse(client.link.value.needsAuth)
    }

    /* ------------------------------------------------------------------ *
     * Сессии
     * ------------------------------------------------------------------ */

    @Test
    fun `new session parses modes and expands grouped config options`() = fixture { agent ->
        awaitReady()
        val snapshot = blocking { client.newSession("/srv/project") }

        assertEquals("sess-1", snapshot.sessionId)
        assertEquals("auto", snapshot.modes?.currentModeId)
        assertEquals(listOf("auto", "chat"), snapshot.modes?.availableModes?.map { it.id })

        val model = assertNotNull(snapshot.configOptions.firstOrNull { it.isModelish })
        assertEquals("model", model.category)
        assertEquals("claude-sonnet-4-5", model.currentValue)
        // goose отдаёт options группами — клиент разворачивает их в плоский список.
        assertEquals(listOf("claude-sonnet-4-5", "claude-haiku-4-5"), model.options.map { it.id })
        assertEquals(listOf("Sonnet 4.5", "Haiku 4.5"), model.options.map { it.name })

        val created = agent.paramsOf("session/new")
        assertEquals("/srv/project", created.str("cwd"))
        assertNotNull(created["mcpServers"], "ACP требует поле mcpServers даже пустым")
    }

    @Test
    fun `list sessions returns parsed rows`() = fixture {
        awaitReady()
        val page = blocking { client.listSessions() }

        assertEquals(1, page.sessions.size)
        val row = page.sessions.first()
        assertEquals("sess-1", row.sessionId)
        assertEquals("/srv/project", row.cwd)
        assertEquals("Тестовая сессия", row.title)
        assertEquals("2026-12-21T10:00:00Z", row.updatedAt)
        assertNull(page.nextCursor)
    }

    @Test
    fun `delete session sends id and survives empty result`() = fixture { agent ->
        awaitReady()
        blocking { client.deleteSession("sess-1") }
        assertEquals("sess-1", agent.paramsOf("session/delete").str("sessionId"))
    }

    @Test
    fun `load session brackets history with replay events and survives unknown update`() = fixture {
        awaitReady()
        val snapshot = blocking { client.loadSession("sess-1", "/srv/project") }
        assertEquals("sess-1", snapshot.sessionId)

        assertTrue(events.any { it is AcpEvent.ReplayStarted && it.sessionId == "sess-1" })
        assertTrue(events.any { it is AcpEvent.ReplayFinished && it.sessionId == "sess-1" })

        val updates = events.filterIsInstance<AcpEvent.SessionUpdate>().map { it.update }
        assertEquals(
            "вопрос из истории",
            assertNotNull(updates.firstOrNull { it is Update.UserText } as Update.UserText?).text,
        )
        assertEquals(
            "ответ из истории",
            assertNotNull(updates.firstOrNull { it is Update.AgentText } as Update.AgentText?).text,
        )

        // Вариант из будущей версии протокола не должен ронять соединение.
        assertEquals(
            listOf("unknown_from_the_future"),
            updates.filterIsInstance<Update.Skipped>().map { it.kind },
        )
        assertTrue(client.link.value.ready, "после неизвестного апдейта связь жива")

        // Рамки реплея обязывают UI очистить транскрипт до повтора истории.
        val started = events.indexOfFirst { it is AcpEvent.ReplayStarted }
        val firstChunk = events.indexOfFirst {
            it is AcpEvent.SessionUpdate && it.update is Update.UserText
        }
        assertTrue(started in 0..<firstChunk, "ReplayStarted обязан идти раньше чанков истории")
    }

    @Test
    fun `load that fails closes the replay as aborted`() = fixture { agent ->
        awaitReady()
        agent.loadFailure = RpcCodes.INTERNAL_ERROR to "история не читается"

        assertThrows(AcpRemoteException::class.java) {
            runBlocking { client.loadSession("sess-1", "/srv/project") }
        }

        // Рамка реплея обязана закрыться и на ошибке, иначе клиент останется на
        // черновике. Флаг `aborted` — единственный способ для UI отличить
        // оборванный проигрыш от удачного: показывать его нельзя.
        val finished = events.filterIsInstance<AcpEvent.ReplayFinished>()
        assertEquals(1, finished.size, "реплей закрывается ровно один раз")
        assertTrue(assertNotNull(finished.firstOrNull()).aborted, "проигрыш обязан помечаться оборванным")
        assertFalse(
            events.any { it is AcpEvent.SessionUpdate },
            "при отказе загрузки чанков истории быть не должно",
        )
        assertTrue(client.link.value.ready, "отказ загрузки истории не рвёт соединение")
    }

    /* ------------------------------------------------------------------ *
     * Признаки жизни сессии — единственный способ увидеть чужой ход
     * ------------------------------------------------------------------ */

    @Test
    fun `session signals expose record count and a foreign run`() = fixture { agent ->
        awaitReady()
        agent.messageCount = 9L
        agent.activeRunId = "run_7c1"

        val signals = assertNotNull(blocking { client.sessionSignals("sess-1") })
        assertEquals(9L, signals.messageCount)
        assertEquals("run_7c1", signals.activeRunId)
        assertEquals("/srv/project", signals.cwd)
        assertEquals("Тестовая сессия", signals.title)
        assertEquals("2026-12-21T10:00:00Z", signals.updatedAt)
        assertEquals("sess-1", agent.paramsOf("_goose/unstable/session/info").str("sessionId"))
    }

    @Test
    fun `empty active run is not a run`() = fixture { agent ->
        awaitReady()
        agent.messageCount = 3L
        agent.activeRunId = ""

        val signals = assertNotNull(blocking { client.sessionSignals("sess-1") })
        assertEquals(3L, signals.messageCount)
        assertNull(signals.activeRunId, "пустой activeRunId — это не идущий ход")
    }

    @Test
    fun `a server without session info says so and the client survives`() = fixture { agent ->
        awaitReady()
        agent.infoUnsupported = true

        // `_goose/unstable/session/info` goose не объявляет в capabilities, поэтому
        // про него судят только по ответу. Ошибку отдаём наружу: наблюдателю важно
        // именно это — на старом сервере опрос прекращается, а не повторяется.
        val error = assertThrows(AcpRemoteException::class.java) {
            runBlocking { client.sessionSignals("sess-1") }
        }
        assertEquals(RpcCodes.METHOD_NOT_FOUND, error.code)
        assertNull(blocking { client.sessionWorkingDir("sess-1") }, "проба директории не бросает")
        assertTrue(client.link.value.ready, "method not found не должен рвать связь")
    }

    @Test
    fun `list sessions hands the cursor back to the caller`() = fixture { agent ->
        awaitReady()
        agent.listNextCursor = "page-2"
        agent.listTail = listOf(
            buildJsonObject {
                put("sessionId", "sess-2")
                put("cwd", "/srv/other")
                put("title", "Второй чат")
                put("updatedAt", "2026-12-21T09:00:00Z")
            },
        )

        val first = blocking { client.listSessions() }
        assertEquals(listOf("sess-1"), first.sessions.map { it.sessionId })
        assertEquals("page-2", first.nextCursor)

        val second = blocking { client.listSessions(cursor = "page-2") }
        assertEquals(listOf("sess-2"), second.sessions.map { it.sessionId })
        assertNull(second.nextCursor, "последняя страница курсора не несёт")

        assertEquals(
            listOf(null, "page-2"),
            agent.calls("session/list").map { it.obj("params")?.str("cursor") },
            "клиент обязан дослать курсор обратно",
        )
    }

    /* ------------------------------------------------------------------ *
     * Ход агента
     * ------------------------------------------------------------------ */

    @Test
    fun `prompt streams chunks merges tool and round-trips permission`() = fixture { agent ->
        awaitReady()
        val snapshot = blocking { client.newSession("/srv/project") }

        // Разрешение агент просит внутри хода, поэтому prompt запускаем фоном.
        val turn = launchTurn { client.prompt(snapshot.sessionId, AcpClient.blocksOf("сделай")) }

        val needed = awaitEvent<AcpEvent.PermissionNeeded>().request
        assertEquals("sess-1", needed.sessionId)
        assertEquals("read file README.md", needed.title)
        assertEquals("t-1", needed.toolCall?.id)
        assertEquals(ToolKind.READ, needed.toolCall?.kind)
        assertEquals(3, needed.options.size)
        assertEquals("allow_once", needed.option(PermissionKind.ALLOW_ONCE)?.id)
        assertEquals("reject_once", needed.option(PermissionKind.REJECT_ONCE)?.id)
        assertTrue(assertNotNull(needed.option(PermissionKind.ALLOW_ALWAYS)).kind.isAllow)

        // Пока ждём ответа — сессия занята, UI по этому рисует «стоп».
        assertTrue(client.busy.value.contains("sess-1"))

        client.answerPermission(needed.requestId, assertNotNull(needed.option(PermissionKind.ALLOW_ONCE)).id)

        val outcome = turn.awaitValue()
        assertEquals(StopReason.END_TURN, outcome.stopReason)
        assertEquals(1200L, assertNotNull(outcome.usage).used)
        assertNull(outcome.usage?.size, "в ответе prompt размера контекста нет")

        // Точная форма ответа, которую ждёт агент: outcome — internally tagged.
        val answer = assertNotNull(agent.permissionAnswers)
        assertEquals("2.0", answer.str("jsonrpc"))
        val outcomeObj = assertNotNull(answer.obj("result")?.obj("outcome"))
        assertEquals("selected", outcomeObj.str("outcome"))
        assertEquals("allow_once", outcomeObj.str("optionId"))

        // Порядок ленты: два чанка, затем догнанный tool_call_update и «готово».
        assertEquals(
            listOf("Прив", "ет", "готово"),
            events.filterIsInstance<AcpEvent.SessionUpdate>()
                .mapNotNull { (it.update as? Update.AgentText)?.text },
        )

        val tools = events.filterIsInstance<AcpEvent.SessionUpdate>()
            .mapNotNull { (it.update as? Update.Tool)?.tool }
            .filter { it.id == "t-1" }
        assertEquals(2, tools.size)
        assertEquals(ToolStatus.PENDING, tools.first().status)
        assertEquals(ToolStatus.COMPLETED, tools.last().status)

        val usage = assertNotNull(
            events.filterIsInstance<AcpEvent.SessionUpdate>()
                .mapNotNull { (it.update as? Update.TokenUsage)?.usage }
                .lastOrNull(),
        )
        assertEquals(1200L, usage.used)
        assertEquals(200_000L, usage.size)
        assertEquals(0, usage.percent(), "0.6% округляется вниз — прогресс-бар не должен прыгать")

        assertFalse(client.busy.value.contains("sess-1"), "после хода сессия не занята")
        assertEquals(StopReason.END_TURN, awaitEvent<AcpEvent.TurnEnded>().reason)
    }

    @Test
    fun `prompt refusal is reported not thrown`() = fixture {
        awaitReady()
        startFailingTurn(RpcCodes.AUTH_REQUIRED, "Провайдер не настроен")

        val failed = awaitEvent<AcpEvent.TurnFailed>()
        assertEquals("sess-1", failed.sessionId)
        assertEquals(RpcCodes.AUTH_REQUIRED, failed.code)
        assertTrue(
            failed.message.contains("Провайдер не настроен"),
            "текст должен быть человекочитаемым: ${failed.message}",
        )
        assertTrue(client.link.value.needsAuth, "ошибка авторизации подсвечивает настройку сервера")
        assertFalse(client.busy.value.contains("sess-1"))
        // prompt обязан вернуться, а не бросить: UI ждёт итог, а не исключение.
        assertTrue(turnDone())
    }

    @Test
    fun `prompt resource not found keeps needsAuth off`() = fixture {
        awaitReady()
        startFailingTurn(RpcCodes.RESOURCE_NOT_FOUND, "Сессии больше нет")

        assertEquals(RpcCodes.RESOURCE_NOT_FOUND, awaitEvent<AcpEvent.TurnFailed>().code)
        assertFalse(client.link.value.needsAuth)
    }

    @Test
    fun `cancel during pending permission answers cancelled and notifies agent`() = fixture { agent ->
        awaitReady()
        blocking { client.newSession("/srv/project") }
        val turn = launchTurn { client.prompt("sess-1", AcpClient.blocksOf("сделай")) }

        awaitEvent<AcpEvent.PermissionNeeded>()
        blocking { client.cancel("sess-1") }

        awaitTrue("отмена не сняла висящее разрешение") { agent.permissionAnswers != null }
        val answer = assertNotNull(agent.permissionAnswers)
        val outcomeObj = assertNotNull(answer.obj("result")?.obj("outcome"))
        assertEquals("cancelled", outcomeObj.str("outcome"))
        assertNull(outcomeObj.str("optionId"))

        awaitTrue("агент не получил session/cancel") { agent.request("session/cancel") != null }
        assertEquals("sess-1", agent.paramsOf("session/cancel").str("sessionId"))

        turn.cancel()
        assertFalse(client.busy.value.contains("sess-1"))
    }

    @Test
    fun `dropped connection fails the running turn`() = fixture { agent ->
        awaitReady()
        blocking { client.newSession("/srv/project") }
        val turn = launchTurn { client.prompt("sess-1", AcpClient.blocksOf("сделай")) }

        awaitEvent<AcpEvent.PermissionNeeded>()
        agent.dropConnection()

        awaitEvent<AcpEvent.Disconnected>()
        val failed = awaitEvent<AcpEvent.TurnFailed>()
        assertEquals("sess-1", failed.sessionId)
        assertTrue(failed.message.contains("Связь потеряна"), failed.message)
        assertFalse(client.busy.value.contains("sess-1"))
        assertFalse(client.link.value.ready)
        turn.cancel()
    }

    /* ------------------------------------------------------------------ *
     * Настройки сессии
     * ------------------------------------------------------------------ */

    @Test
    fun `set mode and config option send the shapes goose expects`() = fixture { agent ->
        awaitReady()
        blocking { client.newSession("/srv/project") }
        blocking { client.setMode("sess-1", "chat") }
        val fresh = blocking { client.setConfigOption("sess-1", "model", "claude-haiku-4-5") }
        val freshBool = blocking { client.setConfigBool("sess-1", "thinking", true) }

        val mode = agent.paramsOf("session/set_mode")
        assertEquals("sess-1", mode.str("sessionId"))
        assertEquals("chat", mode.str("modeId"))

        val select = assertNotNull(
            agent.calls("session/set_config_option")
                .map { assertNotNull(it.obj("params")) }
                .firstOrNull { it.str("configId") == "model" },
        )
        // goose 1.64.0 ждёт в `value` ПЛОСКИЙ скаляр. Вложенный вид {"value":"…"}
        // сервер отвергает до обработки: -32602 «data did not match any variant of
        // untagged enum SessionConfigOptionValue». Фейк воспроизводит этот отказ,
        // поэтому возврат выше — уже доказательство верной формы; здесь фиксируем
        // её явно, чтобы текст падения говорил про тело запроса, а не про таймаут.
        assertEquals("claude-haiku-4-5", select.str("value"))
        assertTrue(select["value"] !is JsonObject, "value обязан быть скаляром, а не объектом")

        val bool = assertNotNull(
            agent.calls("session/set_config_option")
                .map { assertNotNull(it.obj("params")) }
                .firstOrNull { it.str("configId") == "thinking" },
        )
        assertEquals(true, bool.boolValue("value"))

        // Ответ сервера несёт полный свежий список настроек — клиент обязан его
        // отдать вызывающему, иначе UI остаётся со старыми моделями после смены
        // провайдера (смена provider каскадно перечисляет модели).
        assertEquals("claude-haiku-4-5", fresh.first { it.id == "model" }.currentValue)
        assertEquals(3, fresh.size)
        assertEquals("true", freshBool.first { it.id == "thinking" }.currentValue)
    }

    @Test
    fun `nested config value is rejected by the server and the error surfaces`() = fixture { agent ->
        awaitReady()
        blocking { client.newSession("/srv/project") }

        // Так выглядел запрос до правки: значение вложенным объектом. Держим этот
        // случай как описание протокола — клиент обязан пробросить -32602 наружу,
        // а не делать вид, что настройка применилась.
        val error = assertThrows(AcpRemoteException::class.java) {
            runBlocking {
                client.rawRequest(
                    "session/set_config_option",
                    buildJsonObject {
                        put("sessionId", "sess-1")
                        put("configId", "model")
                        put("value", buildJsonObject { put("value", "claude-haiku-4-5") })
                    },
                )
            }
        }
        assertTrue(
            error.displayMessage().contains("untagged enum SessionConfigOptionValue"),
            "в тексте ошибки ожидался ответ goose про untagged enum, получено: ${error.displayMessage()}",
        )
        assertEquals(RpcCodes.INVALID_PARAMS, error.code)
        assertEquals(
            "deserialization",
            assertNotNull(error.data as? JsonObject).str("phase"),
            "goose отвечает про фазу deserialization — по ней и опознаём отказ",
        )

        // И напротив: плоская форма проходит тем же путём и возвращает свежие настройки.
        val ok = blocking { client.setConfigOption("sess-1", "model", "claude-haiku-4-5") }
        assertEquals("claude-haiku-4-5", ok.first { it.id == "model" }.currentValue)
        assertEquals(
            2,
            agent.calls("session/set_config_option").size,
            "обе проверки должны дойти до сервера",
        )
    }

    @Test
    fun `unanswered request times out and sends cancel request`() = fixture(timeoutMs = 700) { agent ->
        awaitReady()
        agent.silentMethods += "session/set_mode"

        val error = assertThrows(AcpLocalException::class.java) {
            runBlocking { client.setMode("sess-1", "chat") }
        }
        assertTrue(error.message!!.contains("не ответил"), error.message ?: "нет текста ошибки")

        val cancel = agent.paramsOf("\$/cancel_request")
        assertNotNull(cancel["requestId"], "в \$/cancel_request обязан быть requestId отменённого запроса")
    }

    @Test
    fun `requests without connection fail fast`() = fixture {
        blocking { transport.shutdown() }

        val error = assertThrows(AcpLocalException::class.java) {
            runBlocking { client.listSessions() }
        }
        assertTrue(error.message!!.contains("Нет соединения"), error.message ?: "нет текста ошибки")
    }

    /* ------------------------------------------------------------------ *
     * Запросы агента к клиенту
     * ------------------------------------------------------------------ */

    @Test
    fun `unknown agent request gets method not found`() = fixture { agent ->
        awaitReady()
        agent.ask("custom/ping_from_agent", "srv-9")

        val error = assertNotNull(awaitRawFailure(agent, "srv-9"))
        assertEquals(RpcCodes.METHOD_NOT_FOUND, error.intValue("code"))
        assertTrue(events.any { it is AcpEvent.Verbose }, "неизвестный запрос должен попасть в отладочный лог")
        assertTrue(client.link.value.ready, "отказ не рвёт соединение")
    }

    @Test
    fun `client refuses to expose its filesystem and terminal`() = fixture { agent ->
        awaitReady()
        agent.ask("fs/read_text_file", "srv-8")
        agent.ask("terminal/create", "srv-7")

        assertEquals(RpcCodes.METHOD_NOT_FOUND, assertNotNull(awaitRawFailure(agent, "srv-8").intValue("code")))
        assertEquals(RpcCodes.METHOD_NOT_FOUND, assertNotNull(awaitRawFailure(agent, "srv-7").intValue("code")))
    }

    @Test
    fun `elicitation is declined so the agent does not hang`() = fixture { agent ->
        awaitReady()
        agent.ask("elicitation/create", "srv-6")

        assertEquals("decline", awaitRawResult(agent, "srv-6").str("action"))
    }

    @Test
    fun `garbage and unknown frames do not break the link`() = fixture { agent ->
        awaitReady()
        agent.sendText("это не json")
        agent.sendText("""{"jsonrpc":"2.0","method":"custom/ping","params":{}}""")
        agent.sendText("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"sess-1"}}""")

        awaitEvent<AcpEvent.Verbose>()
        assertTrue(client.link.value.ready, "мусор в канале не должен ронять соединение")
    }

    /* ------------------------------------------------------------------ *
     * Harness
     * ------------------------------------------------------------------ */

    // Возвращаемый тип — именно Unit, а не T: JUnit Jupiter пропускает (молча,
    // без ошибки в отчёте) @Test-метод, у которого вывелся не-void. С `T` два
    // теста, заканчивающихся assertNotNull(...["key"]), не выполнялись вообще.
    private fun fixture(
        timeoutMs: Long = 30_000,
        body: Harness.(FakeAgent) -> Unit,
    ): Unit = Harness(timeoutMs).use { harness -> harness.body(harness.agent) }

    /** Один прогон: сервер + фейк + транспорт + клиент, подписанные до start(). */
    private class Harness(timeoutMs: Long) : AutoCloseable {
        val server = MockWebServer()
        val agent = FakeAgent()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val transport: WebSocketTransport
        val client: AcpClient
        val events = CopyOnWriteArrayList<AcpEvent>()

        init {
            server.start()
            server.enqueue(MockResponse().withWebSocketUpgrade(agent))
            transport = WebSocketTransport(
                TransportConfig(
                    baseUrl = "http://127.0.0.1:${server.port}",
                    secretKey = "test-secret",
                    autoReconnect = false,
                    pingIntervalMs = 0,
                ),
                scope,
            )
            client = AcpClient(transport, scope, defaultTimeoutMs = timeoutMs)
            // events — SharedFlow без replay: подписка обязана опередить start().
            scope.launch { client.events.collect { events += it } }
            client.start()
        }

        fun awaitReady() {
            awaitTrue("агент не прошёл initialize") { client.link.value.ready }
            awaitEvent<AcpEvent.Connected>()
        }

        /** Ход, который агент обрывает ошибкой. */
        fun startFailingTurn(code: Int, message: String) {
            agent.promptFailure = code to message
            blocking { client.newSession("/srv/project") }
            launchTurn { client.prompt("sess-1", AcpClient.blocksOf("сделай")) }
        }

        fun turnDone(): Boolean = events.any { it is AcpEvent.TurnFailed || it is AcpEvent.TurnEnded }

        /** Запуск хода фоном: разрешение приходит внутри хода, ждать придётся не исключение. */
        fun <R> launchTurn(block: suspend AcpClient.() -> R): TurnBox<R> {
            val box = TurnBox(this, block)
            box.job = scope.launch { box.run(client) }
            return box
        }

        fun <T : AcpEvent> awaitEvent(type: Class<T>): T {
            awaitTrue("нет события ${type.simpleName}") { events.any { type.isInstance(it) } }
            return events.first { type.isInstance(it) } as T
        }

        inline fun <reified T : AcpEvent> awaitEvent(): T = awaitEvent(T::class.java)

        fun awaitTrue(what: String, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return
                Thread.sleep(5)
            }
            throw AssertionError("Не дождались: $what. События: ${events.joinToString("; ") { it.toString().take(140) }}")
        }

        fun awaitRawFailure(agent: FakeAgent, id: String): JsonObject {
            awaitTrue("нет ответа с ошибкой на $id. Кадры: ${agent.raw}") { agent.rawFrame(id)?.obj("error") != null }
            return assertNotNull(assertNotNull(agent.rawFrame(id)).obj("error"))
        }

        fun awaitRawResult(agent: FakeAgent, id: String): JsonObject {
            awaitTrue("нет ответа на $id") { agent.rawFrame(id)?.obj("result") != null }
            return assertNotNull(assertNotNull(agent.rawFrame(id)).obj("result"))
        }

        override fun close() {
            runCatching { runBlocking { client.stop() } }
            scope.cancel()
            runCatching { server.close() }
        }
    }

    /** Коробка для фонового хода: значение, ошибка или ничего, если отменили. */
    private class TurnBox<R>(
        private val harness: Harness,
        private val block: suspend AcpClient.() -> R,
    ) {
        @Volatile var job: Job? = null
        @Volatile private var value: Any? = NOT_SET
        @Volatile private var failure: Throwable? = null

        suspend fun run(client: AcpClient) {
            try {
                value = client.block()
            } catch (t: Throwable) {
                failure = t
            }
        }

        fun cancel() {
            job?.cancel()
        }

        @Suppress("UNCHECKED_CAST")
        fun awaitValue(): R {
            harness.awaitTrue("ход агента не завершился") { value !== NOT_SET || failure != null }
            failure?.let { throw AssertionError("ход агента упал с исключением", it) }
            return value as R
        }

        companion object {
            private val NOT_SET = Any()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}

/* ---------------------------------------------------------------------------
 * Помощники только для тестов
 * ------------------------------------------------------------------------ */

/** Все запросы с данным методом (у session/set_config_option их несколько). */
internal fun FakeAgent.calls(method: String): List<JsonObject> =
    raw.mapNotNull { parseFrame(it) }.filter { it.str("method") == method }

/** Params первого запроса с данным методом — там лежит тело обращения ACP. */
internal fun FakeAgent.paramsOf(method: String): JsonObject =
    assertNotNull(
        assertNotNull(request(method), "сервер не получал запрос «$method»").obj("params"),
        "в запросе «$method» нет params",
    )

/** Кадр-ответ с указанным id. */
internal fun FakeAgent.rawFrame(id: String): JsonObject? =
    raw.mapNotNull { parseFrame(it) }.firstOrNull { frameId(it) == id }

/** id кадра как текст: и «1», и «srv-9» — без различения числа и строки. */
internal fun frameId(frame: JsonObject): String? =
    RpcId.from(frame["id"])?.content

private fun parseFrame(text: String): JsonObject? =
    runCatching { FakeAgent.JSON.parseToJsonElement(text) as? JsonObject }.getOrNull()

private fun <T> blocking(action: suspend () -> T): T = runBlocking { action() }
