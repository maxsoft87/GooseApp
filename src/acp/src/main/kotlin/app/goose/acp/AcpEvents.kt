package app.goose.acp

import kotlinx.serialization.json.JsonObject

/**
 * События session/update в том виде, в котором их ест UI.
 *
 * Соответствие wire-именам (tag `sessionUpdate`, snake_case):
 *   user_message_chunk, agent_message_chunk, agent_thought_chunk, tool_call,
 *   tool_call_update, plan, available_commands_update, current_mode_update,
 *   config_option_update, session_info_update, usage_update (+нестабильные
 *   plan_update/plan_removed/notice/compaction_*).
 */
sealed class Update {
    abstract val sessionId: String

    data class UserText(override val sessionId: String, val text: String) : Update()
    data class AgentText(override val sessionId: String, val text: String) : Update()
    data class Thought(override val sessionId: String, val text: String) : Update()
    data class Tool(override val sessionId: String, val tool: ToolCallView) : Update()
    data class Plan(override val sessionId: String, val entries: List<PlanEntry>) : Update()
    data class Modes(override val sessionId: String, val modes: ModesInfo) : Update()
    data class ConfigOptions(override val sessionId: String, val options: List<ConfigOption>) : Update()
    data class Commands(override val sessionId: String, val commands: List<AvailableCommand>) : Update()
    data class TokenUsage(override val sessionId: String, val usage: Usage) : Update()
    data class Info(override val sessionId: String, val title: String?, val updatedAt: String?) : Update()
    data class Notice(
        override val sessionId: String,
        val severity: String,
        val title: String,
        val description: String?,
    ) : Update()

    /** Вариант, который мы не знаем — чтобы не молчать, но и не падать. */
    data class Skipped(override val sessionId: String, val kind: String) : Update()

    companion object {
        /** Разбор содержимого notification session/update. */
        fun decode(sessionId: String, update: JsonObject?): Update? {
            if (update == null) return null
            val kind = update.str("sessionUpdate") ?: return null
            return try {
                when (kind) {
                    "user_message_chunk" -> chunkText(update)?.let { UserText(sessionId, it) }
                    "agent_message_chunk" -> chunkText(update)?.let { AgentText(sessionId, it) }
                    "agent_thought_chunk" -> chunkText(update)?.let { Thought(sessionId, it) }
                    "tool_call" -> ToolCallView.from(update)?.let { Tool(sessionId, it) }
                    "tool_call_update" -> ToolCallView.from(update)?.let { Tool(sessionId, it) }
                    "plan" -> Plan(sessionId, planEntries(update))
                    "plan_update" -> Plan(sessionId, planEntriesFrom(update.obj("plan")))
                    "plan_removed" -> Plan(sessionId, emptyList())
                    "current_mode_update" -> {
                        val current = update.str("currentModeId") ?: return null
                        Modes(sessionId, ModesInfo(current, emptyList()))
                    }
                    "config_option_update" -> ConfigOptions(
                        sessionId,
                        update.objects("configOptions").mapNotNull { ConfigOption.from(it) },
                    )
                    "available_commands_update" -> Commands(
                        sessionId,
                        update.objects("availableCommands").map { command ->
                            AvailableCommand(
                                name = command.str("name") ?: "",
                                description = command.str("description").orEmpty(),
                                takesInput = command.obj("input") != null,
                            )
                        },
                    )
                    "usage_update" -> TokenUsage(
                        sessionId,
                        Usage(
                            used = update.longValue("used") ?: 0,
                            size = update.longValue("size"),
                            costAmount = update.obj("cost")?.dblValue("amount"),
                            costCurrency = update.obj("cost")?.str("currency"),
                        ),
                    )
                    "session_info_update" -> Info(
                        sessionId,
                        title = update.str("title"),
                        updatedAt = update.str("updatedAt"),
                    )
                    "notice" -> Notice(
                        sessionId,
                        severity = update.str("severity") ?: "info",
                        title = update.str("title").orEmpty(),
                        description = update.str("description"),
                    )
                    else -> Skipped(sessionId, kind)
                }
            } catch (_: Exception) {
                Skipped(sessionId, kind)
            }
        }

        private fun chunkText(update: JsonObject): String? =
            contentBlockText(update.obj("content")) ?: placeholderText(update.obj("content"))

        /**
         * Вложения без текста.
         *
         * `contentBlockText` для картинки отдаёт `uri`, а для `resource_link` —
         * имя; если сервер прислал блок без обоих полей, он превращался в null,
         * и `?.let` молча выбрасывал сообщение целиком. Пропущенная реплика —
         * это «диалог загрузился не весь», поэтому вместо исчезновения оставляем
         * заглушку: пустое сообщение в ленте хуже, чем понятная строчка.
         *
         * Ветки картинки и аудио дублируют то, что уже делает `contentBlockText`:
         * нам не важно, кто именно поставил подпись, — важно, что сообщение не
         * исчезнет при следующей правке разбора.
         */
        private fun placeholderText(content: JsonObject?): String? {
            val type = content?.str("type") ?: return null
            if (content.str("text")?.isNotEmpty() == true) return null
            return when (type) {
                "image" -> "[изображение]"
                "audio" -> "[аудио]"
                "resource", "resource_link" -> "[вложение]"
                else -> null
            }
        }

        private fun planEntries(update: JsonObject): List<PlanEntry> =
            update.objects("entries").mapNotNull { entry ->
                val content = entry.str("content") ?: return@mapNotNull null
                PlanEntry(content, PlanStatus.from(entry.str("status")), entry.str("priority"))
            }

        /** plan_update: {plan:{type:"items"|"markdown"|"file", ...}} */
        private fun planEntriesFrom(plan: JsonObject?): List<PlanEntry> {
            if (plan == null) return emptyList()
            plan.objects("entries").let { if (it.isNotEmpty()) return planEntriesFromEntries(it) }
            plan.obj("plan")?.objects("entries")?.let { return planEntriesFromEntries(it) }
            return emptyList()
        }

        private fun planEntriesFromEntries(items: List<JsonObject>): List<PlanEntry> =
            items.mapNotNull { entry ->
                val content = entry.str("content") ?: return@mapNotNull null
                PlanEntry(content, PlanStatus.from(entry.str("status")), entry.str("priority"))
            }
    }
}

/** Всё, что клиент сообщает наружу. UI (через репозиторий) — единственный подписчик. */
sealed class AcpEvent {

    /** Соединение поднято и initialize выполнен. */
    data class Connected(
        val protocolVersion: Long,
        val agentInfo: Implementation?,
        val capabilities: AgentCapabilities,
        val authMethods: List<AuthMethod>,
    ) : AcpEvent()

    /** Связь потеряна/разорвана. [retryInMs] — сколько ждать до попытки. */
    data class Disconnected(val reason: String, val fatal: Boolean, val retryInMs: Long?) : AcpEvent()

    /** Начался ход агента (session/prompt отправлен). */
    data class TurnStarted(val sessionId: String) : AcpEvent()

    /** Ход завершился штатно. */
    data class TurnEnded(val sessionId: String, val reason: StopReason, val usage: Usage?) : AcpEvent()

    /** Ход завершился ошибкой — текст уже человекочитаемый. */
    data class TurnFailed(val sessionId: String, val message: String, val code: Int) : AcpEvent()

    data class SessionUpdate(val update: Update) : AcpEvent()

    /** Агент просит разрешение на инструмент. Ответить [AcpClient.answerPermission]. */
    data class PermissionNeeded(val request: PermissionRequest) : AcpEvent()

    /** История сессии начала проигрываться (session/load). */
    data class ReplayStarted(val sessionId: String) : AcpEvent()

    /**
     * История сессии перестала проигрываться (session/load).
     *
     * [aborted] — проигрыш оборвался (таймаут, обрыв связи, отмена). Это не
     * формальность: собранная к этому моменту лента неполная, и показать её —
     * значит оставить человека с «диалог загрузился не весь» вместо того, что
     * у него уже было на экране.
     */
    data class ReplayFinished(val sessionId: String, val aborted: Boolean = false) : AcpEvent()

    /** Служебное сообщение для отладки/лога соединения. */
    data class Verbose(val text: String) : AcpEvent()
}

/** Итог session/prompt. */
data class PromptOutcome(val stopReason: StopReason, val usage: Usage?)

/** Ответ session/new или session/load. */
data class SessionSnapshot(
    val sessionId: String,
    val modes: ModesInfo?,
    val configOptions: List<ConfigOption>,
)
