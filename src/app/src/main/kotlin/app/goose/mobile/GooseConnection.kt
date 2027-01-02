package app.goose.mobile

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import androidx.core.content.ContextCompat
import app.goose.acp.AcpClient
import app.goose.acp.AcpEvent
import app.goose.acp.AcpLocalException
import app.goose.acp.AcpRemoteException
import app.goose.acp.AgentCapabilities
import app.goose.acp.ConfigOption
import app.goose.acp.Implementation
import app.goose.acp.LinkInfo
import app.goose.acp.LinkState
import app.goose.acp.PermissionKind
import app.goose.acp.PermissionRequest
import app.goose.acp.RpcCodes
import app.goose.acp.PromptImage
import app.goose.acp.SessionInfo
import app.goose.acp.SessionMode
import app.goose.acp.StopReason
import app.goose.acp.Update
import app.goose.acp.Usage
import app.goose.acp.UserMark
import app.goose.acp.ModesInfo
import app.goose.acp.AvailableCommand
import app.goose.acp.Iso8601
import app.goose.acp.displayMessage
import app.goose.acp.WebSocketTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Всё, что известно про сессию, кроме самого транскрипта. */
data class SessionMeta(
    val modes: ModesInfo? = null,
    val configOptions: List<ConfigOption> = emptyList(),
    val commands: List<AvailableCommand> = emptyList(),
    val usage: Usage? = null,
    val title: String? = null,
    val updatedAt: String? = null,

    /**
     * Рабочая директория сессии на сервере. Значение приходит с сервера
     * (`session/list`, а при расхождении — `_goose/unstable/session/info`),
     * клиент сам ничего не выдумывает: пустое поле означает «ещё не известно».
     */
    val cwd: String? = null,
) {
    val modelOption: ConfigOption? get() = configOptions.firstOrNull { it.isModelish && it.type == "select" }

    /**
     * Провайдер — там, где у goose на самом деле лежит выбор моделей: у одного
     * провайдера `model` может содержать один пункт, а при смене провайдера
     * сервер каскадом отдаёт новый список `model` (проверено живым прогоном:
     * aihubmix — 140 вариантов).
     */
    val providerOption: ConfigOption?
        get() = configOptions.firstOrNull {
            it.type == "select" && (it.id == "provider" || it.category == "provider")
        }

    val toggleOptions: List<ConfigOption> get() = configOptions.filter { it.type == "boolean" }

    /**
     * Имя текущей модели для чипа. `currentValue` — это id (`claude-haiku-4-5`),
     * а человек привык читать `name`; показываем name, id остаётся запасным.
     */
    val modelLabel: String?
        get() = modelOption?.let { option ->
            option.options.firstOrNull { it.id == option.currentValue }?.name ?: option.currentValue
        }
}

/**
 * Что видит полоска над полем ввода, когда чат открыт на телефоне, а жить он
 * может от задачи, запущенной на ПК.
 *
 * Goose не рассылает ход сессии второму подключению — живой прогон это показал:
 * клиент, открывший ту же сессию через `session/load`, не дождался ни одного
 * `session/update`, пока первый клиент стримил ответ. Поэтому про чужой ход
 * узнают опросом `_goose/unstable/session/info`, а не подпиской.
 */
data class WatchState(
    val sessionId: String,

    /** На сервере идёт ход, запущенный не отсюда. */
    val remoteRunning: Boolean,

    /** Сколько записей в истории по мнению сервера. */
    val messages: Long?,

    /**
     * История изменилась, но сами мы её не тянем: чат слишком большой, и
     * `session/load` на нём стоил бы десятки мегабайт. Полоска в этом случае
     * становится кнопкой.
     */
    val manualReload: Boolean,
)

/** Зачем живёт страж соединения — от этого зависит, будить ли CPU. */
enum class KeeperMode {
    /** Нечего держать: соединения нет и хода нет. */
    NONE,

    /** Идёт ход, ждём разрешения или переподключения — можно держать CPU и радио. */
    ACTIVE,

    /** Дежурство: хода нет, но соединение настроено и его просят держать. */
    IDLE,
}

/**
 * Единственный владелец соединения и состояния.
 *
 * Активности тонкие: они только подписываются на потоки и дёргают методы.
 * Транскрипты живут здесь, поэтому поворот экрана или выход в список чата не
 * рвёт историю и не рвёт ход агента.
 */
class GooseConnection(private val app: Application) {

    private val prefs = (app as GooseApp).prefs
    private val notifications = (app as GooseApp).notifications

    /** Один scope на всё: события разбираются последовательно, порядок кусков сохраняется. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _link = MutableStateFlow(LinkInfo())
    val link: StateFlow<LinkInfo> = _link.asStateFlow()

    private val _sessions = MutableStateFlow<List<SessionInfo>>(emptyList())
    val sessions: StateFlow<List<SessionInfo>> = _sessions.asStateFlow()

    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    val busy: StateFlow<Set<String>> = _busy.asStateFlow()

    private val _pending = MutableStateFlow<PermissionRequest?>(null)
    val pending: StateFlow<PermissionRequest?> = _pending.asStateFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    private val _events = MutableSharedFlow<AcpEvent>(extraBufferCapacity = 2048)
    val events: SharedFlow<AcpEvent> = _events.asSharedFlow()

    private var client: AcpClient? = null
    private var transport: WebSocketTransport? = null
    private var collectJob: Job? = null

    private var keeperJob: Job? = null
    private var graceJob: Job? = null
    private var reconnectDeadlineJob: Job? = null
    private var heartbeatJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** Провалы heartbeat подряд: один — случайность, два — путь умер. */
    private var heartbeatFailures = 0

    /** Старт сервиса считаем удачным, пока система не сказала обратного. */
    private var keeperRunning = false

    /** Разрешение стража, перенесённое из настроек в поток: переключатель живёт в UI. */
    private val _keepAlive = MutableStateFlow(prefs.keepAlive)

    /** Какая подпись у уведомления стража — чтобы не дёргать startForeground на каждый чих. */
    private var keeperTextResShown = 0

    /** Открытый сейчас чат и флаг «его оборвало»: после reconnect историю надо подтянуть. */
    private var openSessionId: String? = null
    private var droppedWhileOpen = false

    private val transcripts = mutableMapOf<String, Transcript>()
    private val transcriptFlows = mutableMapOf<String, MutableStateFlow<List<ChatItem>>>()
    private val metas = mutableMapOf<String, SessionMeta>()
    private val metaFlows = mutableMapOf<String, MutableStateFlow<SessionMeta>>()

    /**
     * Черновик проигрываемой истории.
     *
     * `session/load` присылает историю пачкой уведомлений между `ReplayStarted`
     * и `ReplayFinished`. Раньше в этот момент живая лента очищалась и
     * наполнялась на глазах: на коротком чате это выглядело как мигание, а на
     * длинном — как «диалог загрузился не весь», потому что посреди проигрыша
     * пользователь видел пустоту или половину. Теперь история собирается в
     * отдельный [Transcript] и меняется одним движением, когда сервер досмотрел
     * до конца; при неудачной загрузке старая лента остаётся на экране.
     */
    /**
     * Сессии, чья история уже лежит в памяти. Нужна ровно одна проверка:
     * `session/load` на гиганте стоит десятки мегабайт, поэтому второй заход в
     * ту же сессию обязан быть пустым вызовом, а не второй загрузкой
     * (см. [ensureHistory]).
     */
    private val loaded = mutableSetOf<String>()

    private val staged = mutableMapOf<String, Transcript>()

    /**
     * Карточки, развернутые человеком, — по набору на сессию.
     *
     * Держим именно здесь, а не в [Transcript]: загрузка истории собирает новый
     * транскрипт и подменяет им прежнего, и намерение человека должно
     * пережить эту подмену. Тот же набор отдаётся черновику проигрыша, поэтому
     * развернутый ход рассуждений остаётся развернутым после автообновления из
     * полоски наблюдения, кнопки «Обновить» и reconnect после обрыва.
     */
    private val expandedCards = mutableMapOf<String, MutableSet<String>>()

    private fun expandedKeysOf(sessionId: String): MutableSet<String> =
        expandedCards.getOrPut(sessionId) { mutableSetOf() }

    /** Сколько записей в истории было на момент последней загрузки — база для опроса. */
    private val renderedCounts = mutableMapOf<String, Long>()

    /** Сессии, ход в которых запустил этот клиент: чужим активным ходом не считаются. */
    private val localRuns = mutableSetOf<String>()

    /** Открытый чат, за которым следим (пусто — экрана чата нет, опроса нет). */
    private var watchSessionId: String? = null
    private var watchJob: Job? = null

    /** Когда слежение в последний раз само перезагружало историю. */
    private var lastAutoReload = 0L

    /** Одна перезагрузка за раз: опрос и ручная кнопка не должны грузить вдвоём. */
    private var refreshing = false

    private val _watch = MutableStateFlow<WatchState?>(null)
    val watch: StateFlow<WatchState?> = _watch.asStateFlow()

    val agentInfo: Implementation? get() = _link.value.agent
    val capabilities: AgentCapabilities get() = _link.value.capabilities
    val isConnected: Boolean get() = _link.value.ready

    // --- жизненный цикл соединения ---------------------------------------

    fun ensureConnected() {
        // Стража и слежение за сетью заводим до ранних return: они должны
        // работать, даже когда конфигурации ещё нет (иначе первый ход после
        // настроек останется без присмотра, а смена Wi-Fi — без реакции).
        observeKeeper()
        observeNetwork()
        if (client != null) return
        if (!prefs.isConfigured) return
        val config = prefs.transport()
        if (config.wsUrl == null) return

        val ws = WebSocketTransport(config, scope)
        val acp = AcpClient(ws, scope)
        transport = ws
        client = acp
        collectJob = scope.launch { acp.events.collect { onEvent(it) } }
        scope.launch { acp.link.collect { _link.value = it } }
        scope.launch { acp.busy.collect { _busy.value = it } }
        acp.start()
    }

    /** Настройки поменялись — пересобираем транспорт целиком. */
    fun reconfigure() {
        scope.launch {
            stopInternal()
            ensureConnected()
        }
    }

    fun reconnectNow() {
        val current = client
        if (current == null) ensureConnected() else current.reconnect()
    }

    suspend fun disconnect() {
        stopInternal()
    }

    private suspend fun stopInternal() {
        collectJob?.cancel()
        collectJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        unregisterNetwork()
        client?.stop()
        client = null
        transport = null
        releaseKeeper()
        _link.value = LinkInfo()
        _sessions.value = emptyList()
        _busy.value = emptySet()
        _pending.value = null
        droppedWhileOpen = false
        // Слежение вешаем до самого конца: экран чата мог остаться открытым, и
        // после пересборки транспорта его надо поднять заново (это делает
        // обработчик Connected), а не ждать, пока пользователь сходит назад.
        watchJob?.cancel()
        watchJob = null
        _watch.value = null
        staged.clear()
        localRuns.clear()
        loaded.clear()
    }

    private fun requireClient(): AcpClient =
        client ?: throw AcpLocalException(app.getString(R.string.err_no_connection))

    // --- страж соединения --------------------------------------------------

    /**
     * Нужен ли foreground-сервис прямо сейчас.
     *
     * Публичный геттер — не дубль наблюдения ниже: его спрашивает сам
     * [GooseForegroundService] при перезапуске системой, чтобы не остаться
     * висеть с уведомлением, когда работа уже кончилась.
     */
    val keeperNeeded: Boolean get() = keeperMode() != KeeperMode.NONE

    /**
     * Зачем стражу жить: [KeeperMode.ACTIVE] — идёт ход, ждёт разрешения или
     * переподключение (тут можно держать CPU и радио), [KeeperMode.IDLE] —
     * соединения нет, но пользователь просил держать его включённым (тут CPU
     * будим только короткими импульсами, иначе телефон сядет за ночь).
     */
    fun keeperModeNow(): KeeperMode = keeperMode()

    private fun keeperMode(): KeeperMode = when {
        _busy.value.isNotEmpty() || _pending.value != null -> KeeperMode.ACTIVE
        _link.value.state == LinkState.RECONNECTING -> KeeperMode.ACTIVE
        _keepAlive.value && prefs.isConfigured -> KeeperMode.IDLE
        else -> KeeperMode.NONE
    }

    /** Подпись уведомления: честно говорим, что именно сейчас держит соединение. */
    fun keeperTextRes(): Int = when {
        _pending.value != null -> R.string.service_running_permission
        _busy.value.isNotEmpty() -> R.string.service_running_turn
        _link.value.state == LinkState.RECONNECTING -> R.string.service_running_reconnect
        else -> R.string.service_running_idle
    }

    /** Идемпотентно: подписка одна на всё время жизни соединения. */
    private fun observeKeeper() {
        if (keeperJob != null) return
        keeperJob = scope.launch {
            combine(_busy, _link, _pending, _keepAlive) { busy, link, permission, keepAlive ->
                when {
                    busy.isNotEmpty() || permission != null || link.state == LinkState.RECONNECTING ->
                        KeeperMode.ACTIVE
                    keepAlive && prefs.isConfigured -> KeeperMode.IDLE
                    else -> KeeperMode.NONE
                }
            }.collect { mode ->
                if (mode == KeeperMode.NONE) {
                    scheduleKeeperStop()
                } else {
                    graceJob?.cancel()
                    requestKeeper()
                    armReconnectDeadline()
                    startHeartbeat()
                }
            }
        }
    }

    /**
     * Стартуем стража.
     *
     * Android 12+ запрещает запускать foreground-сервис из фона, а EMUI способен
     * отказать и из окна; поэтому запуск под [runCatching]. Именно из-за этого
     * стража теперь поднимают не «когда понадобился», а при уходе с переднего
     * плана ([holdForBackground]) и на старте приложения — тогда система пускать
     * разрешает, и дальше сервис уже живёт сам.
     */
    private fun requestKeeper() {
        if (keeperRunning) {
            refreshKeeperNotification()
            return
        }
        keeperRunning = true
        keeperTextResShown = keeperTextRes()
        val intent = Intent(app, GooseForegroundService::class.java)
        runCatching { ContextCompat.startForegroundService(app, intent) }.onFailure {
            keeperRunning = false
        }
    }

    /**
     * Поднять стража перед уходом в фон.
     *
     * Момент выбран не случайно: `onActivityPreStopped` ещё считает приложение
     * передним, поэтому единственный легальный шанс заявить foreground-сервис
     * именно здесь. Если этого не сделать и потребность возникнет уже в фоне
     * (оборвало ход, пошла переподстановка), Android 12+ отказывает молча.
     */
    fun holdForBackground() {
        if (keeperNeeded) requestKeeper()
    }

    /**
     * Обновить подпись и режим стража, если они поменялись.
     *
     * Сервис уже foreground, поэтому достаточно [Context.startService] — он
     * просто вызовет onStartCommand, где сервис пересчитает уведомление и
     * lock'и. Дёргаем только на смену подписи, чтобы не гонять startForeground
     * на каждое мигание состояния.
     */
    private fun refreshKeeperNotification() {
        val text = keeperTextRes()
        if (text == keeperTextResShown) return
        keeperTextResShown = text
        val intent = Intent(app, GooseForegroundService::class.java)
        runCatching { app.startService(intent) }.onFailure {
            // Сервис к этому моменту уже мёртв (сняли вручную или снял EMUI).
            // Сбрасываем флаг, чтобы следующая попытка пошла через
            // startForegroundService.
            keeperRunning = false
        }
    }

    /**
     * Гасим стража с задержкой.
     *
     * Между ходами и во время коротких переподключений состояние «не нужен»
     * обычно длится секунду, а старт/стоп сервиса — это мигание уведомления и
     * потеря wake lock'а ровно там, где он ещё нужен. На переднем плане
     * ожидание минимальное: пользователю уведомление под ногами ни к чему.
     */
    private fun scheduleKeeperStop() {
        if (!keeperRunning) return
        val grace = if ((app as GooseApp).isForeground) STOP_GRACE_FOREGROUND_MS else STOP_GRACE_BACKGROUND_MS
        graceJob?.cancel()
        graceJob = scope.launch {
            delay(grace)
            if (!keeperNeeded) releaseKeeper()
        }
    }

    private fun releaseKeeper() {
        graceJob?.cancel()
        graceJob = null
        reconnectDeadlineJob?.cancel()
        reconnectDeadlineJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        if (!keeperRunning) return
        keeperRunning = false
        keeperTextResShown = 0
        runCatching {
            app.stopService(Intent(app, GooseForegroundService::class.java))
        }
    }

    /**
     * Переподключение без активного хода — отдельный случай: сервер может быть
     * выключен час, и будить процесс ради повторных попыток всё это время
     * значит сажать батарею. Поэтому удержания хватает только на окно
     * [RECONNECT_HOLD_MS]; ход или запрос разрешения продлевают стража сбросом
     * дедлайна.
     *
     * При включённом «держать соединение» дедлайн не ставится вовсе: страж и так
     * нужен постоянно, а в режиме [KeeperMode.IDLE] он CPU не будит.
     */
    private fun armReconnectDeadline() {
        reconnectDeadlineJob?.cancel()
        reconnectDeadlineJob = null
        if (_busy.value.isNotEmpty() || _pending.value != null) return
        if (_keepAlive.value && prefs.isConfigured) return
        reconnectDeadlineJob = scope.launch {
            delay(RECONNECT_HOLD_MS)
            if (_busy.value.isEmpty() && _pending.value == null) releaseKeeper()
        }
    }

    /** Переключатель «держать соединение» с экрана настроек. */
    fun setKeepAlive(enabled: Boolean) {
        prefs.keepAlive = enabled
        _keepAlive.value = enabled
    }

    /**
     * Кнопка «Остановить» в уведомлении стража.
     *
     * Гасим именно намерение держать соединение, а не только сервис: иначе
     * [observeKeeper] на же следующем мигании состояния поднимет стража обратно,
     * и кнопка будет выглядеть сломанной. Ход агента при этом стража всё равно
     * получит — он нужен, чтобы ответ дожил до конца, но дежурство выключено.
     */
    fun dismissByUser() {
        prefs.keepAlive = false
        _keepAlive.value = false
        releaseKeeper()
    }

    /**
     * Стража сняли не мы: EMUI, «свайп уведомления» или система.
     *
     * Без внешнего сигнала [keeperRunning] остался бы true, и
     * [refreshKeeperNotification] вместо нового запуска ушёл бы в
     * `startService` уже мёртвому сервису. Сбрасываем флаг — следующая
     * потребность поднимет стража через `startForegroundService`.
     */
    fun keeperStoppedBySystem() {
        if (!keeperRunning) return
        keeperRunning = false
        keeperTextResShown = 0
        if (keeperNeeded) {
            // Не сейчас: окно для запуска foreground-сервиса может быть закрыто.
            scope.launch {
                delay(RETRY_KEEPER_MS)
                if (keeperNeeded) requestKeeper()
            }
        }
    }

    // --- heartbeat и сеть ---------------------------------------------------

    /**
     * Периодическая проверка пути до сервера.
     *
     * Пока живёт страж, раз в [HEARTBEAT_MS] уходим на GET `/status` и заодно
     * даём радио и сокету работу. Смысл не в «поддержании», а в детекте: сокет,
     * открытый через пропавший маршрут (перезагрузили роутер, упал VPN),
     * выглядит живым, пока OkHttp не устанет ждать pong. Два провала подряд —
     * выбрасываем сокет и поднимаем новый.
     */
    private fun startHeartbeat() {
        if (heartbeatJob != null) return
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(HEARTBEAT_MS)
                heartbeatOnce()
            }
        }
    }

    /**
     * Один виток проверки. Вызывается и таймером, и будильником стража
     * ([onWakePulse]) — в doze таймер не звенит, а будильник звенит.
     */
    private suspend fun heartbeatOnce() {
        if (!keeperRunning) return
        val ws = transport ?: return
        val ok = ws.probe()
        heartbeatFailures = if (ok) 0 else heartbeatFailures + 1
        if (heartbeatFailures < HEARTBEAT_FAILURES) return
        heartbeatFailures = 0
        if (_link.value.state == LinkState.OPEN) {
            // Состояние говорит «открыто», а сервер не отвечает: зомби.
            runCatching { ws.restart() }
        } else {
            ws.poke()
        }
    }

    /** Сигнал от будильника стража: проснулись — проверьте соединение. */
    fun onWakePulse() {
        scope.launch { heartbeatOnce() }
    }

    /**
     * Сеть менялась (появилась, пропала, сменился маршрутизируемый интерфейс,
     * поднялся или упал VPN).
     *
     * Без этого соединение «оживает» само: сокет привязан к исчезнувшему
     * маршруту и висит, пока пинг не исчерпает терпение, а backoff к тому
     * моменту уже нарос. Поэтому на потерю — выбрасываем сокет сразу, на
     * появление — не ждём backoff.
     */
    private fun observeNetwork() {
        if (networkCallback != null) return
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch { revive(force = false) }
            }

            override fun onLost(network: Network) {
                scope.launch { revive(force = true) }
            }

            override fun onUnavailable() {
                scope.launch { revive(force = false) }
            }
        }
        // Разрешение ACCESS_NETWORK_STATE в манифесте; если система всё же
        // откажет — просто остаёмся на прежнем поведении с backoff.
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
    }

    /** Отписаться от сети — на остановке соединения. */
    private fun unregisterNetwork() {
        val handle = networkCallback ?: return
        networkCallback = null
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { manager.unregisterNetworkCallback(handle) }
    }

    /**
     * Переподключиться без ожидания backoff.
     *
     * [force] true — сокет точно с глупого маршрута, его надо выбросить, даже
     * если выглядит открытым. Вызывается ещё и с разблокировки экрана: человек
     * открывает телефон и хочет увидеть ответ, а не ждать, пока OkHttp заметит
     * смерть пира.
     */
    fun revive(force: Boolean = false) {
        val ws = transport
        if (ws == null) {
            if (prefs.isConfigured) ensureConnected()
            return
        }
        if (force && _link.value.state == LinkState.OPEN) {
            scope.launch { runCatching { ws.restart() } }
        } else {
            ws.poke()
        }
    }

    // --- события ----------------------------------------------------------

    private fun onEvent(event: AcpEvent) {
        when (event) {
            is AcpEvent.Connected -> scope.launch {
                runCatching { refreshSessions() }
                reloadAfterDrop()
                // Экран чата мог пережить обрыв — возвращаем ему слежение.
                watchSessionId?.let { attach(it) }
            }

            is AcpEvent.ReplayStarted ->
                // Живую ленту не трогаем: история собирается в черновик и
                // подменяет её одним движением на ReplayFinished. Черновику
                // отдаём набор развернутых карточек этой сессии — иначе каждая
                // перезагрузка сворачивала бы то, что человек развернул сам.
                staged[event.sessionId] = Transcript().apply {
                    replaying = true
                    expandedKeys = expandedKeysOf(event.sessionId)
                }

            is AcpEvent.ReplayFinished -> {
                val draft = staged.remove(event.sessionId)
                val feed = transcript(event.sessionId)
                when {
                    draft == null -> {
                        // Проигрывания не было (или оно не дошло): обычная доводка стрима.
                        val changed = feed.finishStreaming()
                        feed.replaying = false
                        if (changed) publish(event.sessionId)
                    }

                    event.aborted -> {
                        // Самое опасное место: куски истории прилетают отдельными
                        // уведомлениями, и к моменту обрыва черновик выглядит готовым
                        // — просто в нём нет хвоста. Подменить им то, что человек уже
                        // видел, значило бы «диалог загрузился не весь». Поэтому
                        // черновик выбрасываем, ленту оставляем, а сессию помечаем
                        // незагруженной: [ensureHistory] попробует ещё раз.
                        loaded.remove(event.sessionId)
                        val changed = feed.finishStreaming()
                        feed.replaying = false
                        if (changed) publish(event.sessionId)
                    }

                    else -> {
                        draft.finishStreaming()
                        draft.replaying = false
                        transcripts[event.sessionId] = draft
                        loaded.add(event.sessionId)
                        publish(event.sessionId)
                    }
                }
            }

            is AcpEvent.SessionUpdate -> applyUpdate(event.update)

            is AcpEvent.PermissionNeeded -> onPermission(event.request)

            is AcpEvent.TurnEnded -> {
                if (transcript(event.sessionId).finishStreaming()) publish(event.sessionId)
                if (event.reason == StopReason.REFUSAL) {
                    transcript(event.sessionId).addError(app.getString(R.string.turn_refusal))
                    publish(event.sessionId)
                }
                endLocalRun(event.sessionId)
                notifyTurn(event.sessionId, failed = false, detail = null)
            }

            is AcpEvent.TurnFailed -> {
                transcript(event.sessionId).addError(event.message)
                publish(event.sessionId)
                endLocalRun(event.sessionId)
                notifyTurn(event.sessionId, failed = true, detail = event.message)
            }

            is AcpEvent.Disconnected -> {
                _pending.value = null
                // Что лежало в ленте, больше не считается полным: на сервере за
                // время обрыва могло дописаться. Отдаём долг обратно — экран чата
                // попросит историю заново, когда связь станет ready.
                loaded.clear()
                droppedWhileOpen = openSessionId != null
                // Если в момент обрыва шёл ход, о нём скажет sendMessage: висящий
                // prompt падает с тем же_reason и сам ложит ошибку в транскрипт.
                // Здесь жалуемся только когда жаловаться больше некому — иначе
                // получили бы два одинаковых красных блока.
                if (event.fatal && _busy.value.isEmpty()) _errors.tryEmit(explainDrop(event.reason))
            }

            is AcpEvent.Verbose -> Unit
            is AcpEvent.TurnStarted -> Unit
        }
        _events.tryEmit(event)
    }

    private fun applyUpdate(update: Update) {
        val sessionId = update.sessionId
        when (update) {
            is Update.Modes -> updateMeta(sessionId) { it.copy(modes = mergeModes(it.modes, update.modes)) }
            is Update.ConfigOptions -> updateMeta(sessionId) {
                it.copy(configOptions = mergeConfigOptions(it.configOptions, update.options, null, null))
            }
            is Update.Commands -> updateMeta(sessionId) { it.copy(commands = update.commands) }
            is Update.TokenUsage -> updateMeta(sessionId) { it.copy(usage = update.usage) }
            is Update.Info -> {
                updateMeta(sessionId) {
                    it.copy(
                        title = update.title?.takeIf { t -> t.isNotBlank() } ?: it.title,
                        updatedAt = update.updatedAt ?: it.updatedAt,
                    )
                }
                touchSession(sessionId, update.title, update.updatedAt)
            }
            else -> Unit
        }
        if (sink(sessionId).apply(update)) publish(sessionId)
    }

    private fun onPermission(request: PermissionRequest) {
        if (prefs.autoApprove) {
            val allow = request.option(PermissionKind.ALLOW_ONCE)
                ?: request.option(PermissionKind.ALLOW_ALWAYS)
                ?: request.options.firstOrNull { it.kind.isAllow }
            if (allow != null) {
                client?.answerPermission(request.requestId, allow.id)
                return
            }
        }
        _pending.value = request
        notifyTurn(request.sessionId, failed = false, detail = request.title)
    }

    private fun notifyTurn(sessionId: String, failed: Boolean, detail: String?) {
        if ((app as GooseApp).isForeground) return
        notifications.notifyDone(sessionId, metas[sessionId]?.title, failed, detail)
    }

    // --- транскрипты и метаданные ----------------------------------------

    fun transcript(sessionId: String): Transcript = transcripts.getOrPut(sessionId) {
        Transcript().apply { expandedKeys = expandedKeysOf(sessionId) }
    }

    fun transcriptFlow(sessionId: String): StateFlow<List<ChatItem>> =
        transcriptFlows.getOrPut(sessionId) { MutableStateFlow(transcript(sessionId).snapshot()) }

    fun metaFlow(sessionId: String): StateFlow<SessionMeta> =
        metaFlows.getOrPut(sessionId) { MutableStateFlow(metas[sessionId] ?: SessionMeta()) }

    /**
     * Куда класть прибывающее обновление: в черновик проигрываемой истории,
     * если `session/load` идёт, иначе в живую ленту.
     */
    private fun sink(sessionId: String): Transcript = staged[sessionId] ?: transcript(sessionId)

    private fun publish(sessionId: String) {
        // Посреди проигрывания ленту на экране не меняем: пусть остаётся
        // прежняя, полная версия. Новая встанет одной заменой в ReplayFinished.
        // Заодно это снимает главную цену загрузки: `snapshot()` копирует весь
        // список, а уведомлений в длинном чате десятки тысяч — копировать его
        // на каждое значило бы O(n²) и гарантированный ANR на телефоне.
        if (staged.containsKey(sessionId)) return
        transcriptFlows[sessionId]?.value = transcript(sessionId).snapshot()
    }

    /** Пользователь развернул/свернул карточку thought или tool. */
    fun toggleItem(sessionId: String, itemId: String) {
        if (transcript(sessionId).toggleExpanded(itemId)) publish(sessionId)
    }

    /** Служебная строка в ленте (например, «Остановлено»). */
    fun notice(sessionId: String, text: String) {
        transcript(sessionId).addNotice(text)
        publish(sessionId)
    }

    private fun updateMeta(sessionId: String, block: (SessionMeta) -> SessionMeta) {
        val next = block(metas[sessionId] ?: SessionMeta())
        metas[sessionId] = next
        metaFlows[sessionId]?.value = next
    }

    private fun mergeModes(old: ModesInfo?, incoming: ModesInfo): ModesInfo {
        val available = incoming.availableModes.ifEmpty { old?.availableModes ?: emptyList() }
        val current = incoming.currentModeId.ifBlank { old?.currentModeId.orEmpty() }
        return ModesInfo(current, available)
    }

    /**
     * Взять имя чата из кэша `session/list`, если своего имени у метаданных нет.
     *
     * Goose отдаёт название только в двух местах: полем `title` в `session/list`
     * и уведомлением `session_info_update`, которое сервер шлёт по своему
     * усмотрению. Ни `session/new`, ни `session/load` поля `title` не содержат
     * (проверено зондом 23.12.2026: ключи ответа загрузки — `_meta`,
     * `configOptions`, `modes`; в `_meta` лежат результаты расширений).
     *
     * Живое имя из уведомления важнее кэша списка — оно могло сменить имя,
     * которое мы уже видели, поэтому существующее не перетираем.
     */
    private fun adoptTitle(sessionId: String) {
        if (!metas[sessionId]?.title.isNullOrBlank()) return
        val info = _sessions.value.firstOrNull { it.sessionId == sessionId } ?: return
        val title = info.title?.takeIf { it.isNotBlank() } ?: return
        updateMeta(sessionId) { it.copy(title = title, updatedAt = info.updatedAt ?: it.updatedAt) }
    }

    /**
     * Дождаться имени для чата, у которого его ещё нет.
     *
     * Нужна потому, что goose генерирует название после первого хода, а
     * уведомлением делится не всегда: живой прогон показал `session_info_update`
     * и с готовым `title`, и пустой (только `_meta.goose.activeRunId`). Без
     * добора из списка свежий чат оставался бы безымянным, пока пользователь не
     * зайдёт на экран сессий, — а там имя уже есть.
     *
     * Ошибку листа глотаем: сервер без `session/list` не обязан его поддерживать,
     * а отсутствие имени — не повод жаловаться посреди готового ответа.
     */
    private suspend fun fetchTitle(sessionId: String) {
        val acp = client ?: return
        if (!acp.capabilities.canList) return
        runCatching { refreshSessions() }.onSuccess { adoptTitle(sessionId) }
    }

    private fun touchSession(sessionId: String, title: String?, updatedAt: String?) {
        val list = _sessions.value.toMutableList()
        val index = list.indexOfFirst { it.sessionId == sessionId }
        if (index < 0) return
        val old = list[index]
        list[index] = old.copy(
            title = title?.takeIf { it.isNotBlank() } ?: old.title,
            updatedAt = updatedAt ?: old.updatedAt,
        )
        _sessions.value = list.sortedWith(isoNewestFirst)
    }

    // --- операции ---------------------------------------------------------

    suspend fun refreshSessions(): Result<List<SessionInfo>> = runCatching {
        val acp = requireClient()
        // Goose отвечает method-not-found, если листалки нет; лучше сказать это
        // словами, чем показывать внутренний текст ошибки протокола.
        if (acp.capabilities.canList.not()) throw AcpLocalException(app.getString(R.string.err_no_sessions))
        // `session/list` отдаёт по одной странице и курсор продолжения. За курсор
        // раньше не ходили, и на длинном списке это выглядело как «телефон не
        // показывает часть чатов»: вверху были свежие, а всё за страницей — нет.
        // Ключ — идентификатор сессии: при пересечении страниц дубль не удвоил бы
        // список.
        val collected = LinkedHashMap<String, SessionInfo>()
        var cursor: String? = null
        var pages = 0
        while (pages < SESSION_PAGES_MAX) {
            pages++
            // Клиента берём заново: между страницами есть точки suspending, и за
            // это время транспорт мог переподключиться на другого клиента.
            val page = requireClient().listSessions(cursor = cursor)
            page.sessions.forEach { collected[it.sessionId] = it }
            // Курсор тот же, что отправили, — сервер топчется на месте, и
            // следующий круг был бы бесконечным.
            val next = page.nextCursor?.takeIf { it.isNotBlank() && it != cursor } ?: break
            cursor = next
        }
        val merged = collected.values.map { info ->
            val meta = metas[info.sessionId]
            info.copy(
                title = info.title ?: meta?.title,
                updatedAt = info.updatedAt ?: meta?.updatedAt,
            )
        }.sortedWith(isoNewestFirst)
        _sessions.value = merged
        merged
    }

    suspend fun createSession(): Result<String> = runCatching {
        val cwd = prefs.workdir.ifBlank { DEFAULT_CWD }
        val snapshot = requireClient().newSession(cwd)
        updateMeta(snapshot.sessionId) {
            it.copy(
                modes = snapshot.modes ?: it.modes,
                configOptions = snapshot.configOptions,
                cwd = cwd,
            )
        }
        prefs.lastSessionId = snapshot.sessionId
        val fresh = SessionInfo(snapshot.sessionId, cwd, null, null)
        _sessions.value = listOf(fresh) + _sessions.value.filterNot { it.sessionId == fresh.sessionId }
        snapshot.sessionId
    }.recoverCatching { throw explainDirError(it) }

    /**
     * Экрану чата нужна эта история — загрузить, если её ещё нет.
     *
     * Единственный вход в загрузку, и он не держит корутину активности:
     * загрузка идёт в скоупе соединения. Разница видна ровно там, где был баг —
     * на повороте экрана или уходе в фон посреди загрузки. `session/load` на
     * длинном чате идёт секунды, и убитая вместе с активностью корутина
     * оставляла человека перед лентой, остановившейся на середине, а
     * переспросить её было уже некому. Теперь поворот ни на что не влияет:
     * проигрыш доходит до конца, и лента подменится, даже если чат закрыли.
     *
     * Для уже загруженной сессии вызов ничего не делает — история в памяти.
     */
    fun ensureHistory(sessionId: String) {
        if (sessionId in loaded || refreshing) return
        if (client == null) return
        scope.launch {
            runCatching { loadHistory(sessionId) }
                .onFailure { _errors.tryEmit(explainDrop(it.displayMessage())) }
        }
    }

    /**
     * Собственно загрузка истории: `session/load` и эталон её длины.
     *
     * Одна загрузка за раз. На длинном чате это десятки мегабайт, а запросов на
     * загрузку теперь несколько: экран чата, reconnect после обрыва и слежение
     * за чужим ходом. Два параллельных проигрыша одной сессии означали бы два
     * черновика, и на экран встал бы тот, что закончился последним, — то есть
     * как повезёт. Поэтому вторая загрузка просто не начинается.
     */
    private suspend fun loadHistory(sessionId: String) {
        if (refreshing) return
        refreshing = true
        try {
            val acp = requireClient()
            // Имя чата достаём до загрузки: `session/load` его не возвращает, зато
            // `session/list` содержит (см. [adoptTitle]). Если кэш пуст — а так
            // бывает при прямом входе в чат после перезапуска, минуя экран
            // сессий, — список тянется один раз здесь. Без этого в заголовке
            // оставался бы идентификатор, который у goose выглядит как дата.
            if (metas[sessionId]?.title.isNullOrBlank() &&
                _sessions.value.firstOrNull { it.sessionId == sessionId }?.title.isNullOrBlank() &&
                acp.capabilities.canList
            ) {
                runCatching { refreshSessions() }
            }
            val cached = _sessions.value.firstOrNull { it.sessionId == sessionId }?.cwd?.takeIf { it.isNotBlank() }
            // Каталог сессии живёт на сервере, и кэш на телефоне может устареть:
            // директорию сменили из другого клиента или самим goose. Грузить историю
            // с чужим каталогом — значит продолжить чат не там, где он начинался,
            // поэтому когда своего значения нет, спрашиваем сервер. Старый сервер
            // метода не знает — тогда остаёмся на пути по умолчанию.
            val probed = if (cached != null) null else runCatching { acp.sessionWorkingDir(sessionId) }.getOrNull()
            val cwd = cached ?: probed ?: prefs.workdir.ifBlank { DEFAULT_CWD }
            // Клиента берём заново: между проверкой возможности листа и загрузкой
            // есть точка suspending, и за это время транспорт мог переподключиться.
            val snapshot = requireClient().loadSession(sessionId, cwd)
            openSessionId = sessionId
            droppedWhileOpen = false
            adoptTitle(sessionId)
            updateMeta(sessionId) {
                it.copy(
                    modes = snapshot.modes ?: it.modes,
                    configOptions = snapshot.configOptions.ifEmpty { it.configOptions },
                    cwd = cwd,
                )
            }
            prefs.lastSessionId = sessionId
            rememberBaseline(sessionId)
        } finally {
            // Если проигрывание оборвалось на середине — таймаут, обрыв связи,
            // смена транспорта — черновик никуда бы не делся и блокировал и
            // publish(), и приём обновлений: чат замер бы до следующей загрузки.
            staged.remove(sessionId)
            refreshing = false
        }
    }

    /**
     * Записать эталон: сколько записей в истории у этой сессии по мнению
     * сервера прямо сейчас. С ним слежение отличает «приросло» от «как было».
     *
     * Сервер без `_goose/unstable/session/info` ответа не даёт — эталон
     * снимается, и автоперезагрузка для такой сессии не работает (следить всё
     * равно не за чем: узнать о чужих записях неоткуда).
     */
    private suspend fun rememberBaseline(sessionId: String) {
        val count = runCatching { client?.sessionSignals(sessionId)?.messageCount }.getOrNull()
        if (count == null) renderedCounts.remove(sessionId) else renderedCounts[sessionId] = count
    }

    /**
     * Подтянуть открытый чат после обрыва.
     *
     * Без этого reconnect выглядит починкой, а пользователь видит оборванный
     * ответ навсегда: транспорт поднялся, сессии обновились, но транскрипт
     * открытого чата никто не перезапрашивал. Agent тем временем дописывает ход
     * на сервере — `session/load` возвращает историю заново (рамки
     * ReplayStarted/ReplayFinished собирают её в черновик и подменяют ленту), а
     * дальнейшие обновления приходят уже в эту подписку, то есть ответ
     * дорисовывается на глазах.
     *
     * Только после обрыва, не на каждом рукопожатии: на первом подключении чат
     * открывает активность, и грузить его дважды — просто лишняя трафик.
     */
    private suspend fun reloadAfterDrop() {
        val sessionId = openSessionId ?: return
        if (!droppedWhileOpen) return
        droppedWhileOpen = false
        runCatching { loadHistory(sessionId) }
    }

    // --- слежение за чужим ходом -----------------------------------------

    /**
     * Экран чата показался — начинаем следить за сессией.
     *
     * Goose не рассылает ход сессии второму подключению: живой прогон показал,
     * что клиент, открывший ту же сессию через `session/load`, не получил ни
     * одного `session/update`, пока первый стримил ответ. Значит про задачу,
     * запущенную на ПК, можно только спрашивать — и спрашиваем ровно пока чат у
     * человека перед глазами. В фоне будить радио ради чужой работы незачем.
     */
    fun attach(sessionId: String) {
        watchSessionId = sessionId
        if (_watch.value?.sessionId != sessionId) {
            _watch.value = WatchState(
                sessionId = sessionId,
                remoteRunning = false,
                messages = renderedCounts[sessionId],
                manualReload = false,
            )
        }
        if (watchJob?.isActive == true) return
        watchJob = scope.launch { watchLoop(sessionId) }
    }

    /** Экрана чата нет — опрос останавливаем, полоску убираем. */
    fun detach() {
        watchSessionId = null
        watchJob?.cancel()
        watchJob = null
        _watch.value = null
    }

    /**
     * Ритм слежения.
     *
     * Пока на сервере идёт чужой ход — каждые 4 с: это уже не «когда-нибудь
     * позже», а прогресс, близкий к тому, что видит человек за ПК. В покое — раз
     * в 25 с: заметить дописанный кем-то диалог этого хватает, а трафик почти
     * нулевой (один запрос — примерно килобайт).
     */
    private suspend fun watchLoop(sessionId: String) {
        var first = true
        while (true) {
            delay(
                when {
                    first -> WATCH_FIRST_MS
                    _watch.value?.remoteRunning == true -> WATCH_ACTIVE_MS
                    else -> WATCH_IDLE_MS
                },
            )
            first = false
            if (watchSessionId != sessionId) return
            checkForNewer(sessionId, force = false)
        }
    }

    /**
     * Один шаг слежения: спросить сервер и решить, что показать над полем ввода.
     *
     * Историю перезагружаем не всегда, а только когда это безопасно:
     *  - загрузка уже идёт — опрос и ручная кнопка не должны грузить вдвоём;
     *  - ход запущен отсюда — `session/load` на середине собственного ответа
     *    подменил бы ленту, и строчка, которая печатается сейчас, исчезла бы;
     *  - история больше [AUTO_RELOAD_MAX_MESSAGES] строк — тянуть десятки
     *    мегабайт по расписанию телефон не обязан, поэтому полоска становится
     *    кнопкой «Обновить», и решение остаётся за человеком.
     */
    private suspend fun checkForNewer(sessionId: String, force: Boolean) {
        if (refreshing || _link.value.ready.not()) return
        val acp = client ?: return
        // Свой ход — только сверяем эталон, ленту не трогаем.
        if (force.not() && (sessionId in localRuns || sessionId in _busy.value)) return
        val signals = try {
            acp.sessionSignals(sessionId)
        } catch (error: AcpRemoteException) {
            if (error.code == RpcCodes.METHOD_NOT_FOUND) {
                // Старый сервер: `_goose/unstable/session/info` в нём нет. Это не
                // временная неполадка, и каждые несколько секунд тыкать в него
                // смысла нет — замолкаем до следующего открытия чата.
                watchJob?.cancel()
                _watch.value = null
            }
            null
        } ?: return
        val running = signals.activeRunId != null && sessionId !in localRuns
        val count = signals.messageCount
        val seen = renderedCounts[sessionId]
        val changed = count != null && seen != null && count != seen
        val oversized = count != null && count > AUTO_RELOAD_MAX_MESSAGES
        // Во время чужого хода записей прибывает каждую секунду, и «приросло»
        // стало бы правдой на каждом шаге опроса: получился бы цикл из перезагрузок
        // всего диалога каждые 4 с. Порог по времени держит загрузку в разумных
        // рамках — индикатор при этом остаётся живым, он от этого же ответа.
        val throttled = SystemClock.elapsedRealtime() - lastAutoReload < AUTO_RELOAD_MIN_MS
        when {
            force -> loadHistory(sessionId)
            seen == null && count != null ->
                // Эталона нет — сервер молчал в момент загрузки. Ловим его молча:
                // иначе следующее сравнение посчитал бы приростом всё подряд.
                renderedCounts[sessionId] = count
            changed.not() -> Unit
            oversized || throttled -> Unit
            else -> {
                lastAutoReload = SystemClock.elapsedRealtime()
                loadHistory(sessionId)
            }
        }
        val next = when {
            running -> WatchState(sessionId, true, count, manualReload = oversized)
            changed && oversized -> WatchState(sessionId, false, count, manualReload = true)
            else -> null
        }
        if (_watch.value != next) _watch.value = next
    }

    /**
     * Кнопка «Обновить» на полоске. Ручную загрузку размером не ограничиваем:
     * человек сам решил, что ждать неприемлемо, и он же заплатит за это трафиком.
     */
    fun reloadNow() {
        val sessionId = watchSessionId ?: _watch.value?.sessionId ?: return
        scope.launch {
            runCatching { loadHistory(sessionId) }
                .onFailure { _errors.tryEmit(explainDrop(it.displayMessage())) }
            if (watchSessionId == sessionId) _watch.value = null
        }
    }

    /**
     * Остановить задачу, запущенную в другом клиенте.
     *
     * `session/cancel` — уведомление, и чужой ход оно тоже снимает: в живом
     * прогоне второй клиент отменил задачу первого, и тот получил
     * `stopReason: cancelled`. Решать тут человеку: молча отменять чужую
     * работу клиент не имеет права, поэтому это кнопка, а не автомат.
     */
    fun stopRemoteRun() {
        val sessionId = watchSessionId ?: return
        val acp = client ?: return
        notice(sessionId, app.getString(R.string.watch_stop_notice))
        scope.launch { runCatching { acp.cancel(sessionId) } }
    }

    /**
     * Собственный ход закончился: разжимаем замок и сверяем эталон длины
     * истории.
     *
     * Без сверки следующий шаг слежения увидел бы, что записей на сервере стало
     * больше, и потянул бы весь диалог заново — ровно в тот момент, когда
     * пользователь только что получил ответ.
     */
    private fun endLocalRun(sessionId: String) {
        localRuns.remove(sessionId)
        if (renderedCounts.containsKey(sessionId).not()) return
        scope.launch { syncBaseline(sessionId) }
    }

    /**
     * Эталон после своего хода: спрашиваем до трёх раз и останавливаемся, когда
     * два ответа подряд совпали.
     *
     * Повтор нужен потому, что сервер может дописать последние строки истории
     * на полсекунды позже, чем закрыть ход, а заниченный эталон стоит лишней
     * перезагрузки всего чата.
     *
     * Значение берётся ровно то, что ответил сервер, — не максимум из виденного.
     * Правка своего сообщения укорачивает историю на сервере (мы откатываем её
     * через `conversation/truncate`), и максимум застыл бы выше реальности:
     * слежение вечно считало бы это расхождением и тянуло бы диалог заново.
     */
    private suspend fun syncBaseline(sessionId: String) {
        var previous: Long? = null
        repeat(3) { attempt ->
            if (attempt > 0) delay(BASELINE_RETRY_MS)
            val count = runCatching { client?.sessionSignals(sessionId)?.messageCount }.getOrNull() ?: return
            if (previous == count) return
            previous = count
            renderedCounts[sessionId] = count
        }
    }

    suspend fun deleteSession(sessionId: String): Result<Unit> = runCatching {
        requireClient().deleteSession(sessionId)
        transcripts.remove(sessionId)
        transcriptFlows.remove(sessionId)
        metas.remove(sessionId)
        metaFlows.remove(sessionId)
        if (openSessionId == sessionId) openSessionId = null
        staged.remove(sessionId)
        loaded.remove(sessionId)
        renderedCounts.remove(sessionId)
        localRuns.remove(sessionId)
        expandedCards.remove(sessionId)
        if (watchSessionId == sessionId) detach()
        _sessions.value = _sessions.value.filterNot { it.sessionId == sessionId }
    }

    /**
     * Отправляет ход. [attachments] могут быть картинками и текстовыми файлами:
     * первые уходят отдельными image-блоками, вторые вклеиваются в текст.
     *
     * Пустой текст с вложением — законный ход («что на картинке?» без пояснений),
     * поэтому проверка на пустоту учитывает оба источника.
     *
     * [edited] — это правка прежнего сообщения: лента помечает её «изменено».
     */
    fun sendMessage(
        sessionId: String,
        text: String,
        attachments: List<Attachment> = emptyList(),
        edited: Boolean = false,
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() && attachments.isEmpty()) return
        // Момент отправки — почти всегда открытое окно, то есть единственная
        // гарантированно легальная возможность поднять foreground-сервис.
        // Поднимаем его заранее: если дождаться _busy, событие придёт на
        // миллисекунды позже и система вправе отказать уже из-за фона.
        requestKeeper()
        val files = attachments.filter { it.kind == AttachmentKind.TEXT }
        val images = attachments.filter { it.kind == AttachmentKind.IMAGE }
            .map { PromptImage(it.payload, it.mimeType) }
        transcript(sessionId).addUserText(trimmed, attachments, edited)
        publish(sessionId)
        prefs.lastSessionId = sessionId
        val acp = client
        if (acp == null) {
            failTurn(sessionId, app.getString(R.string.err_no_connection))
            return
        }
        val blocks = AcpClient.blocksOf(composePromptText(trimmed, files), images)
        // Ход отсюда: слежение за этой сессией должно молчать, пока ответ
        // печатается, иначе плановая перезагрузка истории затёрла бы строку,
        // которую пользователь читает в этот момент (см. [checkForNewer]).
        localRuns.add(sessionId)
        scope.launch {
            val outcome = runCatching { acp.prompt(sessionId, blocks) }
            if (transcript(sessionId).finishStreaming()) publish(sessionId)
            outcome.onFailure { error ->
                localRuns.remove(sessionId)
                failTurn(sessionId, explainDrop(error.displayMessage()))
            }
            // Название нового чата goose придумывает во время первого хода, но
            // делится им не всегда уведомлением — добираем из session/list, пока
            // пользователь ещё смотрит на этот экран (см. [fetchTitle]).
            if (outcome.isSuccess && metas[sessionId]?.title.isNullOrBlank()) fetchTitle(sessionId)
        }
    }

    /**
     * Правка своего сообщения: откатить чат к нему и отправить исправленный текст.
     *
     * Соблазн «просто отправить ещё раз» не работает: сервер держит историю, и
     * агент отвечал бы, помня и прежнюю версию вопроса, и весь хвост ниже него.
     * Поэтому сначала `_goose/unstable/session/conversation/truncate`, и лишь
     * когда сервер согласился откатывать — режем ленту у себя и отправляем.
     * Порядок важен: при отказе остаётся честная картина (старый хвост на месте,
     * правка ушла новым сообщением), а не лента, потерявшая то, чего сервер не
     * забывал.
     *
     * Отметку для отката ищем не на глаз: goose принимает `truncateFrom` в тех же
     * unix-секундах, что лежат в поле `created` каждой записи истории, а
     * служебные `<turn-context>…` помечены `userVisible = false`, и в ленте их
     * нет. Значит k-е сообщение пользователя в ленте — это k-я видимая запись в
     * истории. Текст сверяем дословно (с вклеенными файлами, как мы их и
     * отправляли): не совпало — значит лента и сервер разошлись, и резать чужой
     * момент опаснее, чем честно сказать об этом.
     */
    fun editMessage(sessionId: String, itemId: String, newText: String) {
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return
        val feed = transcript(sessionId)
        val original = feed.itemById(itemId)
        if (original == null || original.kind != ItemKind.USER) return
        val userIndex = feed.userIndexOf(itemId)
        val acp = client
        if (acp == null || userIndex < 0) {
            failTurn(sessionId, app.getString(R.string.err_no_connection))
            return
        }
        if (sessionId in _busy.value) {
            notice(sessionId, app.getString(R.string.edit_wait_turn))
            return
        }
        val expected = composePromptText(
            original.text,
            original.attachments.filter { it.kind == AttachmentKind.TEXT },
        )
        val attachments = original.attachments
        scope.launch {
            val mark = runCatching { acp.userMessageMarks(sessionId) }
                .getOrNull()
                ?.getOrNull(userIndex)
                ?.takeIf { it.text.trim() == expected.trim() }
            val rewound = mark != null &&
                runCatching { acp.truncateConversation(sessionId, mark.createdAt) }.isSuccess
            if (rewound) {
                feed.cutFromUserMessage(itemId)
                publish(sessionId)
            } else {
                notice(sessionId, app.getString(R.string.edit_history_kept))
            }
            sendMessage(sessionId, trimmed, attachments, edited = true)
        }
    }

    fun cancelTurn(sessionId: String) {
        val acp = client ?: return
        scope.launch { runCatching { acp.cancel(sessionId) } }
    }

    fun answerPermission(optionId: String?) {
        val request = _pending.value ?: return
        _pending.value = null
        client?.answerPermission(request.requestId, optionId)
    }

    suspend fun chooseMode(sessionId: String, modeId: String): Result<Unit> = runCatching {
        requireClient().setMode(sessionId, modeId)
        updateMeta(sessionId) { old ->
            old.copy(modes = old.modes?.copy(currentModeId = modeId) ?: ModesInfo(modeId, emptyList()))
        }
    }

    /**
     * Выбор select-настройки — там живёт модель и провайдер.
     *
     * Ответ goose содержит полный свежий список configOptions, и мы применяем
     * именно его, а не подкрашиваем старое значение: смена provider каскадно
     * перечисляет модели, и оптимистичный copy оставил бы в списке прошлые модели.
     *
     * Возвращаем значение, которое сервер подтвердил в ответе (или null, если
     * списка не было): goose вправе НЕ применить настройку — например, провайдер
     * без ключа он молча оставляет прежним (проверено живым прогоном), и честный
     * ответ важнее зелёного «изменено».
     */
    suspend fun chooseConfigOption(sessionId: String, configId: String, value: String): Result<String?> = runCatching {
        val fresh = requireClient().setConfigOption(sessionId, configId, value)
        updateMeta(sessionId) { old ->
            old.copy(configOptions = mergeConfigOptions(old.configOptions, fresh, configId, value))
        }
        fresh.firstOrNull { it.id == configId }?.currentValue
    }

    /**
     * Список сервера авторитетен, но один случай подстраховываем: пустой ответ
     * (сервер мог ответить `{}`) — остаёмся на прежнем списке, подставив
     * запрошенное значение, чтобы нажатие не выглядело потерянным.
     *
     * Значение за сервером НЕ подставляем: он уже показал в свежем списке,
     * применил настройку или нет.
     */
    private fun mergeConfigOptions(
        old: List<ConfigOption>,
        incoming: List<ConfigOption>,
        configId: String?,
        value: String?,
    ): List<ConfigOption> {
        if (incoming.isEmpty()) {
            return old.map { option ->
                if (option.id == configId) option.copy(currentValue = value ?: option.currentValue) else option
            }
        }
        return incoming.map { option ->
            if (option.options.isNotEmpty()) return@map option
            val before = old.firstOrNull { it.id == option.id } ?: return@map option
            // Изменённую опцию сервер может вернуть без списка вариантов —
            // прежние варианты полезнее пустого селектора.
            if (before.options.isEmpty()) return@map option
            option.copy(options = before.options)
        }
    }

    fun modeName(sessionId: String): String? {
        val meta = metas[sessionId] ?: return null
        val modes = meta.modes ?: return null
        return modes.availableModes.firstOrNull { it.id == modes.currentModeId }?.name
            ?: modes.currentModeId.takeIf { it.isNotBlank() }
    }

    fun availableModes(sessionId: String): List<SessionMode> =
        metas[sessionId]?.modes?.availableModes ?: emptyList()

    /**
     * Сменить рабочую директорию открытой сессии.
     *
     * Метод из семейства `_goose/unstable/…` — в capabilities его нет, поэтому про
     * поддержку узнаём только из ответа: старый сервер отвечает `-32601`, и это
     * объяснимый случай, а не «неизвестная ошибка».
     *
     * Существует ли путь, решает сервер (несуществующий — `-32602
     * invalid directory path`), поэтому клиент не гадает и показывает ответ
     * своими словами.
     *
     * Новое значение ставим только после успешного ответа: при отказе чип должен
     * остаться на прежнем пути, иначе он показывает то, чего нет.
     */
    suspend fun changeWorkingDir(sessionId: String, dir: String): Result<Unit> = runCatching {
        val clean = Workdirs.normalize(dir)
        if (clean.isBlank()) throw AcpLocalException(app.getString(R.string.workdir_empty))
        requireClient().updateWorkingDir(sessionId, clean)
        updateMeta(sessionId) { it.copy(cwd = clean) }
        rememberSessionCwd(sessionId, clean)
        prefs.rememberDir(clean)
        notice(sessionId, app.getString(R.string.workdir_notice, clean))
    }.recoverCatching { throw explainDirError(it) }

    /**
     * Ошибку про путь — своими словами.
     *
     * Goose на оба случая отвечает сухим текстом протокола, а у пользователя на
     * каждый есть своя реакция: `-32602 invalid directory path` — выбрать другую
     * папку, `-32601 method not found` — старый сервер, там остаётся только
     * начать в этой папке новый чат.
     *
     * Одна функция на смену пути в чате и на создание чата: `session/new` с
     * выдуманной директорией отвечает ровно так же (проверено живым прогоном).
     */
    private fun explainDirError(error: Throwable): Throwable = when {
        (error as? AcpRemoteException)?.code == RpcCodes.METHOD_NOT_FOUND ->
            WorkdirUnsupported(app.getString(R.string.workdir_no_method))
        error.displayMessage().contains("invalid directory", ignoreCase = true) ->
            AcpLocalException(app.getString(R.string.workdir_not_found))
        else -> error
    }

    /**
     * Чем наполнять диалог выбора директории.
     *
     * Своего листинга файловой системы у клиента нет и брать его неоткуда
     * (см. [Workdirs]), поэтому настоящими путями считаем те, что назвал сам
     * сервер: каталоги сессий из `session/list`. Если листалки нет или запрос
     * упал, диалог всё равно остаётся содержательным — текущая директория, путь
     * по умолчанию и недавние, плюс ручной ввод.
     */
    suspend fun workdirChoices(sessionId: String): List<String> {
        runCatching { refreshSessions() }
        val preferred = listOfNotNull(
            metas[sessionId]?.cwd?.takeIf { it.isNotBlank() },
            prefs.workdir.ifBlank { null },
        ) + prefs.recentDirs
        return Workdirs.candidates(_sessions.value, preferred)
    }

    /** Подсказка для чипа: короткий путь, а полный — в tooltip. */
    fun workingDir(sessionId: String): String? = metas[sessionId]?.cwd?.takeIf { it.isNotBlank() }

    /** Каталог сменился на сервере — правим его и в списке чатов, чтобы не разъезжалось. */
    private fun rememberSessionCwd(sessionId: String, cwd: String) {
        val list = _sessions.value.toMutableList()
        val index = list.indexOfFirst { it.sessionId == sessionId }
        if (index < 0) return
        list[index] = list[index].copy(cwd = cwd)
        _sessions.value = list
    }

    /**
     * Транспорт сообщает сухое «Сервер ответил 401» — для человека это не совет.
     * Подменяем те коды, на которые у пользователя есть реакция.
     */
    private fun explainDrop(reason: String): String = when {
        // Случай не про связь, но приходит тем же путём: сервер отклоняет
        // session/prompt, если в сессии уже идёт ход из другого клиента
        // («session already has active run `run_…`; use …/session/steer»).
        // Голый текст протокола человеку ни о чём не говорит, а реакция у него
        // одна: дождаться конца задачи или снять её кнопкой на полоске.
        reason.contains("active run", ignoreCase = true) -> app.getString(R.string.err_remote_run)
        reason.contains("401") -> app.getString(R.string.err_auth)
        reason.contains("403") -> app.getString(R.string.err_origin)
        reason.isBlank() -> app.getString(R.string.err_connection_lost)
        else -> reason
    }

    private fun failTurn(sessionId: String, message: String) {
        transcript(sessionId).addError(message)
        publish(sessionId)
        _errors.tryEmit(message)
    }

    companion object {
        /** Каталог по умолчанию, если пользователь его не задал. */
        const val DEFAULT_CWD = "/"

        /**
         * Сколько страниц `session/list` обойти за один вызов листалки.
         *
         * Goose отдаёт страницу десятками, и на практике хватает первой-второй;
         * потолок стоит не для экономии, а чтобы криво работающая листалка не
         * гоняла экран по кругу. 20 страниц — это сотни чатов.
         */
        private const val SESSION_PAGES_MAX = 20

        /**
         * Пауза перед остановкой стража. На переднем плане она почти не нужна,
         * в фоне — страхует от мигания между ходами и на секундных
         * переподключениях.
         */
        private const val STOP_GRACE_FOREGROUND_MS = 2_000L
        private const val STOP_GRACE_BACKGROUND_MS = 45_000L

        /** Сколько держим процесс будным только ради переподключения. */
        private const val RECONNECT_HOLD_MS = 5L * 60L * 1000L

        /**
         * Частота heartbeat и сколько провалов подряд считают путь мёртвым.
         *
         * 30 с выбраны так, чтобы влезть в типичный таймаут TCP-сессии на
         * домашнем роутере и не светиться трафиком: GET `/status` — несколько
         * сотен байт, за сутки меньше мегабайта. Два провала — потому что один
         * потерянный ответ в Wi-Fi это норма, а не авария.
         */
        private const val HEARTBEAT_MS = 30_000L
        private const val HEARTBEAT_FAILURES = 2

        /** Через сколько попробовать поднять стража после того, как его сняли не мы. */
        private const val RETRY_KEEPER_MS = 3_000L

        /**
         * Ритм слежения за чужим ходом: первый ответ нужен скоро (человек только
         * что открыл чат и ждёт), дальше — часто во время чужой задачи и редко в
         * покое.
         *
         * 4 с взяты не из изящества: столько в среднем держится одна
         * строка рассуждений, и более частый опрос лишь удвоил бы трафик, не
         * показав ничего нового. 25 с в покое — компромисс между «заметил» и
         * «не сажает батарею».
         */
        private const val WATCH_FIRST_MS = 4_000L
        private const val WATCH_ACTIVE_MS = 4_000L
        private const val WATCH_IDLE_MS = 25_000L

        /**
         * Сколько строк истории перезагружаем автоматически.
         *
         * Порог взят по реальным базам: медианный чат — около сотни записей,
         * девять из десяти — до двух с половиной тысяч, а дальше идут редкие
         * гиганты на десятки тысяч строк и десятки мегабайт. Таким порогом
         * автообновление получает почти любой обычный чат, а гигант остаётся с
         * кнопкой «Обновить».
         */
        private const val AUTO_RELOAD_MAX_MESSAGES = 3_000L

        /**
         * Минимум между двумя автоматическими перезагрузками истории.
         *
         * Пока на сервере идёт чужой ход, записи прибывают непрерывно, и правило
         * «число записей изменилось» было бы правдой на каждом шаге опроса:
         * диалог грузился бы заново каждые 4 с, сколько бы задача ни длилась.
         * Индикатор «идёт задача» остаётся живым на том же ритме — он читается
         * из того же ответа, — а полный `session/load` случается не чаще раза в
         * 10 с. Ручная кнопка под этот порог не подпадает.
         */
        private const val AUTO_RELOAD_MIN_MS = 10_000L

        /** Пауза между переспрашиванием эталона длины истории после своего хода. */
        private const val BASELINE_RETRY_MS = 1_200L

        /**
         * Порядок списка сессий: свежие наверху. По строке сортировать нельзя —
         * ISO-8601 с разными суффиксами (Z и +00:00 и -05:00) в ASCII-порядке
         * встаёт не по времени. Подробности и тесты — в [Iso8601].
         */
        val isoNewestFirst: Comparator<SessionInfo> =
            Comparator { a, b -> Iso8601.newestFirst(a.updatedAt, b.updatedAt) }
    }
}
