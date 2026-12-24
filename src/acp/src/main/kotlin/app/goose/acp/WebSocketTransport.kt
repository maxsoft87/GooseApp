package app.goose.acp

import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Как стучаться на goose serve.
 *
 * [baseUrl] — как его вводит пользователь: `https://192.168.1.10:3000` (можно и
 * без схемы, и с путём). [allowAnyCert] — под self-signed сертификат, который
 * `goose serve --tls` создаёт сам: без этого на Android handshake падает.
 */
data class TransportConfig(
    val baseUrl: String,
    val secretKey: String = "",
    val allowAnyCert: Boolean = false,
    val autoReconnect: Boolean = true,
    val connectTimeoutMs: Long = 15_000,
    val pingIntervalMs: Long = 20_000,
) {
    /** Приводим ввод пользователя к HttpUrl: схема по умолчанию http, хвостовой слэш долой. */
    val httpUrl: HttpUrl? = run {
        val raw = baseUrl.trim().removeSuffix("/")
        val withScheme = when {
            raw.isBlank() -> null
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            raw.startsWith("ws://") -> "http://" + raw.removePrefix("ws://")
            raw.startsWith("wss://") -> "https://" + raw.removePrefix("wss://")
            else -> "http://$raw"
        }
        withScheme?.toHttpUrlOrNull()
    }

    /** ws(s)://host:port/acp — точка ACP. */
    val wsUrl: String? = httpUrl?.let { url ->
        val scheme = if (url.scheme == "https") "wss" else "ws"
        val path = if (url.encodedPath.endsWith("/acp")) url.encodedPath else url.encodedPath.trimEnd('/') + "/acp"
        "$scheme://${url.host}${if (url.port != url.defaultPort()) ":${url.port}" else ""}$path"
    }

    /**
     * http(s)://host:port/status — текстовая проверка живости.
     *
     * Goose отдаёт `/status` и `/health` без ACP-рукопожатия; `/status` ещё и не
     * требует ключа, поэтому им удобно проверять путь до сервера, не вмешиваясь
     * в сессии. Если пользователь ввёл адрес с суффиксом `/acp` (или с путём за
     * reverse-proxy), суффикс снимаем, а префикс сохраняем.
     */
    val statusUrl: String? = httpUrl?.let { url ->
        val path = url.encodedPath.removeSuffix("/acp").trimEnd('/')
        "${url.scheme}://${url.host}${if (url.port != url.defaultPort()) ":${url.port}" else ""}$path/status"
    }

    val isValid: Boolean get() = wsUrl != null

    fun header(name: String): Pair<String, String>? =
        if (name == HEADER_KEY && secretKey.isNotBlank()) HEADER_KEY to secretKey else null

    companion object {
        const val HEADER_KEY = "X-Secret-Key"
    }
}

private fun HttpUrl.defaultPort(): Int = if (scheme == "https") 443 else 80

/** Trust-all manager — только под self-signed сертификат goose. */
private object PermissiveTrustManager : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Общий OkHttpClient: для WebSocket и для проверок /status. */
fun buildHttpClient(config: TransportConfig): OkHttpClient {
    val builder = OkHttpClient.Builder()
        .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
        // У WebSocket чтение бесконечное: агент может молчать в thinks сколько хочет.
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(config.pingIntervalMs, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)

    if (config.allowAnyCert) {
        val managers = arrayOf<javax.net.ssl.TrustManager>(PermissiveTrustManager)
        val context = SSLContext.getInstance("TLS").apply { init(null, managers, SecureRandom()) }
        builder.sslSocketFactory(context.socketFactory, PermissiveTrustManager)
            .hostnameVerifier { _, _ -> true }
    }
    return builder.build()
}

/**
 * WebSocket-транспорт поверх `GET /acp`.
 *
 * Заголовок Origin намеренно не отправляем: okhttp его не добавляет, а goose при
 * отсутствующем Origin проверку не выполняет (см. enforce_websocket_origin в
 * crates/goose/src/acp/transport/mod.rs).
 */
class WebSocketTransport(
    private val config: TransportConfig,
    private val scope: CoroutineScope,
    private val client: OkHttpClient = buildHttpClient(config),
) : AcpTransport {

    private val _state = MutableStateFlow(LinkState.CLOSED)
    override val state: StateFlow<LinkState> = _state.asStateFlow()

    private val outbox = Channel<TransportEvent>(capacity = 256, onBufferOverflow = BufferOverflow.SUSPEND)
    override val events = outbox.receiveAsFlow()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var stopped = true
    private val attempts = AtomicInteger(0)
    private var retryJob: Job? = null

    override fun start() {
        stopped = false
        if (socket != null && _state.value == LinkState.OPEN) return
        connect()
    }

    private fun connect() {
        val url = config.wsUrl
        if (url == null) {
            emit(TransportEvent.Closed("Адрес сервера не разобран: ${config.baseUrl}", fatal = true))
            _state.value = LinkState.CLOSED
            return
        }
        _state.value = if (attempts.get() == 0) LinkState.CONNECTING else LinkState.RECONNECTING
        val request = buildRequest(url)
        val ws = client.newWebSocket(request, Listener())
        synchronized(this) { socket = ws }
    }

    private fun buildRequest(url: String): Request {
        val builder = Request.Builder().url(url).get()
        if (config.secretKey.isNotBlank()) builder.header(TransportConfig.HEADER_KEY, config.secretKey)
        return builder.build()
    }

    override fun send(frame: RpcFrame): Boolean {
        val ws = socket ?: return false
        if (_state.value != LinkState.OPEN) return false
        return try {
            ws.send(JsonRpc.encode(frame))
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun shutdown() {
        stopped = true
        retryJob?.cancel()
        val ws = synchronized(this) { socket.also { socket = null } }
        try {
            ws?.close(1000, null)
        } catch (_: Exception) {
        }
        client.dispatcher.cancelAll()
        _state.value = LinkState.CLOSED
    }

    /** Закрыть сокет и подняться заново — например после смены адреса/ключа. */
    suspend fun restart() {
        val ws = synchronized(this) { socket.also { socket = null } }
        try {
            ws?.close(1000, null)
        } catch (_: Exception) {
        }
        attempts.set(0)
        start()
    }

    /**
     * «Проснись и проверь канал» — для сигналов извне: сеть появилась,
     * VPN поднялся, телефон разблокировали.
     *
     * От [restart] отличается тем, что не трясёт живым сокетом. Смысл в backoff:
     * после нескольких неудач транспорт ждёт до 32 с перед следующей попыткой, и
     * именно это пользователь видит как «телефон разблокирован, а соединения всё
     * нет». Здесь ожидание отменяется, счётчик попыток обнуляется и коннект
     * уходит сразу. Открытый сокет и уже идущее рукопожатие не трогаем: второе
     * даёт ответ за [TransportConfig.connectTimeoutMs] само.
     */
    fun poke() {
        if (stopped || !config.autoReconnect) return
        when (_state.value) {
            LinkState.OPEN, LinkState.CONNECTING -> return
            else -> Unit
        }
        retryJob?.cancel()
        retryJob = null
        attempts.set(0)
        if (socket == null) {
            connect()
            return
        }
        // Сокет есть, а состояния OPEN нет — это зомби с потерянного маршрута
        // (смена Wi-Fi, обрыв VPN). Такой сокет не оживает, его выбрасывают.
        scope.launch { restart() }
    }

    /**
     * Проверить путь до сервера обычным GET, не трогая WebSocket.
     *
     * Нужен, потому что закрытый «в никуда» сокет OkHttp замечает только по
     * пингу — через два интервала, а если маршрут сменился (роутер перезагрузили,
     * VPN упал), пинг может и вовсе уйти в пустоту без ошибки. GET на `/status`
     * ставит вопрос ребром за несколько секунд.
     *
     * true — сервер ответил 2xx; false — ответа нет или путь умер.
     */
    suspend fun probe(): Boolean {
        val url = config.statusUrl?.toHttpUrlOrNull() ?: return false
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/plain")
            .get()
            .build()
        // readTimeout у основного клиента выставлен в 0 (WebSocket молчит
        // сколько хочет), для проверки это вечность — берём производный клиент.
        val probeClient = client.newBuilder()
            .pingInterval(0, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
        // Enqueue, а не execute: вызывающий код живёт на главном диспетчере, и
        // «проверить сервер» не имеет права его блокировать даже на секунду.
        return suspendCancellableCoroutine { continuation ->
            val call = probeClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWith(Result.success(false))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val ok = response.isSuccessful
                        response.close()
                        continuation.resumeWith(Result.success(ok))
                    }
                },
            )
        }
    }

    private fun emit(event: TransportEvent) {
        // Не блокиваем поток OkHttp: канал ёмкий, если он переполнен — клиенту
        // уже плохо, терять кадры лучше в пользу живого соединения.
        outbox.trySend(event)
    }

    private inner class Listener : WebSocketListener() {

        private fun isCurrent(ws: WebSocket) = synchronized(this@WebSocketTransport) { socket === ws }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isCurrent(webSocket)) {
                webSocket.cancel()
                return
            }
            attempts.set(0)
            _state.value = LinkState.OPEN
            emit(TransportEvent.Opened)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrent(webSocket)) return
            for (frame in JsonRpc.parse(text)) {
                outbox.trySend(TransportEvent.Frame(frame))
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            onMessage(webSocket, bytes.utf8())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            try {
                webSocket.close(1000, null)
            } catch (_: Exception) {
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!isCurrent(webSocket)) return
            handleDown(webSocket, "Сервер закрыл соединение ($code $reason)".trim(), fatal = false)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!isCurrent(webSocket)) return
            val fatal = response != null && (response.code == 401 || response.code == 403 || response.code == 404)
            val why = when {
                response != null -> "Сервер ответил ${response.code}"
                else -> t.message ?: t.javaClass.simpleName
            }
            handleDown(webSocket, why, fatal)
        }
    }

    private fun handleDown(webSocket: WebSocket, reason: String, fatal: Boolean) {
        synchronized(this) { if (socket === webSocket) socket = null }
        // autoReconnect=false — связь не восстанавливаем: этот режим выбирают там,
        // где переподключением должен управлять человек (настройка адреса в приложении)
        // или тест. Сообщаем о разрыве как о фатальном, чтобы никто не ждал «вот-вот
        // поднимется».
        val noRetry = fatal || !config.autoReconnect
        if (stopped || noRetry) {
            _state.value = LinkState.CLOSED
            emit(TransportEvent.Closed(reason, fatal = noRetry, retryInMs = null))
            return
        }
        _state.value = LinkState.RECONNECTING
        val delayMs = backoffMs(attempts.getAndIncrement())
        emit(TransportEvent.Closed(reason, fatal = false, retryInMs = delayMs))
        retryJob = scope.launch {
            delay(delayMs)
            if (!stopped && socket == null) connect()
        }
    }

    private fun backoffMs(attempt: Int): Long {
        val raw = 1_000.0 * 2.0.pow(min(attempt, 5).toDouble())
        return min(raw.toLong(), 30_000L)
    }
}
