package app.goose.acp

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * Проверка против настоящего `goose serve` — единственный способ убедиться, что
 * клиент говорит на том же диалекте, что и сервер, а не на том, который нам
 * кажется.
 *
 * Тест выключен по умолчанию, потому что требует поднятого сервера:
 *
 * ```
 * env -u GOOSE_SERVER__SECRET_KEY goose serve \
 *     --host 127.0.0.1 --port 3184 --dangerously-unauthenticated
 * GOOSE_LIVE=1 gradle :acp:test --tests 'app.goose.acp.LiveGooseTest'
 * ```
 *
 * Внимание про 401: `goose serve` требует токен не по флагу, а по наличию
 * `GOOSE_SERVER__SECRET_KEY` в окружении (crates/goose-cli: `require_token =
 * env_secret.is_some()`). Если переменная экспортирована, сервер принимает только
 * верный `X-Secret-Key` даже с `--dangerously-unauthenticated` — тогда ключ надо
 * передать в `GOOSE_LIVE_KEY`, а не обижаться на клиента.
 *
 * Переменные: `GOOSE_LIVE_URL` (по умолчанию http://127.0.0.1:3184),
 * `GOOSE_LIVE_KEY` (X-Secret-Key, если сервер с GOOSE_SERVER__SECRET_KEY),
 * `GOOSE_LIVE_CWD` (рабочая каталог сессии, по умолчанию /tmp).
 */
@EnabledIfEnvironmentVariable(named = "GOOSE_LIVE", matches = "1")
class LiveGooseTest {

    @Test
    fun `live server completes the acp handshake`() = live {
        val connected = awaitEvent<AcpEvent.Connected>()
        assertEquals(1L, connected.protocolVersion, "goose обязан отвечать protocolVersion 1 числом")
        assertEquals("goose", assertNotNull(connected.agentInfo).name)
        assertNotNull(connected.agentInfo?.version)
        assertTrue(connected.capabilities.loadSession, "goose умеет загружать историю")
        assertTrue(client.link.value.ready)
        println("агент: ${connected.agentInfo?.label()}, возможности: ${connected.capabilities}")
        println("методы авторизации: ${connected.authMethods.map { it.id }}")
    }

    @Test
    fun `live server creates lists and deletes a session`() = live {
        val created = blocking { client.newSession(cwd) }
        assertTrue(created.sessionId.isNotBlank(), "сервер обязан вернуть sessionId")
        println("сессия ${created.sessionId}, режимы: ${created.modes?.availableModes?.map { it.id }}, настроек: ${created.configOptions.size}")
        created.configOptions.forEach { option ->
            println("  настройка ${option.id} (${option.type}) = ${option.currentValue}: ${option.options.map { it.id }.take(5)}")
        }

        val page = blocking { client.listSessions() }
        println("сессий у сервера: ${page.sessions.size}, курсор: ${page.nextCursor != null}")
        assertTrue(page.sessions.isNotEmpty(), "на сервере есть сессии, пустой ответ — сломанный парсинг")
        assertTrue(page.sessions.all { it.sessionId.isNotBlank() }, "у каждой записи обязан быть sessionId")

        // goose отдаёт в session/list только сессии, в которых уже есть сообщения
        // (SessionListFilters.only_sessions_with_messages = true, server/list_sessions.rs).
        // Поэтому пустую свежесозданную сессию там искать нельзя — иначе тест
        // «падает» на исправном сервере. Появление после первого хода проверяем в
        // тесте с prompt.
        assertTrue(
            page.sessions.none { it.sessionId == created.sessionId },
            "сессия без сообщений не должна попадать в session/list — проверь, не изменился ли фильтр на сервере",
        )

        blocking { client.deleteSession(created.sessionId) }
    }

    @Test
    fun `live prompt ends or fails with a readable reason`() = live {
        val created = blocking { client.newSession(cwd) }

        // Провайдера на сервере может не быть — проверяем не «успех», а то, что
        // ход заканчивается и человек видит внятную причину.
        val outcome = runCatching { blocking { client.prompt(created.sessionId, AcpClient.blocksOf("Скажи одно слово")) } }
        println("итог хода: ${outcome.getOrNull()?.stopReason} / ${outcome.exceptionOrNull()?.displayMessage()}")

        val failed = events.filterIsInstance<AcpEvent.TurnFailed>().lastOrNull()
        if (failed != null) {
            assertTrue(failed.message.isNotBlank(), "ошибка обязана быть человекочитаемой")
            println("сообщение об ошибке: ${failed.message.replace('\n', ' ')}")
        } else {
            val ended = awaitEvent<AcpEvent.TurnEnded>()
            assertEquals(created.sessionId, ended.sessionId)
            val text = events.filterIsInstance<AcpEvent.SessionUpdate>()
                .mapNotNull { (it.update as? Update.AgentText)?.text }
                .joinToString("")
            println("ответ агента: ${text.take(120)}")

            // Сессия с сообщениями обязана стать видимой в session/list — по этому
            // же признаку приложение определяет, что показывать в списке.
            val listed = blocking { client.listSessions() }
            val info = assertNotNull(
                listed.sessions.firstOrNull { it.sessionId == created.sessionId },
                "после хода сессия ${created.sessionId} обязана появиться в session/list",
            )
            println("в списке: ${info.sessionId} · ${info.title} · ${info.updatedAt}")

            // session/load: история обязана прийти теми же chunk'ами, что и в живом ходе.
            val loaded = blocking { client.loadSession(created.sessionId, cwd) }
            assertEquals(created.sessionId, loaded.sessionId, "session/load обязан вернуть ту же сессию")
            val replayed = events.filterIsInstance<AcpEvent.SessionUpdate>()
                .filter { it.update is Update.UserText || it.update is Update.AgentText }
            assertTrue(
                replayed.size >= 2,
                "session/load обязан воспроизвести историю (пользователь + ответ), получено ${replayed.size}",
            )
        }
        assertTrue(client.busy.value.isEmpty(), "после окончания хода сессия не должна оставаться занятой")
    }

    /**
     * Картинка в ходе: проверяет форму image-блока на живом сервере.
     *
     * Юнит-тест фиксирует, какой JSON мы собираем, но не то, что goose его
     * принимает. Здесь же ход обязан дойти до конца: либо ответ агента, либо
     * внятный отказ провайдера (например, «модель без зрения») — и то и другое
     * значит, что блок разобран. Molting в тихую ошибку нас не устроит.
     */
    @Test
    fun `live server accepts an image block in prompt`() = live {
        val connected = awaitEvent<AcpEvent.Connected>()
        assertTrue(
            connected.capabilities.image,
            "сервер не объявил promptCapabilities.image — отправлять картинку некуда, проверь релиз goose",
        )

        val created = blocking { client.newSession(cwd) }
        val blocks = AcpClient.blocksOf(
            "Одним словом: какого цвета этот квадрат?",
            listOf(PromptImage(RED_SQUARE_PNG, "image/png")),
        )
        val outcome = runCatching { blocking { client.prompt(created.sessionId, blocks) } }
        println(
            "итог хода с картинкой: ${outcome.getOrNull()?.stopReason}" +
                " / ${outcome.exceptionOrNull()?.displayMessage()}",
        )
        outcome.exceptionOrNull()?.let { error ->
            val message = error.displayMessage()
            assertTrue(message.isNotBlank(), "отказ обязан быть человекочитаемым, а не пустым")
            println("причина отказа: ${message.replace('\n', ' ')}")
        }
        outcome.getOrNull()?.let {
            val text = events.filterIsInstance<AcpEvent.SessionUpdate>()
                .mapNotNull { update -> (update.update as? Update.AgentText)?.text }
                .joinToString("")
            println("увидел на картинке: ${text.take(120)}")
            assertTrue(text.isNotBlank(), "ход с картинкой закончился успехом, но ответа нет")
        }
        assertTrue(client.busy.value.isEmpty(), "после хода сессия не должна оставаться занятой")
        blocking { runCatching { client.deleteSession(created.sessionId) } }
    }

    /**
     * Выбор модели на живом сервере — то, что юнит-тест против фейка доказать
     * не может: фейк мы пишем сами, а `session/set_config_option` разбирает
     * настоящий goose.
     *
     * Проверены на goose 1.64.0: значение обязано быть плоским скаляром,
     * вложенный вид `{"value":"…"}` сервер отвергает до обработки
     * (-32602, «data did not match any variant of untagged enum
     * SessionConfigOptionValue»). Тот же ответ сверяем здесь — если goose его
     * изменит, тест не упадёт, но напечатает, что форму можно ослабить.
     */
    @Test
    fun `live server accepts a flat config option value`() = live {
        val created = blocking { client.newSession(cwd) }
        val model = created.configOptions.firstOrNull { it.isModelish && it.type == "select" }
        if (model == null) {
            println("сервер не предложил выбор модели — проверять нечего: ${created.configOptions.map { it.id }}")
            blocking { runCatching { client.deleteSession(created.sessionId) } }
            return@live
        }
        println("модель: текущая=${model.currentValue} вариантов=${model.options.size}")
        val choice = model.options.firstOrNull { it.id != model.currentValue } ?: model.options.first()
        val previous = model.currentValue

        val fresh = blocking { client.setConfigOption(created.sessionId, model.id, choice.id) }
        val applied = assertNotNull(fresh.firstOrNull { it.id == model.id })
        assertEquals(choice.id, applied.currentValue, "сервер обязан вернуть выбранное значение модели")
        assertTrue(fresh.isNotEmpty(), "ответ обязан содержать свежий список настроек")
        println("применено: ${applied.currentValue}, настроек в ответе: ${fresh.map { it.id }}")

        // Вложенный вид, на котором держался прежний клиент: ожидаем -32602.
        val nested = runCatching {
            blocking {
                client.rawRequest(
                    "session/set_config_option",
                    buildJsonObject {
                        put("sessionId", created.sessionId)
                        put("configId", model.id)
                        put("value", buildJsonObject { put("value", choice.id) })
                    },
                )
            }
        }.exceptionOrNull()
        when {
            nested == null ->
                println("внимание: живой goose ПРИНЯЛ вложенный value — форму можно ослабить")
            else -> println("вложенный value отвергнут, как и ожидалось: ${nested.displayMessage().replace('\n', ' ')}")
        }

        // Настройки goose могут быть общими для сервера — возвращаем как было.
        if (previous != null && previous != choice.id) {
            blocking { runCatching { client.setConfigOption(created.sessionId, model.id, previous) } }
        }
        blocking { runCatching { client.deleteSession(created.sessionId) } }
    }

    /**
     * Живой зонд: на сервере с одним подключенным провайдером опция model
     * содержит ровно один вариант, а настоящий выбор живёт в опции provider —
     * смена провайдера каскадом перечисляет модели. Отдельного ответа «список
     * моделей изменился» протокол не даёт, поэтому сверяем свежий configOptions.
     */
    @Test
    fun `live provider switch re-lists models`() = live {
        val created = blocking { client.newSession(cwd) }
        val provider = created.configOptions.firstOrNull { it.id == "provider" && it.type == "select" }
        if (provider == null || provider.options.size < 2) {
            println("сервер не предлагает смену провайдера: ${provider?.options?.size ?: 0} вариантов")
            blocking { runCatching { client.deleteSession(created.sessionId) } }
            return@live
        }
        val models = { options: List<app.goose.acp.ConfigOption> ->
            options.firstOrNull { it.isModelish && it.type == "select" }?.options?.size ?: 0
        }
        val before = models(created.configOptions)
        val previous = provider.currentValue
        val choice = provider.options.firstOrNull { it.id != previous } ?: provider.options.first()

        val fresh = blocking { client.setConfigOption(created.sessionId, provider.id, choice.id) }
        val applied = assertNotNull(fresh.firstOrNull { it.id == provider.id })
        val after = models(fresh)
        println(
            "провайдер: ${previous} -> ${choice.id}, подтверждено=${applied.currentValue}, " +
                "вариантов модели: $before -> $after",
        )
        // Провайдер без ключей сервер вправе молча откатить — это не падение,
        // но клиент обязан показать подтверждённое значение, а не запрошенное.
        if (applied.currentValue != choice.id) {
            println("сервер оставил прежнего провайдера: ${applied.currentValue}")
        }
        assertTrue(fresh.any { it.isModelish && it.type == "select" }, "в ответе обязана остаться опция модели")

        if (previous != null && previous != choice.id) {
            blocking { runCatching { client.setConfigOption(created.sessionId, provider.id, previous) } }
        }
        blocking { runCatching { client.deleteSession(created.sessionId) } }
    }

    /* ------------------------------------------------------------------ *
     * Harness живого сервера
     * ------------------------------------------------------------------ */
    private class Live : AutoCloseable {
        val url: String = System.getenv("GOOSE_LIVE_URL") ?: "http://127.0.0.1:3184"
        val cwd: String = System.getenv("GOOSE_LIVE_CWD") ?: "/tmp"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val transport = WebSocketTransport(
            TransportConfig(
                baseUrl = url,
                secretKey = System.getenv("GOOSE_LIVE_KEY").orEmpty(),
                allowAnyCert = true,
                autoReconnect = false,
                pingIntervalMs = 15_000,
            ),
            scope,
        )
        val client = AcpClient(transport, scope)
        val events = CopyOnWriteArrayList<AcpEvent>()

        init {
            scope.launch { client.events.collect { events += it } }
            client.start()
            awaitTrue("сервер $url не ответил на initialize") { client.link.value.ready }
        }

        fun <T : AcpEvent> awaitEvent(type: Class<T>): T {
            awaitTrue("нет события ${type.simpleName}") { events.any { type.isInstance(it) } }
            return events.first { type.isInstance(it) } as T
        }

        inline fun <reified T : AcpEvent> awaitEvent(): T = awaitEvent(T::class.java)

        fun awaitTrue(what: String, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + DEADLINE_MS
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return
                val fatal = events.filterIsInstance<AcpEvent.Disconnected>().lastOrNull { it.fatal }
                if (fatal != null) {
                    throw AssertionError(
                        "Не дождались: $what. Сервер $url оборвал связь без возврата: ${fatal.reason}. " +
                            "Если это 401 — сервер запущен с GOOSE_SERVER__SECRET_KEY: флаг " +
                            "--dangerously-unauthenticated его не отключает, ключ обязан быть в GOOSE_LIVE_KEY.",
                    )
                }
                Thread.sleep(20)
            }
            val link = client.link.value
            throw AssertionError(
                "Не дождались: $what. Связь: ${link.state} (${link.lastError}). " +
                    "События: ${events.joinToString("; ") { it.toString().take(140) }}",
            )
        }

        override fun close() {
            runCatching { runBlocking { client.stop() } }
            scope.cancel()
        }
    }

    private fun live(body: Live.() -> Unit) {
        val harness = Live()
        try {
            harness.body()
        } finally {
            harness.close()
        }
    }

    private fun <T> blocking(action: suspend () -> T): T = runBlocking { action() }

    private companion object {
        /** Ход агента без провайдера может думать долго: ждём минуту. */
        const val DEADLINE_MS = 120_000L

        /**
         * Кирпичный квадрат 4×4 px, собранный вручную: 100 символов base64,
         * чтобы тест не тянул бинарный ресурс и не зависел от декодера.
         */
        const val RED_SQUARE_PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAEElEQVR42mM4YSQHRwzEcQDR4xGBIqcCjgAAAABJRU5ErkJggg=="
    }
}
