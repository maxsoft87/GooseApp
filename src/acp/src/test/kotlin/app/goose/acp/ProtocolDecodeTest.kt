package app.goose.acp

import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Разбор wire-формата ACP v1. Goose в новых релизах добавляет поля и варианты
 * быстрее, чем успевает обновиться клиент, поэтому здесь зафиксировано две
 * вещи: что известное читается, а неизвестное не роняет разбор.
 */
class ProtocolDecodeTest {

    /* ------------------------------------------------------------------ *
     * session/update
     * ------------------------------------------------------------------ */

    @Test
    fun `text chunk variants decode to their kinds`() {
        assertEquals(
            Update.UserText("s", "вопрос"),
            decode("""{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"вопрос"}}"""),
        )
        assertEquals(
            Update.AgentText("s", "ответ"),
            decode("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"ответ"}}"""),
        )
        assertEquals(
            Update.Thought("s", "думаю"),
            decode("""{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"думаю"}}"""),
        )
    }

    @Test
    fun `chunk without text is dropped, resource blocks fall back to a label`() {
        // Пустой текстовый блок показывать нечем.
        assertNull(decode("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text"}}"""))
        assertNull(decode("""{"sessionUpdate":"agent_message_chunk","content":{}}"""))
        assertNull(decode("""{}"""))
        // Неизвестный блок без текста — тоже мимо: угадывать содержимое не будем.
        assertNull(decode("""{"sessionUpdate":"agent_message_chunk","content":{"type":"mystery","uri":"u"}}"""))
        // Ресурсные блоки goose показываем ссылкой, чтобы ход не терял фрагмент.
        assertEquals(
            Update.AgentText("s", "README.md"),
            decode("""{"sessionUpdate":"agent_message_chunk","content":{"type":"resource_link","uri":"file:/x","name":"README.md"}}"""),
        )
        assertEquals(
            Update.AgentText("s", "[изображение]"),
            decode("""{"sessionUpdate":"agent_message_chunk","content":{"type":"image","data":"AAAA"}}"""),
        )
    }

    @Test
    fun `attachment block without any readable field still leaves a line`() {
        // Ни имени, ни uri, ни вложенного ресурса: до заглушки такой кусок
        // исчезал из ленты, и это выглядело как «история загрузилась не вся».
        assertEquals(
            Update.AgentText("s", "[вложение]"),
            decode("""{"sessionUpdate":"agent_message_chunk","content":{"type":"resource_link"}}"""),
        )
        assertEquals(
            Update.AgentText("s", "[вложение]"),
            decode("""{"sessionUpdate":"agent_message_chunk","content":{"type":"resource"}}"""),
        )
        assertEquals(
            Update.AgentText("s", "[вложение]"),
            decode("""{"sessionUpdate":"agent_message_chunk","content":{"type":"resource","resource":{}}}"""),
        )
        // А пустой текстовый блок заглушке не подсказывается: там нечего показывать,
        // и его убирает уже транскрипт, не создавая пустую карточку.
        assertEquals(
            Update.UserText("s", ""),
            decode("""{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":""}}"""),
        )
    }

    @Test
    fun `clampToolText spares short values and names the real size`() {
        assertNull(clampToolText(null))
        assertEquals("коротко", clampToolText("коротко"))
        // Граница включительно: ровно по пределу не режем.
        assertEquals("abcd", clampToolText("abcd", limit = 4))

        val cut = assertNotNull(clampToolText("д".repeat(10), limit = 6))
        assertTrue(cut.startsWith("д".repeat(6)), cut)
        assertTrue(cut.contains("всего 10 символов"), "маркер обязан назвать исходный размер: $cut")
    }

    @Test
    fun `huge tool output is cut while decoding`() {
        val huge = "x".repeat(200_000)
        val update = decode(
            """{"sessionUpdate":"tool_call","toolCallId":"t-3","title":"read big.log","kind":"read",
               "status":"completed","content":[{"type":"content","content":{"type":"text","text":"$huge"}}]}
            """.trimIndent(),
        )

        val tool = assertNotNull(assertNotNull(update as? Update.Tool).tool)
        val body = assertNotNull(tool.text)
        assertTrue(body.length <= TOOL_TEXT_LIMIT + 64, "карточка не должна тащить весь вывод: ${body.length}")
        assertTrue(body.contains("всего 200000 символов"), "маркер обязан назвать исходный размер")
    }

    @Test
    fun `tool call decodes diff content and locations`() {
        val update = decode(
            """
            {"sessionUpdate":"tool_call","toolCallId":"t-9","title":"edit src/a.kt","kind":"edit",
             "status":"in_progress","locations":[{"path":"src/a.kt"}],
             "content":[{"type":"diff","path":"src/a.kt","oldText":"a\nb\nc","newText":"a\nx\nc"}],
             "rawInput":{"path":"src/a.kt"}}
            """.trimIndent(),
        )

        val tool = assertNotNull(assertNotNull(update as? Update.Tool).tool)
        assertEquals("t-9", tool.id)
        assertEquals(ToolKind.EDIT, tool.kind)
        assertEquals(ToolStatus.IN_PROGRESS, tool.status)
        assertEquals(listOf("src/a.kt"), tool.locations)
        assertEquals("src/a.kt", tool.diffPath)
        assertEquals("src/a.kt", tool.subtitle(), "путь из диффа важнее сырого входа")

        val body = assertNotNull(tool.body())
        assertTrue(body.startsWith("```diff"), body)
        assertTrue(body.contains("-b"), body)
        assertTrue(body.contains("+x"), body)
    }

    @Test
    fun `tool call update without status keeps it unknown`() {
        val update = decode("""{"sessionUpdate":"tool_call_update","toolCallId":"t-1","status":"failed","rawOutput":{"error":"нет доступа"}}""")

        val tool = assertNotNull(assertNotNull(update as? Update.Tool).tool)
        assertEquals(ToolStatus.FAILED, tool.status)
        assertTrue(tool.status.isDone)
        assertEquals("error=нет доступа", tool.rawOutputSummary)
    }

    @Test
    fun `tool call summary flattens common goose inputs`() {
        val update = decode("""{"sessionUpdate":"tool_call","toolCallId":"t-2","title":"bash","kind":"execute","status":"pending","rawInput":{"command":"ls -la"}}""")

        val tool = assertNotNull(assertNotNull(update as? Update.Tool).tool)
        assertEquals("command=ls -la", tool.subtitle())
        assertTrue(tool.body().isNullOrBlank(), "пока нет ни диффа, ни текста — раскрывать карточку нечем")
    }

    @Test
    fun `plan variants decode to entries`() {
        val plan = assertNotNull(
            decode(
                """{"sessionUpdate":"plan","entries":[{"content":"а","status":"completed"},""" +
                    """{"content":"б","status":"in_progress"},{"content":"в"}]}""",
            ) as? Update.Plan,
        )
        assertEquals(listOf("а", "б", "в"), plan.entries.map { it.content })
        assertEquals(
            listOf(PlanStatus.COMPLETED, PlanStatus.IN_PROGRESS, PlanStatus.UNKNOWN),
            plan.entries.map { it.status },
        )

        val nested = assertNotNull(decode("""{"sessionUpdate":"plan_update","plan":{"type":"items","entries":[{"content":"г","status":"pending"}]}}""") as? Update.Plan)
        assertEquals(listOf(PlanStatus.PENDING), nested.entries.map { it.status })

        val doubleNested = assertNotNull(
            decode("""{"sessionUpdate":"plan_update","plan":{"plan":{"entries":[{"content":"д","status":"failed"}]}}}""") as? Update.Plan,
        )
        assertEquals("д", doubleNested.entries.single().content)

        val removed = assertNotNull(decode("""{"sessionUpdate":"plan_removed"}""") as? Update.Plan)
        assertTrue(removed.entries.isEmpty())
    }

    @Test
    fun `config option update expands grouped choices`() {
        val update = assertNotNull(
            decode(
                """
                {"sessionUpdate":"config_option_update","configOptions":[
                  {"id":"model","name":"Model","category":"model","type":"select",
                   "currentValue":"haiku",
                   "options":[{"group":"Anthropic","options":[
                     {"value":"sonnet","name":"Sonnet"},{"value":"haiku","name":"Haiku"}]}]},
                  {"id":"thinking","name":"Thinking","type":"boolean","currentValue":true}]}
                """.trimIndent(),
            ) as Update.ConfigOptions,
        )

        val model = update.options.first { it.id == "model" }
        assertEquals(listOf("sonnet", "haiku"), model.options.map { it.id })
        assertEquals("haiku", model.currentValue)
        assertTrue(model.isModelish)

        val thinking = update.options.first { it.id == "thinking" }
        assertEquals("true", thinking.currentValue, "bool-значение приводится к тексту для подписи")
        assertEquals("boolean", thinking.type)
        assertFalse(thinking.isModelish)
    }

    @Test
    fun `available commands carry input hint`() {
        val update = assertNotNull(
            decode(
                """
                {"sessionUpdate":"available_commands_update","availableCommands":[
                  {"name":"compact","description":"Свернуть"},
                  {"name":"review","description":"Ревью","input":{"hint":"путь"}}]}
                """.trimIndent(),
            ) as Update.Commands,
        )

        assertEquals(listOf("compact", "review"), update.commands.map { it.name })
        assertEquals(listOf(false, true), update.commands.map { it.takesInput })
        assertEquals("Свернуть", update.commands.first().description)
    }

    @Test
    fun `usage update carries cost and percent`() {
        val usage = assertNotNull(
            assertNotNull(
                decode("""{"sessionUpdate":"usage_update","used":100000,"size":200000,"cost":{"amount":0.42,"currency":"USD"}}"""),
            ) as Update.TokenUsage,
        ).usage

        assertEquals(100_000L, usage.used)
        assertEquals(200_000L, usage.size)
        assertEquals(0.42, usage.costAmount)
        assertEquals("USD", usage.costCurrency)
        assertEquals(50, usage.percent())
    }

    @Test
    fun `usage without size has no percent`() {
        val usage = assertNotNull(
            assertNotNull(decode("""{"sessionUpdate":"usage_update","used":10}""")) as Update.TokenUsage,
        ).usage
        assertNull(usage.size)
        assertNull(usage.percent())
    }

    @Test
    fun `mode info session info and notice decode`() {
        val modes = assertNotNull(decode("""{"sessionUpdate":"current_mode_update","currentModeId":"chat"}""") as Update.Modes)
        assertEquals("chat", modes.modes.currentModeId)
        assertTrue(modes.modes.availableModes.isEmpty())

        val info = assertNotNull(decode("""{"sessionUpdate":"session_info_update","title":"Новая тема","updatedAt":"2026-12-21T10:00:00Z"}""") as Update.Info)
        assertEquals("Новая тема", info.title)
        assertEquals("2026-12-21T10:00:00Z", info.updatedAt)

        val notice = assertNotNull(decode("""{"sessionUpdate":"notice","severity":"warning","title":"Осторожно","description":"детали"}""") as Update.Notice)
        assertEquals("warning", notice.severity)
        assertEquals("детали", notice.description)
    }

    @Test
    fun `unknown variant becomes skipped so future goose does not break the feed`() {
        val update = decode("""{"sessionUpdate":"compaction_started","whatever":true}""")

        val skipped = assertNotNull(update as? Update.Skipped)
        assertEquals("compaction_started", skipped.kind)
        assertEquals("s", skipped.sessionId)
    }

    /* ------------------------------------------------------------------ *
     * initialize и возможности
     * ------------------------------------------------------------------ */

    @Test
    fun `initialize result tolerates missing fields`() {
        val result = InitializeResult.from(JsonObject(emptyMap()))
        assertEquals(0L, result.protocolVersion)
        assertNull(result.agentInfo)
        assertEquals(AgentCapabilities.EMPTY, result.capabilities)
        assertTrue(result.authMethods.isEmpty())

        val full = InitializeResult.from(
            obj(
                """
                {"protocolVersion":1,"agentInfo":{"name":"goose","title":"Goose","version":"1.64.0"},
                 "agentCapabilities":{"loadSession":true,"sessionCapabilities":{"list":{}},
                   "promptCapabilities":{"image":true}},
                 "authMethods":[{"type":"agent","id":"goose-provider","name":"Configure Provider"},
                                {"name":"без id"}]}
                """.trimIndent(),
            ),
        )
        assertEquals(1L, full.protocolVersion)
        assertEquals("Goose v1.64.0", full.agentInfo?.label())
        assertTrue(full.capabilities.loadSession)
        assertTrue(full.capabilities.canList)
        assertFalse(full.capabilities.canDelete)
        assertTrue(full.capabilities.image)
        assertFalse(full.capabilities.embeddedContext)
        assertEquals(listOf("goose-provider"), full.authMethods.map { it.id }, "метод без id пропускаем")
        assertEquals("Configure Provider", full.authMethods.first().name)
    }

    /* ------------------------------------------------------------------ *
     * JSON-RPC
     * ------------------------------------------------------------------ */

    @Test
    fun `rpc id accepts numbers and strings and ignores null`() {
        assertEquals(RpcId.Num(7), RpcId.from(AcpJson.parseToJsonElement("7")))
        assertEquals(RpcId.Str("srv-1"), RpcId.from(AcpJson.parseToJsonElement("\"srv-1\"")))
        assertNull(RpcId.from(AcpJson.parseToJsonElement("null")))
        assertNull(RpcId.from(null))
        // content — то, по чему сверяют id в диагностике и тестах (у data class
        // собственный toString, полагаться на него нельзя).
        assertEquals("srv-1", RpcId.Str("srv-1").content)
        assertEquals("7", RpcId.Num(7).content)
        assertEquals("7", RpcId.Num(7).toElement().toString())
    }

    @Test
    fun `frames encode and parse back`() {
        val request = JsonRpc.request(3, "session/new", obj("""{"cwd":"/tmp"}"""))
        val parsedRequest = JsonRpc.parse(JsonRpc.encode(request)).single() as RpcFrame.Request
        assertEquals(RpcId.Num(3), parsedRequest.id)
        assertEquals("session/new", parsedRequest.method)
        assertEquals("/tmp", parsedRequest.params?.str("cwd"))

        val notification = RpcFrame.Notification("session/cancel", obj("""{"sessionId":"s"}"""))
        val parsedNotification = JsonRpc.parse(JsonRpc.encode(notification)).single() as RpcFrame.Notification
        assertEquals("session/cancel", parsedNotification.method)

        val success = JsonRpc.success(RpcId.Num(4), obj("""{"sessionId":"s"}"""))
        val parsedSuccess = JsonRpc.parse(success).single() as RpcFrame.Success
        assertEquals("s", (parsedSuccess.result as JsonObject).str("sessionId"))

        val failure = JsonRpc.failure(RpcId.Num(5), RpcCodes.AUTH_REQUIRED, "нужен ключ")
        val parsedFailure = JsonRpc.parse(failure).single() as RpcFrame.Failure
        assertEquals(RpcCodes.AUTH_REQUIRED, parsedFailure.error.code)
        assertEquals("нужен ключ", parsedFailure.error.message)
    }

    @Test
    fun `batch and unknown fields survive parsing`() {
        val frames = JsonRpc.parse(
            """
            [{"jsonrpc":"2.0","method":"a","params":{},"extra":1},
             {"jsonrpc":"2.0","id":1,"result":{"x":1},"unknown":"y"}]
            """.trimIndent(),
        )
        assertEquals(2, frames.size)
        assertTrue(frames[0] is RpcFrame.Notification)
        assertTrue(frames[1] is RpcFrame.Success)
    }

    @Test
    fun `garbage in the socket yields no frames instead of an exception`() {
        assertTrue(JsonRpc.parse("не json").isEmpty())
        assertTrue(JsonRpc.parse("").isEmpty())
        assertTrue(JsonRpc.parse("[1,2,3]").isEmpty())
        assertTrue(JsonRpc.parse("""{"no":"method","no":"id"}""").isEmpty())
    }

    @Test
    fun `remote error carries goose details into one readable line`() {
        val plain = AcpRemoteException(RpcErrorData(RpcCodes.AUTH_REQUIRED, "Auth required"))
        assertEquals("Auth required", plain.displayMessage())
        assertTrue(RpcCodes.isAuth(plain.code))

        val detailed = AcpRemoteException(
            RpcErrorData(
                RpcCodes.INTERNAL_ERROR,
                "Internal error",
                obj("""{"details":"Провайдер не настроен: goose configure"}"""),
            ),
        )
        assertEquals("Internal error\nПровайдер не настроен: goose configure", detailed.displayMessage())
        assertEquals("Провайдер не настроен: goose configure", detailed.rpc.dataString("details"))
    }

    /* ------------------------------------------------------------------ *
     * Контент и адрес сервера
     * ------------------------------------------------------------------ */

    @Test
    fun `content blocks cover what goose sends`() {
        assertEquals("текст", contentBlockText(obj("""{"type":"text","text":"текст"}""")))
        assertEquals("README.md", contentBlockText(obj("""{"type":"resource_link","name":"README.md","uri":"file:///r"}""")))
        assertEquals("file:///r", contentBlockText(obj("""{"type":"resource_link","uri":"file:///r"}""")))
        assertEquals("pic.png", contentBlockText(obj("""{"type":"image","uri":"pic.png"}""")))
        assertEquals("[изображение]", contentBlockText(obj("""{"type":"image"}""")))
        assertEquals("вложенное", contentBlockText(obj("""{"type":"resource","resource":{"text":"вложенное"}}""")))
        assertTrue(assertNotNull(contentBlockText(obj("""{"type":"resource","resource":{"uri":"file:///b","blob":"AAA"}}"""))).contains("base64"))
        assertNull(contentBlockText(null))
        assertNull(contentBlockText(obj("""{"type":"неизвестно"}""")))
    }

    @Test
    fun `text block is built for prompt`() {
        assertEquals("привет", textBlock("привет").str("text"))
        assertEquals("text", textBlock("привет").str("type"))
        assertEquals(1, AcpClient.blocksOf("привет").size)
    }

    @Test
    fun `image block matches the shape goose declares`() {
        val block = imageBlock(PromptImage("aGVsbG8=", "image/jpeg"))
        assertEquals("image", block.str("type"))
        assertEquals("image/jpeg", block.str("mimeType"))
        assertEquals("aGVsbG8=", block.str("data"))
    }

    @Test
    fun `blocks put text first and skip it when empty`() {
        val image = PromptImage("aGVsbG8=", "image/png")

        val both = AcpClient.blocksOf("что на картинке", listOf(image))
        assertEquals(2, both.size)
        assertEquals("text", both[0].str("type"))
        assertEquals("image", both[1].str("type"))

        // «Что это?» без текста — законный ход: пустой текстовый блок сервер
        // обязан не увидеть, иначе он приедет как лишний перевод строки.
        val only = AcpClient.blocksOf("   ", listOf(image))
        assertEquals(1, only.size)
        assertEquals("image", only[0].str("type"))
    }

    @Test
    fun `image block refuses empty payloads`() {
        assertThrows(IllegalArgumentException::class.java) { PromptImage("", "image/jpeg") }
        assertThrows(IllegalArgumentException::class.java) { PromptImage("aaa", "") }
    }

    @Test
    fun `transport config turns user input into the acp websocket url`() {
        assertEquals("ws://192.168.1.10:3000/acp", TransportConfig("192.168.1.10:3000").wsUrl)
        assertEquals("wss://example.org/acp", TransportConfig("https://example.org/").wsUrl)
        assertEquals("ws://host/base/acp", TransportConfig("ws://host/base").wsUrl)
        assertEquals("ws://host:3000/acp", TransportConfig("http://host:3000/acp").wsUrl)
        assertEquals("wss://host:8443/acp", TransportConfig("https://host:8443").wsUrl)
        assertEquals("  ws://host/acp  ".trim(), TransportConfig("  ws://host/acp  ").wsUrl)

        assertFalse(TransportConfig("").isValid)
        assertFalse(TransportConfig("не адрес").isValid)
    }

    @Test
    fun `secret key rides only its own header`() {
        val withKey = TransportConfig("http://host", secretKey = "s3cret")
        assertEquals(TransportConfig.HEADER_KEY to "s3cret", withKey.header(TransportConfig.HEADER_KEY))
        assertNull(withKey.header("Authorization"))

        assertNull(TransportConfig("http://host").header(TransportConfig.HEADER_KEY))
    }

    @Test
    fun `enums map unknown values to unknown`() {
        assertEquals(StopReason.CANCELLED, StopReason.from("cancelled"))
        assertEquals(StopReason.UNKNOWN, StopReason.from("что-то-новое"))
        assertEquals(StopReason.UNKNOWN, StopReason.from(null))
        assertEquals(ToolStatus.IN_PROGRESS, ToolStatus.from("in_progress"))
        assertEquals(ToolKind.SWITCH_MODE, ToolKind.from("switch_mode"))
        assertEquals(PermissionKind.REJECT_ALWAYS, PermissionKind.from("reject_always"))
        assertFalse(PermissionKind.from("reject_always").isAllow)
        assertTrue(PermissionKind.from("allow_always").isAllow)
        assertEquals(PlanStatus.UNKNOWN, PlanStatus.from(null))
    }

    @Test
    fun `summarize shortens long payloads`() {
        assertEquals("a=1", summarize(obj("""{"a":1}""")))
        assertEquals("x", summarize(AcpJson.parseToJsonElement("\"x\"")))
        assertNull(summarize(null))
        assertNull(summarize(AcpJson.parseToJsonElement("null")))
        assertTrue(assertNotNull(summarize(obj("""{"a":"${"д".repeat(50)}"}"""), limit = 10)).endsWith("…"))
    }

    @Test
    fun `diff to markdown marks changed lines`() {
        val diff = diffToMarkdown("a\nb\nc", "a\nx\nc")
        assertEquals(listOf("```diff", " a", "-b", "+x", " c", "```"), diff.lines())
    }

    /* ------------------------------------------------------------------ */

    private fun decode(text: String): Update? = Update.decode("s", obj(text))

    private fun obj(text: String): JsonObject = AcpJson.parseToJsonElement(text) as JsonObject
}
