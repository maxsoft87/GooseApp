package app.goose.mobile

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.Formatter
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.goose.acp.AvailableCommand
import app.goose.acp.ConfigOption
import app.goose.acp.LinkInfo
import app.goose.acp.LinkState
import app.goose.acp.PermissionKind
import app.goose.acp.PermissionOption
import app.goose.acp.PermissionRequest
import app.goose.acp.displayMessage
import app.goose.mobile.databinding.ActivityChatBinding
import app.goose.mobile.databinding.DialogEditMessageBinding
import app.goose.mobile.databinding.DialogWorkdirInputBinding
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Чат с одной сессией.
 *
 * Никакой своей истории: транскрипт и метаданные берём из [GooseConnection],
 * поэтому экран можно закрыть посреди хода агента, а потом вернуться и увидеть
 * продолжение.
 */
class ChatActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChatBinding
    private lateinit var connection: GooseConnection
    private lateinit var prefs: Prefs
    private lateinit var adapter: ChatAdapter

    private var sessionId: String = ""
    private var permissionDialog: AlertDialog? = null

    /**
     * Идёт ли сейчас ход этой сессии. Держим локально, потому что от него зависит
     * вид одной кнопки: [renderBusy] вызывается на каждое изменение множества
     * занятых сессий, а перерисовывать кнопку без смены состояния нельзя —
     * Material каждый раз перестраивает фон, и круг «дёргается».
     */
    private var turnRunning = false

    /**
     * Видна ли сейчас кнопка «вниз». Держим локально по той же причине, что и
     * [turnRunning]: `show()`/`hide()` у FloatingActionButton анимированные, и
     * повторный вызов на уже видимой кнопке перезапускал бы анимацию — на каждом
     * куске стриминга кнопка дрожала бы на месте.
     */
    private var scrollDownVisible = false

    /**
     * Прижимать ли ленту к концу.
     *
     * История из `session/load` приходит не одним списком: транскрипт очищается
     * и наполняется пачками, и каждая пачка — отдельная пересборка. Решать по
     * «последний элемент виден» для открытия нельзя: аргументы обновляются в
     * разные моменты (длина списка — сразу после применения diff, последняя
     * видимая позиция — только на следующей раскладке), поэтому на быстро
     * растущей ленте честное «мы в конце» превращается в «мы где-то в середине»,
     * и лента остаётся там, куда встала первая пачка, — то есть в начале чата.
     * Отсюда флаг, который ставится заранее, а не вычисляется.
     *
     * Пока пользователь сам не прокрутил ленту, прилипаем принудительно. Снимает
     * флаг только жест пользователя — см. слушатель прокрутки в [onCreate] — и
     * возвращает его либо тот же жест до конца ленты, либо тап по стрелке.
     *
     * Разница с прежней страховкой «плюс последние два элемента» ровно в том, за
     * что её ловил пользователь: сообщения в чате выше экрана, и скроллинг
     * внутри одного длинного ответа оставлял ленту «почти в конце» — каждый
     * приехавший кусок утаскивал её назад, и читать во время хода агента было
     * невозможно.
     */
    private var stickToBottom = true

    /**
     * Одноразовая проверка края ленты после раскладки; см. [scheduleEdgeCheck].
     * Ссылку держим, чтобы не копить слушателей на каждом кадре стриминга и
     * снять его при уничтожении активности.
     */
    private var edgeCheck: ViewTreeObserver.OnPreDrawListener? = null

    /** Сколько раз подряд просили ленту встать на край; защита от зацикливания. */
    private var edgePasses = 0

    /**
     * Лента перерисовывается не на каждый кусок текста, а не чаще раза в
     * [RENDER_MIN_MS]: см. [renderItems]. Храним последний полученный снимок и
     * отметку последней отрисовки.
     */
    private val renderHandler = Handler(Looper.getMainLooper())
    private var pendingItems: List<ChatItem>? = null
    private var lastRenderAt = 0L
    private var renderScheduled = false
    private val flushItems = Runnable { flushPendingItems() }

    /**
     * Выбранные, но ещё не отправленные вложения.
     *
     * Держим уже подготовленные — сжатые и в base64, — а не uri: право чтения,
     * которое выдаёт выбор файла, живёт до перезапуска процесса, а ход агента
     * может идти минуты. К моменту отправки файл мог стать недоступен, поэтому
     * содержимое готовим сразу при выборе.
     */
    private val pending = mutableListOf<Attachment>()

    /** Пока читается очередной файл, кнопка не принимает повторных нажатий. */
    private var attaching = false

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) prepareAttachment(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        if (sessionId.isBlank()) {
            finish()
            return
        }
        // Новый вход в чат — всегда в конец. Поворот экрана и восстановление
        // системой — продолжение того же просмотра, поэтому намерение берём из
        // сохранённого состояния: кто ушёл читать историю, тому после поворота
        // не нужно прыгать в конец.
        stickToBottom = savedInstanceState?.getBoolean(STATE_STICK, true) ?: true

        val app = application as GooseApp
        connection = app.connection
        prefs = app.prefs

        adapter = ChatAdapter(
            this,
            onToggleDetails = { item -> connection.toggleItem(sessionId, item.id) },
            onOpenImage = { attachment -> showImage(attachment) },
            onOpenLink = { url -> openLink(url) },
            onEditMessage = { item -> showEditDialog(item) },
        )
        val manager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.chatList.layoutManager = manager
        // Штатный DefaultItemAnimator делает crossfade на каждое изменение
        // содержимого. При стриминге это означает, что текст сообщения
        // переливывается из старого в новый буквально на каждом чанке — глазами
        // это выглядит как непрерывная тряска ленты. Для чата анимация
        // содержимого не нужна вообще: новый текст должен быть сразу читаем.
        binding.chatList.itemAnimator = null
        binding.chatList.adapter = adapter

        // Кнопка «вниз» пересчитывается на любое движение ленты и на её конец
        // жеста (на idle — потому что fling доскролливает без промежуточных
        // onScrolled в момент остановки). Новый контент добавляется ниже.
        binding.chatList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateScrollDownButton()
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                // DRAGGING и SETTLING даёт только палец: программные
                // scrollToPosition и scrollBy состояние не меняют. Значит, это
                // первый жест пользователя — с него лента живёт его прокруткой,
                // и доводить её до конца больше нельзя.
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING ||
                    newState == RecyclerView.SCROLL_STATE_SETTLING
                ) {
                    stickToBottom = false
                }
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    // Жест закончился. Если пользователь дочитал до самого края,
                    // возвращаем режим «хвост тянется за собой»: иначе один
                    // случайный замах ушёл бы вверх, и дальше ленту пришлось бы
                    // вести руками. Программная прокрутка состояние не меняет,
                    // так что пачка истории при открытии чата сюда не попадает.
                    if (!recyclerView.canScrollVertically(1)) stickToBottom = true
                    updateScrollDownButton()
                }
            }
        })
        binding.scrollDown.setOnClickListener {
            // Тап по стрелке — это тоже «хочу в конце»: без возврата флага
            // следующий кусок ответа приехал бы в ленту, которая снова стоит
            // посередине.
            stickToBottom = true
            scrollToBottom()
            // Лента могла встать ровно на границу порога, а события прокрутки не
            // быть (сообщение короче экрана) — снимаем кнопку сами.
            binding.chatList.post { updateScrollDownButton() }
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_reconnect -> {
                    connection.reconnectNow()
                    true
                }
                else -> false
            }
        }
        binding.modelChip.setOnClickListener { showModelPicker() }
        binding.providerChip.setOnClickListener { showProviderPicker() }
        binding.modeChip.setOnClickListener { showModePicker() }
        binding.dirChip.setOnClickListener { showWorkdirPicker() }

        // Одна кнопка на отправку и на остановку — что она делает сейчас решает
        // turnRunning, потому что вид кнопки пользователь видит и читает с неё.
        binding.btnSend.setOnClickListener { if (turnRunning) stopTurn() else send() }
        binding.btnAttach.setOnClickListener { openDocument() }
        binding.inputText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_SEND) return@setOnEditorActionListener false
            // Отправить во время хода нельзя, а «кнопка не нажимается» без
            // объяснения выглядит как зависшее приложение.
            if (turnRunning) showMessage(getString(R.string.turn_in_progress)) else send()
            true
        }

        connection.ensureConnected()

        // Полоска слежения: «Обновить» — когда история большая и молча тянуть её
        // нельзя; «Остановить» — когда на сервере идёт задача из другого клиента
        // (отменить чужой ход можно, но только по явной просьбе человека).
        binding.syncReload.setOnClickListener { connection.reloadNow() }
        binding.syncStop.setOnClickListener { connection.stopRemoteRun() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { connection.transcriptFlow(sessionId).collect { renderItems(it) } }
                launch { connection.metaFlow(sessionId).collect { renderMeta(it) } }
                launch { connection.link.collect { renderLink(it) } }
                launch { connection.busy.collect { renderBusy(it) } }
                launch { connection.watch.collect { renderSync(it) } }
                launch { connection.pending.collect { renderPermission(it) } }
                launch { connection.errors.collect { showMessage(it) } }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (sessionId.isBlank() || ::connection.isInitialized.not()) return
        // Чат на экране — следим за ним: задача, запущенная на ПК, должна быть
        // видна и здесь, а сама Goose о ней второму подключению не сообщает.
        connection.attach(sessionId)
    }

    override fun onStop() {
        // Ушли с экрана — опрос сервера не нужен: пусть телефон отдыхает.
        if (::connection.isInitialized) connection.detach()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_STICK, stickToBottom)
    }

    override fun onDestroy() {
        // Отложенный flush держит ссылку на активность; без снятия он бы
        // дожил до следующего обновления уже закрытого экрана.
        renderHandler.removeCallbacks(flushItems)
        pendingItems = null
        renderScheduled = false
        dropEdgeCheck()
        permissionDialog?.dismiss()
        permissionDialog = null
        super.onDestroy()
    }

    // --- отправка ---------------------------------------------------------

    private fun send() {
        // Во время хода второй prompt сервер не примет, а неотправленная строка
        // осталась бы висеть в поле. Кнопка в это время остановка, не отправка.
        if (turnRunning) return
        // Ход из другого клиента сервер тоже не примет: в одной сессии живёт
        // одна задача. Лучше сказать это до отправки, чем показать через секунду
        // сухой `-32602 Invalid params`.
        if (connection.watch.value?.remoteRunning == true) {
            showMessage(getString(R.string.err_remote_run))
            return
        }
        val text = binding.inputText.text?.toString().orEmpty()
        if (text.isBlank() && pending.isEmpty()) return
        // Свой ход — пользователь явно хочет видеть ленту в конце, даже если до
        // этого ушёл читать историю.
        stickToBottom = true
        val attachments = pending.toList()
        connection.sendMessage(sessionId, text, attachments)
        pending.clear()
        renderAttachments()
        binding.inputText.setText("")
        hideKeyboard()
        // Свою реплику показываем сразу, не дожидаясь окна троттлинга:
        // ожидание в 90 мс невидно, а вот пропавшая по возвращении клавиатуры
        // неотправленная строка выглядит как потерянное сообщение.
        renderHandler.removeCallbacks(flushItems)
        renderScheduled = false
        flushPendingItems()
        scrollToBottom()
    }

    /**
     * Остановка хода: `session/cancel` на сервер и заметная метка в ленту, чтобы
     * пользователь видел где оборвался ответ. Кнопка сама вернётся в «отправить»,
     * когда сервер снимет сессию с занятости.
     */
    private fun stopTurn() {
        connection.cancelTurn(sessionId)
        connection.notice(sessionId, getString(R.string.turn_cancelled))
    }

    // --- вложения ---------------------------------------------------------

    private fun openDocument() {
        if (attaching) return
        if (pending.size >= ImagePrep.MAX_COUNT) {
            showMessage(limitMessage())
            return
        }
        hideKeyboard()
        // Список mime ставим «показывать всё», а не image/*+text/*: выбор
        // документов на EMUI прячет файлы, чей тип система не знает (исходники,
        // логи, конфиги), и пользователь решает, что приложение их не видит.
        // Отклонить лишнее мы успеем сами — и с внятной причиной.
        pickFile.launch(arrayOf("*/*"))
    }

    private fun prepareAttachment(uri: Uri) {
        val label = labelOf(uri)
        attaching = true
        // Пока файл читается и сжимается, кнопку глушим: это честная обратная
        // связь (на большой картинке пауза заметна) и защита от повторного
        // выбора, который наложился бы на уже идущее чтение.
        binding.btnAttach.isEnabled = false
        lifecycleScope.launch {
            val result = ImagePrep.read(applicationContext, uri)
            attaching = false
            binding.btnAttach.isEnabled = true
            when (result) {
                is PrepResult.Ready -> {
                    if (pending.size >= ImagePrep.MAX_COUNT) {
                        showMessage(limitMessage())
                    } else {
                        pending += result.attachment
                        renderAttachments()
                    }
                }

                is PrepResult.Rejected -> showMessage(
                    when (result.reason) {
                        RejectReason.UNSUPPORTED ->
                            getString(R.string.attach_unsupported, label)

                        RejectReason.TOO_LARGE ->
                            getString(R.string.attach_too_large, label)

                        RejectReason.BROKEN ->
                            getString(R.string.attach_broken, label)
                    },
                )
            }
        }
    }

    /** Чипы выбранных файлов над полем ввода; тап по крестику снимает вложение. */
    private fun renderAttachments() {
        val group = binding.attachChips
        group.removeAllViews()
        binding.attachScroll.visibility = if (pending.isEmpty()) View.GONE else View.VISIBLE
        for (attachment in pending) {
            val chip = Chip(ContextThemeWrapper(this, R.style.Chip_Goose_Attachment)).apply {
                text = getString(
                    R.string.attachment_chip,
                    attachment.label,
                    Formatter.formatFileSize(this@ChatActivity, attachment.bytes.toLong()),
                )
                isCloseIconVisible = true
                contentDescription = attachment.label
                closeIconContentDescription = getString(R.string.attachment_remove, attachment.label)
                setOnCloseIconClickListener {
                    pending.removeAll { it.id == attachment.id }
                    renderAttachments()
                }
            }
            group.addView(chip)
        }
    }

    /**
     * Просмотр картинки на весь экран.
     *
     * Растр берётся из того же кэша [Thumbnails], но с большей стороной:
     * миниатюра в ленте для этого слишком мелкая. Ключ кэша различается
     * размером, так что две версии живут независимо и ничего не перекодируется
     * туда-сюда.
     */
    private fun showImage(attachment: Attachment) {
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) { Thumbnails.bitmap(attachment, FULL_VIEW_PX) }
            if (bitmap == null || isFinishing || isDestroyed) return@launch
            val image = ImageView(this@ChatActivity).apply {
                setImageBitmap(bitmap)
                adjustViewBounds = true
            }
            val frame = FrameLayout(this@ChatActivity).apply {
                setPadding(24, 24, 24, 24)
                addView(image)
            }
            MaterialAlertDialogBuilder(this@ChatActivity)
                .setTitle(attachment.label)
                .setView(frame)
                .show()
        }
    }

    /**
     * Открыть ссылку из текста чата.
     *
     * Тап по ссылке доходит сюда из [enableLinkTaps]; адрес берётся из URLSpan и
     * не всегда полный — goose пишет и `https://…`, и просто `docs.example.com`,
     * а ACTION_VIEW понимает только схему, отсюда [ChatLinks.normalize].
     *
     * Флаг NEW_TASK нужен, потому что ссылку открывает не «домашняя» активность:
     * без него браузер отказал бы стартовать из чужой задачи.
     *
     * Если приложение для адреса не нашлось (на EMUI браузер может быть
     * ограничен), молча не проходим: адрес кладём в буфер обмена и говорим об
     * этом. «Ничего не произошло» пользователь иначе примет за очередную
     * поломку ссылок.
     */
    private fun openLink(raw: String) {
        val url = ChatLinks.normalize(raw) ?: return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (error: ActivityNotFoundException) {
            copyToClipboard(url)
            showMessage(getString(R.string.link_no_browser))
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
    }

    /**
     * Правка своего сообщения: показать поле с прежним текстом и после
     * подтверждения откатить чат, а потом отправить новый текст.
     *
     * Вход — отдельная кнопка под пузырём, а не долгое нажатие: длинный тап в
     * тексте занят выделением, и правка на нём ловилась бы каждый раз, когда
     * пользователь просто хочет выбрать слово.
     *
     * Посреди хода правка запрещена: откат истории пришёлся бы внутрь
     * работающего запроса, и агент стёр бы собственную работу на середине.
     *
     * Поле многострочное и предзаполнено как есть, без нормализаций: правят
     * обычно опечатку, и переставленный перенос — это уже другая правка.
     */
    private fun showEditDialog(item: ChatItem) {
        if (item.kind != ItemKind.USER || item.text.isBlank()) return
        if (turnRunning) {
            showMessage(getString(R.string.edit_wait_turn))
            return
        }
        val sheet = DialogEditMessageBinding.inflate(layoutInflater)
        sheet.editMessageInput.setText(item.text)
        sheet.editMessageInput.setSelection(sheet.editMessageInput.text?.length ?: 0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.edit_message_title)
            .setView(sheet.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.edit_send) { _, _ ->
                val text = sheet.editMessageInput.text?.toString().orEmpty()
                if (text.isBlank()) {
                    showMessage(getString(R.string.edit_empty))
                } else {
                    connection.editMessage(sessionId, item.id, text)
                }
            }
            .show()
    }

    /** Имя файла для подписи и сообщений об отказе: путь пользователя не нужен. */
    private fun labelOf(uri: Uri): String =
        uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"

    private fun limitMessage(): String =
        resources.getQuantityString(R.plurals.attach_limit, ImagePrep.MAX_COUNT, ImagePrep.MAX_COUNT)

    // Имя команды приходит с сервера, а косая черта — часть синтаксиса слэшей,
    // а не текст для перевода: в локалях она одинаковая.
    @SuppressLint("SetTextI18n")
    private fun insertCommand(command: AvailableCommand) {
        val field = binding.inputText
        val current = field.text?.toString().orEmpty()
        val prefix = "/${command.name} "
        if (current.contains(prefix)) return
        field.setText("$prefix$current")
        field.setSelection(prefix.length)
        field.requestFocus()
        showKeyboard()
    }

    // --- отрисовка --------------------------------------------------------

    /**
     * Единственная точка, где лента получает данные.
     *
     * По протоколу куски ответа приходят пачками — на связке «StateFlow с
     * Dispatchers.Main.immediate + submitList» каждый чанк доставлялся
     * синхронно и тянул за собой полный DiffUtil и пере-layout списка, то есть
     * экран трясся сильнее, чем успевал прочитать пользователь. Здесь потоки
     * остаются как есть, но в RecyclerView попадает не больше одного обновления
     * на [RENDER_MIN_MS] и всегда последний снимок, а не промежуточный.
     *
     * Заодно здесь, а не в [Transcript], отсекаются карточки инструментов:
     * транскрипт обязан сохранять их полностью, иначе переключатель «Показывать
     * вызовы инструментов» требовал бы заново грузить сессию с сервера.
     */
    private fun renderItems(items: List<ChatItem>) {
        val visible = if (prefs.showTools) items else items.filterNot { it.kind == ItemKind.TOOL }
        pendingItems = visible
        val since = SystemClock.elapsedRealtime() - lastRenderAt
        if (since >= RENDER_MIN_MS) {
            renderHandler.removeCallbacks(flushItems)
            renderScheduled = false
            flushPendingItems()
            return
        }
        // Повторно постить нельзя: при непрерывном потоке чанков перенос дедлайна
        // не дал бы ни одного промежуточного кадра — пользователь увидел бы
        // замирание и сразу весь готовый текст.
        if (renderScheduled) return
        renderScheduled = true
        renderHandler.postDelayed(flushItems, RENDER_MIN_MS - since)
    }

    private fun flushPendingItems() {
        renderScheduled = false
        val items = pendingItems ?: return
        pendingItems = null
        lastRenderAt = SystemClock.elapsedRealtime()
        // Равные списки не отправляем: submitList сам по себе недешёв, а
        // Difference.calculateDiff на идентичных списках — чистая работа вникуда.
        if (items == adapter.currentList) return
        // Прилипаем, только если пользователь не ушёл читать историю. Второе
        // условие — жест ещё в пальцах: на середине чужого замаха утаскивать
        // ленту в конец нельзя, даже если флаг «в конце» ещё не успел сняться.
        val follow = stickToBottom && binding.chatList.scrollState == RecyclerView.SCROLL_STATE_IDLE
        adapter.submitList(items) {
            if (follow && items.isNotEmpty()) {
                scrollToBottomNow()
            }
            // Новый контент удлиняет ленту, не порождая событий прокрутки: без
            // этого пересчёта кнопка «вниз» появилась бы только после следующего
            // жеста, а во время длинного ответа пользователь до неё не доскроллит.
            binding.chatList.post { updateScrollDownButton() }
        }
    }

    /**
     * Показывать ли кнопку «прокрутить в конец» — только когда до конца ленты
     * больше одного экрана.
     *
     * Порог именно экран, а не «последнее сообщение не видно»: сообщения в чате
     * выше экрана, и с мягким порогом кнопка маячила бы на каждом шаге прокрутки,
     * мешая читать то, ради чего пользователь ушёл в историю.
     *
     * Расстояние берём из оценки RecyclerView (`computeVerticalScrollRange`
     * экстраполирует средний размер элемента по видимым). Для порога «больше
     * экрана» погрешность несущественна, но в самом конце ленты оценивать
     * нельзя: там на пёстрой ленте ошибка доходит до экрана, и кнопка осталась
     * бы висеть над пустотой. Поэтому крайний случай проверяем по настоящему
     * краю последнего элемента.
     */
    private fun scrollDownNeeded(): Boolean {
        val list = binding.chatList
        val count = adapter.itemCount
        val manager = list.layoutManager as? LinearLayoutManager ?: return false
        if (count == 0 || list.height == 0) return false
        // Пока лента сама доходит до конца, стрелку не показываем: пользователь
        // от конца не уходил, а на пачках истории она мигала бы каждые 90 мс.
        // После последней проверки (edgeCheck снят) считается по настоящему
        // краю, так что если дойти не удалось — стрелка останется.
        if (stickToBottom && edgeCheck != null) return false
        val last = manager.findLastVisibleItemPosition()
        if (last == count - 1) {
            val view = manager.findViewByPosition(last) ?: return false
            val slack = (SCROLL_EDGE_SLACK_DP * list.resources.displayMetrics.density).toInt()
            // Последний элемент дописан и виден целиком — мы в конце ленты.
            if (view.bottom <= list.height - list.paddingBottom + slack) return false
        }
        val extent = list.computeVerticalScrollExtent()
        if (extent <= 0) return false
        return list.computeVerticalScrollRange() - extent - list.computeVerticalScrollOffset() > extent
    }

    private fun updateScrollDownButton() {
        val show = scrollDownNeeded()
        if (show == scrollDownVisible) return
        scrollDownVisible = show
        if (show) binding.scrollDown.show() else binding.scrollDown.hide()
    }

    /**
     * Прокрутить ленту в конец из места, где мы не в потоке раскладки (тап,
     * отправка сообщения).
     */
    private fun scrollToBottom() {
        binding.chatList.post {
            if (adapter.itemCount > 0) scrollToBottomNow()
        }
    }

    /**
     * Ставит ленту на последнее сообщение и проверяет, что она действительно
     * встала концом к нижнему краю.
     *
     * `scrollToPosition` — только просьба к LayoutManager'у: она исполняется на
     * следующей раскладке, а `post {}` бежит раньше неё. У ленты с `stackFromEnd`
     * последний элемент встаёт низом к низу экрана, но настоящие высоты известны
     * только после measure, а на пёстрой ленте раскладка может не дойти до конца
     * за один кадр. Поэтому край перепроверяем на пред-отрисовке —
     * см. [scheduleEdgeCheck].
     */
    private fun scrollToBottomNow() {
        val list = binding.chatList
        val count = adapter.itemCount
        if (count <= 0) return
        edgePasses = 0
        list.scrollToPosition(count - 1)
        scheduleEdgeCheck()
    }

    /**
     * Перепроверка края на ближайшей пред-отрисовке.
     *
     * Слушатель одноразовый и всегда один: [scrollToBottomNow] вызывается на
     * каждом кадре стриминга, а копить слушателей в ViewTreeObserver — значит
     * потом получить пачку устаревших проверок.
     */
    private fun scheduleEdgeCheck() {
        val list = binding.chatList
        dropEdgeCheck()
        val observer = list.viewTreeObserver
        if (!observer.isAlive) return
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (edgeCheck === this) edgeCheck = null
                removeEdgeListener(this)
                stickToEdge()
                return true
            }
        }
        edgeCheck = listener
        observer.addOnPreDrawListener(listener)
    }

    private fun dropEdgeCheck() {
        val listener = edgeCheck ?: return
        edgeCheck = null
        removeEdgeListener(listener)
    }

    /**
     * Снимаем слушателя с нынешнего [ViewTreeObserver], а не с того, на котором
     * его вешали. До подключения вида к окну observer «плавающий» и при merge
     * умирает: снятие с мёртвого объекта ничего бы не сняло, и слушатель остался
     * бы в настоящем дереве — на каждую отрисовку до конца жизни окна.
     */
    private fun removeEdgeListener(listener: ViewTreeObserver.OnPreDrawListener) {
        if (!::binding.isInitialized) return
        val observer = binding.chatList.viewTreeObserver
        if (observer.isAlive) observer.removeOnPreDrawListener(listener)
    }

    /**
     * Доводит последнее сообщение низом до нижнего края ленты.
     *
     * Сообщения в чате бывают выше экрана. Если лента встала так, что верх
     * последнего сообщения у верхнего края, до его конца не доскроллишь: за
     * последним элементом прокручивать некуда. Поэтому после раскладки смотрим
     * настоящий край и подводим ленту ровно на величину выступа.
     */
    private fun stickToEdge() {
        if (!stickToBottom || isFinishing || isDestroyed) return
        val list = binding.chatList
        val manager = list.layoutManager as? LinearLayoutManager ?: return
        val count = adapter.itemCount
        if (count <= 0 || list.height == 0) return
        val last = manager.findViewByPosition(count - 1)
        if (last == null) {
            // Раскладка до конца ещё не дошла (история приехала большой пачкой).
            // Просим ленту ещё раз и проверяем на следующем кадре, но не
            // вечно: три кадра — это примерно четверть секунды.
            if (edgePasses >= MAX_EDGE_PASSES) {
                updateScrollDownButton()
                return
            }
            edgePasses++
            list.scrollToPosition(count - 1)
            scheduleEdgeCheck()
            return
        }
        val overflow = last.bottom - (list.height - list.paddingBottom)
        if (overflow > 0) list.scrollBy(0, overflow)
        // Пересчёт уже после того, как подвинулись: edgeCheck к этому моменту
        // снят, поэтому стрелка показывается честно, по настоящему краю.
        updateScrollDownButton()
    }

    private fun renderMeta(meta: SessionMeta) {
        // Имя чата. Показывать вместо него sessionId нельзя: у goose это
        // «20260101_1», то есть в хедере была дата, и пользователь читал её как
        // потерянное название. Имя приходит из session/list и из
        // session_info_update (см. GooseConnection.adoptTitle); если его нет —
        // чат действительно ещё безымянный.
        val title = meta.title?.takeIf { it.isNotBlank() } ?: getString(R.string.chat_untitled)
        binding.toolbar.title = title

        val usage = meta.usage
        val percent = usage?.percent()
        binding.usageBar.visibility = if (percent != null) View.VISIBLE else View.GONE
        binding.usageBar.setProgressCompat(percent ?: 0, true)

        val parts = mutableListOf<String>()
        if (percent != null) parts += getString(R.string.context_used, percent)
        usage?.costAmount?.let { amount ->
            parts += getString(R.string.cost, formatMoney(amount), usage.costCurrency.orEmpty())
        }
        binding.usageText.text = parts.joinToString("  ")
        // Строка метаданных нужна только про контекст и стоимость; модель и режим
        // ушли в composer. Если сказать нечего — строка не занимает место.
        binding.metaRow.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE

        renderSettingChips(meta)
        renderChips(meta.commands)
    }

    // Подсказка чипа — описание команды с сервера, косая черта — синтаксис слэшей.
    @SuppressLint("SetTextI18n")
    private fun renderChips(commands: List<AvailableCommand>) {
        val group = binding.commandChips
        if (commands.isEmpty()) {
            group.removeAllViews()
            binding.chipScroll.visibility = View.GONE
            return
        }
        if (group.childCount == commands.size && chipsMatch(commands)) return
        group.removeAllViews()
        commands.take(30).forEach { command ->
            val chip = Chip(ContextThemeWrapper(this, R.style.Chip_Goose)).apply {
                text = "/${command.name}"
                isCheckable = false
                // Прямое View#setTooltipText требует API 26, а у нас minSdk 24:
                // на EMUI 8 и части HarmonyOS это было бы NoClassDefFoundError.
                ViewCompat.setTooltipText(this, command.description.takeIf { it.isNotBlank() })
                setOnClickListener { insertCommand(command) }
            }
            group.addView(chip)
        }
        binding.chipScroll.visibility = View.VISIBLE
    }

    private fun chipsMatch(commands: List<AvailableCommand>): Boolean {
        val group = binding.commandChips
        val shown = (0 until group.childCount).map { (group.getChildAt(it) as? Chip)?.text?.toString() }
        val wanted = commands.take(30).map { "/${it.name}" }
        return shown == wanted
    }

    private fun renderLink(link: LinkInfo) {
        val label = when {
            link.ready -> getString(R.string.connected)
            link.state == LinkState.CONNECTING -> getString(R.string.connecting)
            link.state == LinkState.RECONNECTING -> getString(R.string.reconnecting)
            else -> getString(R.string.disconnected)
        }
        binding.usageText.alpha = 1f
        if (link.ready) connection.ensureHistory(sessionId)
        // Индикатор состояния показываем только когда связи нет — в чате он не нужен.
        if (!link.ready) showMessage(label)
    }

    /**
     * Полоска над полем ввода про то, что происходит с чатом не здесь.
     *
     * Пустое состояние — полоски нет вовсе: обычно чатом пользуются из одного
     * места, и постоянная строка «всё чисто» только съела бы высоту ленты.
     * Дальше два разных текста: чужая задача ещё идёт или история на сервере
     * изменилась, пока мы её не тянули.
     *
     * Кнопки появляются только там, где человек нужен: «Остановить» — по чужому
     * ходу, «Обновить» — когда лента слишком большая, чтобы перезагружать её
     * без спроса. Обычный чат подновляется сам, и его полоска не учит команды.
     */
    private fun renderSync(state: WatchState?) {
        val banner = binding.syncBanner
        if (state == null) {
            if (banner.visibility != View.GONE) banner.visibility = View.GONE
            return
        }
        val count = state.messages
        val running = state.remoteRunning
        banner.visibility = View.VISIBLE
        binding.syncText.text = when {
            running && count != null ->
                getString(R.string.watch_running) + " · " +
                    resources.getQuantityString(R.plurals.watch_records, count.toInt(), count)
            running -> getString(R.string.watch_running)
            else -> getString(R.string.watch_updated)
        }
        binding.syncSpinner.visibility = if (running) View.VISIBLE else View.GONE
        binding.syncStop.visibility = if (running) View.VISIBLE else View.GONE
        binding.syncReload.visibility = if (state.manualReload) View.VISIBLE else View.GONE
    }

    /**
     * Кнопка отправки она же кнопка остановки: во время хода меняем иконку,
     * подпись для инклюзивности и цвет фона (красный — «прервать»).
     *
     * Перерисовываем только на смене состояния: `setBackgroundTintList` у
     * MaterialButton перестраивает фон, и при вызове на каждый кусок стрима
     * круг дёргался бы — ровно тот баг, из-за которого ленту уже троттлили.
     */
    private fun renderBusy(busy: Set<String>) {
        val running = sessionId in busy
        if (running != turnRunning) {
            turnRunning = running
            binding.btnSend.setIconResource(if (running) R.drawable.ic_stop_filled else R.drawable.ic_send)
            binding.btnSend.contentDescription = getString(if (running) R.string.stop else R.string.send)
            binding.btnSend.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, if (running) R.color.danger else R.color.primary),
            )
        }
        // Полоска хода лежит поверх ленты (см. activity_chat.xml) и потому не
        // меняет высоту списка. Прежняя «крутилка отдельной строкой» сама была
        // источником дёргания: при её появлении и исчезновении все сообщения
        // сдвигались на её высоту — ровно на границе хода.
        binding.turnBar.visibility = if (running) View.VISIBLE else View.GONE
    }

    private fun renderPermission(request: PermissionRequest?) {
        if (request == null) {
            permissionDialog?.dismiss()
            permissionDialog = null
            return
        }
        if (permissionDialog?.isShowing == true) return
        val labels = request.options.map { label(it) }
        permissionDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.permission_title)
            .setMessage(getString(R.string.permission_body, request.title))
            .setItems(labels.toTypedArray()) { _, index ->
                connection.answerPermission(request.options.getOrNull(index)?.id)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> connection.answerPermission(null) }
            .setOnCancelListener { connection.answerPermission(null) }
            .show()
    }

    /** Имена вариантов приходят с сервера, но подписи kind понятнее по-русски. */
    private fun label(option: PermissionOption): String = when (option.kind) {
        PermissionKind.ALLOW_ONCE -> getString(R.string.permission_once)
        PermissionKind.ALLOW_ALWAYS -> getString(R.string.permission_always)
        PermissionKind.REJECT_ONCE -> getString(R.string.permission_deny)
        PermissionKind.REJECT_ALWAYS -> getString(R.string.permission_always_deny)
        PermissionKind.UNKNOWN -> option.name
    }

    // --- выбор модели, провайдера и режима -------------------------------

    /**
     * Чипы настроек в composer'е. Модель показываем даже когда вариант один —
     * иначе пользователь не узнает, на чём он сейчас говорит; а вот провайдера
     * прячем, если выбирать не из чего.
     */
    private fun renderSettingChips(meta: SessionMeta) {
        val modelLabel = meta.modelLabel
        binding.modelChip.apply {
            text = modelLabel.orEmpty()
            ViewCompat.setTooltipText(this, meta.modelOption?.name ?: getString(R.string.model))
            visibility = if (modelLabel.isNullOrBlank()) View.GONE else View.VISIBLE
        }

        val provider = meta.providerOption
        val providerLabel = provider?.let { option ->
            option.options.firstOrNull { it.id == option.currentValue }?.name ?: option.currentValue
        }
        binding.providerChip.apply {
            text = providerLabel.orEmpty()
            ViewCompat.setTooltipText(this, getString(R.string.choose_provider))
            visibility =
                if (providerLabel.isNullOrBlank() || provider.options.size < 2) View.GONE else View.VISIBLE
        }

        val modeLabel = connection.modeName(sessionId)
        binding.modeChip.apply {
            text = modeLabel.orEmpty()
            ViewCompat.setTooltipText(this, getString(R.string.mode))
            visibility = if (modeLabel.isNullOrBlank()) View.GONE else View.VISIBLE
        }

        // Путь сервера показан коротким именем: «GooseApp» влезает в чип, а
        // /home/user/projects/goose-app выталкивал бы из видимой части соседние чипы. Полный
        // путь — в подсказке, он нужен редко.
        val dir = connection.workingDir(sessionId)
        binding.dirChip.apply {
            text = dir?.let { Workdirs.shortName(it) }.orEmpty()
            ViewCompat.setTooltipText(this, dir ?: getString(R.string.settings_workdir))
            visibility = if (dir.isNullOrBlank()) View.GONE else View.VISIBLE
        }
    }

    private fun showModelPicker() {
        val meta = connection.metaFlow(sessionId).value
        val option = meta.modelOption
        if (option == null || option.options.isEmpty()) {
            showMessage(getString(R.string.no_model))
            return
        }
        // Один вариант — не баг клиента: у goose список моделей даёт провайдер.
        // Без этой подсказки экран выбора выглядит как сломанный экран выбора.
        if (option.options.size < 2 && (meta.providerOption?.options?.size ?: 0) > 1) {
            showMessage(getString(R.string.model_single_hint))
            return
        }
        chooseFrom(option, R.string.choose_model, R.string.model_changed)
    }

    private fun showProviderPicker() {
        val option = connection.metaFlow(sessionId).value.providerOption
        if (option == null || option.options.isEmpty()) {
            showMessage(getString(R.string.no_provider))
            return
        }
        chooseFrom(option, R.string.choose_provider, R.string.provider_changed)
    }

    /**
     * Выбор одного варианта из select-настройки.
     *
     * Список с единственной галкой вместо обычного списка: у goose 95 провайдеров,
     * и без текущей отметки диалог превращается в «угадай, что сейчас выбрано».
     *
     * О результативном сообщении судим по значению, которое сервер вернул в
     * ответе, а не по тому, что мы просили: провайдера без ключа goose оставляет
     * прежним, и рапорт «изменено» в этот момент был бы неправдой.
     */
    private fun chooseFrom(option: ConfigOption, titleRes: Int, doneRes: Int) {
        val choices = option.options
        val names = choices.map { it.name }.toTypedArray()
        val current = choices.indexOfFirst { it.id == option.currentValue }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(titleRes) + " · " + option.name)
            .setSingleChoiceItems(names, current) { dialog, index ->
                val choice = choices.getOrNull(index) ?: return@setSingleChoiceItems
                dialog.dismiss()
                lifecycleScope.launch {
                    connection.chooseConfigOption(sessionId, option.id, choice.id)
                        .onSuccess { applied ->
                            showMessage(
                                if (applied == null || applied == choice.id) {
                                    getString(doneRes, choice.name)
                                } else {
                                    getString(R.string.setting_not_applied, choice.name)
                                }
                            )
                        }
                        .onFailure { error -> showMessage(error.displayMessage()) }
                }
            }
            .show()
    }

    private fun showModePicker() {
        val modes = connection.availableModes(sessionId)
        if (modes.isEmpty()) {
            showMessage(getString(R.string.no_mode))
            return
        }
        val names = modes.map { mode -> mode.name + mode.description?.let { " — $it" }.orEmpty() }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.choose_mode)
            .setItems(names.toTypedArray()) { _, index ->
                val mode = modes.getOrNull(index) ?: return@setItems
                lifecycleScope.launch {
                    connection.chooseMode(sessionId, mode.id)
                        .onSuccess { showMessage(getString(R.string.mode_changed, mode.name)) }
                        .onFailure { error -> showMessage(error.message.orEmpty()) }
                }
            }
            .show()
    }

    // --- рабочая директория на сервере -------------------------------------

    /**
     * Выбор рабочей директории чата.
     *
     * Путь живёт на сервере, поэтому диалог не про файлы телефона: показываем те
     * папки, которые сервер назвал сам (каталоги чатов из `session/list`), и
     * даём ввести путь вручную. Своего листинга файловой системы нет — у ACP нет
     * метода каталога, а заставлять чужую машину выполнить команду ради того,
     * чтобы нам показать список папок, клиент не вправе.
     */
    private fun showWorkdirPicker() {
        if (turnRunning) {
            showMessage(getString(R.string.turn_in_progress))
            return
        }
        lifecycleScope.launch {
            val current = connection.workingDir(sessionId)
            val choices = connection.workdirChoices(sessionId)
            val names = (choices + getString(R.string.workdir_other)).toTypedArray()
            val checked = choices.indexOfFirst { Workdirs.normalize(it) == Workdirs.normalize(current.orEmpty()) }
            MaterialAlertDialogBuilder(this@ChatActivity)
                .setTitle(R.string.settings_workdir)
                .setSingleChoiceItems(names, checked) { dialog, index ->
                    dialog.dismiss()
                    if (index in choices.indices) applyWorkdir(choices[index]) else showWorkdirInput(current)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    /**
     * Ручной ввод пути — второй вход, а не основной: подсказки диалога могут не
     * содержать нужной папки, а новый проект на сервере появляется раньше, чем
     * в нём пройдёт первый чат.
     */
    private fun showWorkdirInput(current: String?) {
        val sheet = DialogWorkdirInputBinding.inflate(layoutInflater)
        sheet.inputDirDialog.setText(current.orEmpty())
        sheet.inputDirDialog.setSelection(sheet.inputDirDialog.text?.length ?: 0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_workdir)
            .setView(sheet.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.workdir_apply) { _, _ ->
                applyWorkdir(sheet.inputDirDialog.text?.toString().orEmpty())
            }
            .show()
    }

    /**
     * Сменить директорию этой сессии.
     *
     * Локальные проверки только про путь (пусто, относительный), а существует ли
     * папка на сервере — решает сервер, и его ответ мы переводим своими словами
     * в [showWorkdirFailure].
     *
     * Посреди хода смена запрещена: инструменты поехали бы в другую директорию на
     * середине работы, и пользователь узнал бы об этом уже по результату.
     */
    private fun applyWorkdir(dir: String) {
        val clean = Workdirs.normalize(dir)
        when {
            clean.isBlank() -> showMessage(getString(R.string.workdir_empty))
            !Workdirs.isAbsolute(clean) -> showMessage(getString(R.string.workdir_relative))
            turnRunning -> showMessage(getString(R.string.turn_in_progress))
            clean == Workdirs.normalize(connection.workingDir(sessionId).orEmpty()) ->
                showMessage(getString(R.string.workdir_same))
            else -> lifecycleScope.launch {
                connection.changeWorkingDir(sessionId, clean)
                    .onSuccess { showWorkdirResult(getString(R.string.workdir_changed, clean), clean, true) }
                    .onFailure { error -> showWorkdirFailure(clean, error) }
            }
        }
    }

    private fun showWorkdirFailure(dir: String, error: Throwable) {
        // Единственный случай, где у отказа есть полезное продолжение: старый
        // сервер не умеет менять папку открытого чата, но новую сессию в этой
        // папке начать можно.
        val unsupported = error is WorkdirUnsupported
        showWorkdirResult(error.displayMessage(), dir, offerForNew = unsupported)
    }

    /**
     * Итог смены пути, а при удаче ещё и предложение сделать его путём по
     * умолчанию.
     *
     * Само действие касается только этого чата: пользователь мог открыть чат
     * проекта, который лежит не там, где остальные, и молча переписать
     * настройку «рабочий каталог для новых чатов» означало бы подменить его выбор.
     */
    private fun showWorkdirResult(text: String, dir: String, offerForNew: Boolean) {
        val bar = Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG)
        if (offerForNew) {
            bar.setAction(R.string.workdir_for_new) {
                prefs.workdir = dir
                showMessage(getString(R.string.workdir_default_saved, dir))
            }
        }
        bar.show()
    }

    // --- мелочи -----------------------------------------------------------

    // Разделитель дробной части в суммах держим «точка»: число участвует в сверках
    // с сервером, поэтому локаль с запятой тут только мешает.
    private fun formatMoney(amount: Double): String =
        String.format(Locale.US, "%.4f", amount).trimEnd('0').trimEnd('.')

    private fun showMessage(text: String) {
        if (text.isBlank()) return
        Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG).show()
    }

    private fun hideKeyboard() {
        val manager = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        manager.hideSoftInputFromWindow(binding.inputText.windowToken, 0)
    }

    private fun showKeyboard() {
        val manager = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        manager.showSoftInput(binding.inputText, InputMethodManager.SHOW_IMPLICIT)
    }

    companion object {
        const val EXTRA_SESSION_ID = "session_id"

        /** Куда ложится намерение «лента прилипла к концу» при пересоздании. */
        private const val STATE_STICK = "stick_to_bottom"

        /**
         * Большая сторона растра для полноэкранного просмотра. Дальше нет
         * смысла: на экране телефона детали всё равно мельче пикселя, а держать
         * в памяти оригинал из 4000 px дороже, чем один раз докодить.
         */
        private const val FULL_VIEW_PX = 1600

        /**
         * Минимальный промежуток между обновлениями ленты. 90 мс — это примерно
         * шесть кадров: текст прибывает плавно, а DiffUtil с раскладкой
         * TextView отрабатывают не десятки раз в секунду.
         */
        private const val RENDER_MIN_MS = 90L

        /**
         * Допуск при проверке «мы в конце ленты», в dp. Нужен из-за округления
         * раскладки: край элемента может встать на пиксель ниже границы
         * просмотренной области, и без допуска кнопка осталась бы видной, хотя
         * прокручивать уже некуда.
         */
        private const val SCROLL_EDGE_SLACK_DP = 4f

        /**
         * Сколько раз подряд просить ленту встать на край, если раскладка ещё не
         * дошла до последнего элемента. Больше трёх кадров это уже заметно как
         * подёргивание, а дальше лента доедет сама на следующем обновлении.
         */
        private const val MAX_EDGE_PASSES = 3
    }
}
