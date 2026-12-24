package app.goose.acp

import java.io.Closeable

/** Состояние транспортного соединения — для индикатора в UI. */
enum class LinkState {
    CLOSED, CONNECTING, OPEN, RECONNECTING;

    val isUsable: Boolean get() = this == OPEN
}

/** Что транспорт сообщает клиенту. Одна последовательность, чтобы не гонять несколько flow. */
sealed class TransportEvent {
    data class Frame(val frame: RpcFrame) : TransportEvent()

    /** Handshake прошёл, можно слать запросы. */
    data object Opened : TransportEvent()

    /**
     * Связь потеряна. [retryInMs] — сколько осталось до автоматической попытки,
     * null если транспорт переподключаться не будет (остановлен вручную или
     * фатальная ошибка вроде 401).
     */
    data class Closed(val reason: String, val fatal: Boolean = false, val retryInMs: Long? = null) : TransportEvent()
}

/**
 * Транспорт JSON-RPC. Реализация обязана эмитить события в [events] ровно в
 * одном экземпляре (клиент собирает его одним коллектором).
 */
interface AcpTransport : Closeable {
    val state: kotlinx.coroutines.flow.StateFlow<LinkState>
    val events: kotlinx.coroutines.flow.Flow<TransportEvent>

    /** Подняться (или подняться заново после [stop]). Не блокирует. */
    fun start()

    /** Отправить кадр. false — если канала нет (кадр не поставлен в очередь). */
    fun send(frame: RpcFrame): Boolean

    /** Остановить с ожиданием добития сокетом. */
    suspend fun shutdown()

    override fun close() {
        kotlinx.coroutines.runBlocking { shutdown() }
    }
}
