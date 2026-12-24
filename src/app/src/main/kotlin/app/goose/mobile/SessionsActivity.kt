package app.goose.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import app.goose.acp.LinkInfo
import app.goose.acp.LinkState
import app.goose.acp.SessionInfo
import app.goose.mobile.databinding.ActivitySessionsBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

/**
 * Главный экран: список сессий сервера.
 *
 * Экран тонкий — весь список и всё соединение живут в [GooseConnection], сюда
 * только приходят готовые состояния.
 */
class SessionsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySessionsBinding
    private lateinit var connection: GooseConnection
    private lateinit var prefs: Prefs
    private lateinit var adapter: SessionAdapter

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* отказ — живём без уведомлений */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySessionsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val app = application as GooseApp
        connection = app.connection
        prefs = app.prefs

        adapter = SessionAdapter(
            onOpen = { info -> openSession(info) },
            onLongPress = { info -> confirmDelete(info) },
        )
        binding.sessionList.layoutManager = LinearLayoutManager(this)
        binding.sessionList.adapter = adapter

        binding.refresh.setOnRefreshListener {
            connection.ensureConnected()
            lifecycleScope.launch { refresh() }
        }
        binding.fabNew.setOnClickListener { createSession() }
        binding.emptyText.setOnClickListener { openSettings() }

        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_refresh -> {
                    connection.ensureConnected()
                    lifecycleScope.launch { refresh() }
                    true
                }
                R.id.action_settings -> {
                    openSettings()
                    true
                }
                else -> false
            }
        }

        askNotificationsIfNeeded()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { connection.link.collect { renderLink(it) } }
                launch { connection.sessions.collect { renderSessions(it) } }
                launch { connection.errors.collect { showMessage(it) } }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!prefs.isConfigured) {
            binding.refresh.isRefreshing = false
            renderSessions(connection.sessions.value)
            return
        }
        connection.ensureConnected()
        lifecycleScope.launch { refresh() }
    }

    /** Открываем чат по уведомлению или по тапу на строке. */
    private fun openSession(info: SessionInfo) {
        startActivity(
            Intent(this, ChatActivity::class.java).putExtra(ChatActivity.EXTRA_SESSION_ID, info.sessionId),
        )
    }

    private fun createSession() {
        if (!prefs.isConfigured) {
            promptSettings()
            return
        }
        binding.fabNew.isEnabled = false
        lifecycleScope.launch {
            val result = connection.createSession()
            binding.fabNew.isEnabled = true
            result.onSuccess { sessionId ->
                startActivity(
                    Intent(this@SessionsActivity, ChatActivity::class.java)
                        .putExtra(ChatActivity.EXTRA_SESSION_ID, sessionId),
                )
            }.onFailure { error -> showMessage(error.message ?: getString(R.string.err_no_connection)) }
        }
    }

    private fun confirmDelete(info: SessionInfo) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_session_title)
            .setMessage(getString(R.string.delete_session_body, info.sessionId.take(8)))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    connection.deleteSession(info.sessionId)
                        .onSuccess { showMessage(getString(R.string.session_deleted)) }
                        .onFailure { error -> showMessage(error.message.orEmpty()) }
                }
            }
            .show()
    }

    private suspend fun refresh() {
        binding.refresh.isRefreshing = true
        connection.refreshSessions()
        // Сбросим индикатор после того, как список уже отрисован подписчиком.
        binding.refresh.isRefreshing = false
    }

    private fun renderLink(link: LinkInfo) {
        val color = when {
            link.ready -> R.color.status_ok
            link.state == LinkState.CONNECTING || link.state == LinkState.RECONNECTING -> R.color.status_wait
            else -> R.color.status_bad
        }
        binding.statusDot.background.mutate()
            .setTint(ContextCompat.getColor(this, color))

        val stateLabel = when {
            !prefs.isConfigured -> getString(R.string.server_not_configured)
            link.ready -> getString(R.string.connected)
            link.state == LinkState.CONNECTING -> getString(R.string.connecting)
            link.state == LinkState.RECONNECTING -> getString(R.string.reconnecting)
            else -> getString(R.string.disconnected)
        }
        val agent = link.agent?.label().orEmpty()
        binding.statusText.text = listOf(stateLabel, agent).filter { it.isNotBlank() }.joinToString(" · ")
        maybeAskBattery(link)
    }

    /**
     * Просьба не оптимизировать батарею — ровно один раз, при первом успешном
     * подключении.
     *
     * Раньше жаловаться бессмысленно (рваться ещё нечему), а позже человек уже
     * мог сам дойти до настроек. На EMUI без белого списка батареи фоновое
     * соединение засыпает вместе с экраном — это главная причина обрывов, поэтому
     * спрашиваем именно здесь, а не только на экране настроек.
     */
    private fun maybeAskBattery(link: LinkInfo) {
        if (!link.ready || prefs.batteryHintShown) return
        prefs.batteryHintShown = true
        if (BatteryHelp.isIgnoring(this)) return
        runCatching {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.battery_dialog_title)
                .setMessage(R.string.battery_dialog_text)
                .setNegativeButton(R.string.settings_battery_skip, null)
                .setPositiveButton(R.string.battery_dialog_open) { _, _ ->
                    if (BatteryHelp.open(this) == BatteryHelp.Result.NothingOpened) {
                        showMessage(getString(R.string.settings_battery_manual))
                    }
                }
                .show()
        }
    }

    private fun renderSessions(sessions: List<SessionInfo>) {
        adapter.submitList(sessions)
        binding.emptyText.visibility = if (sessions.isEmpty()) View.VISIBLE else View.GONE
        binding.emptyText.setText(
            if (prefs.isConfigured) R.string.sessions_empty else R.string.server_not_configured,
        )
    }

    private fun promptSettings() {
        Snackbar.make(binding.root, R.string.server_not_configured, Snackbar.LENGTH_LONG)
            .setAction(R.string.open_settings) { openSettings() }
            .show()
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun showMessage(text: String) {
        if (text.isBlank()) return
        Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG).show()
    }

    private fun askNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
