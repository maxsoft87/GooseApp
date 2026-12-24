package app.goose.mobile

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.goose.acp.LinkInfo
import app.goose.acp.TransportConfig
import app.goose.acp.buildHttpClient
import app.goose.mobile.databinding.ActivitySettingsBinding
import com.google.android.material.snackbar.Snackbar
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Настройки подключения и поведения.
 *
 * Поля сохраняются, когда экран уходит: печатать и не жимать «Сохранить» —
 * нормально на телефоне. Проверка соединения ходит на /status, который goose
 * serve отдаёт текстом «ok».
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: Prefs
    private lateinit var connection: GooseConnection

    private var snapshotUrl = ""
    private var snapshotKey = ""
    private var snapshotCert = false

    private var probeClient: OkHttpClient? = null
    private var probeClientInsecure = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val app = application as GooseApp
        prefs = app.prefs
        connection = app.connection

        binding.toolbar.setNavigationOnClickListener { finish() }

        snapshotUrl = prefs.serverUrl
        snapshotKey = prefs.secretKey
        snapshotCert = prefs.allowAnyCert

        binding.inputUrl.setText(prefs.serverUrl)
        binding.inputKey.setText(prefs.secretKey)
        binding.inputWorkdir.setText(prefs.workdir)
        binding.switchAnyCert.isChecked = prefs.allowAnyCert
        binding.switchAutoApprove.isChecked = prefs.autoApprove
        binding.switchShowTools.isChecked = prefs.showTools
        binding.switchKeepAlive.isChecked = prefs.keepAlive
        binding.themeGroup.check(
            when (prefs.theme) {
                Prefs.THEME_LIGHT -> R.id.radioLight
                Prefs.THEME_DARK -> R.id.radioDark
                else -> R.id.radioSystem
            },
        )
        binding.versionText.text = getString(
            R.string.settings_app_version,
            BuildConfig.VERSION_NAME,
            BuildConfig.BUILD_CODE,
            BuildConfig.GIT_SHA,
        )
        binding.probeResult.visibility = View.GONE

        binding.btnTest.setOnClickListener { testConnection() }
        binding.batteryRow.setOnClickListener { openBatterySettings() }

        // Переключатели применяем сразу: они недвусмысленные.
        binding.switchAnyCert.setOnCheckedChangeListener { _, checked ->
            prefs.allowAnyCert = checked
            probeClient = null
            connection.reconfigure()
        }
        binding.switchAutoApprove.setOnCheckedChangeListener { _, checked ->
            prefs.autoApprove = checked
        }
        binding.switchShowTools.setOnCheckedChangeListener { _, checked ->
            prefs.showTools = checked
        }
        binding.switchKeepAlive.setOnCheckedChangeListener { _, checked ->
            prefs.keepAlive = checked
            // Страж либо нужен прямо сейчас, либо больше не нужен — решение
            // принимает GooseConnection по текущему состоянию соединения.
            connection.setKeepAlive(checked)
        }
        binding.themeGroup.setOnCheckedChangeListener { _, id ->
            prefs.theme = when (id) {
                R.id.radioLight -> Prefs.THEME_LIGHT
                R.id.radioDark -> Prefs.THEME_DARK
                else -> Prefs.THEME_SYSTEM
            }
            prefs.applyTheme()
        }
        binding.inputUrl.doAfterTextChanged { binding.probeResult.visibility = View.GONE }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                connection.link.collect { renderLink(it) }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        val url = binding.inputUrl.text?.toString().orEmpty().trim()
        val key = binding.inputKey.text?.toString().orEmpty().trim()
        prefs.serverUrl = url
        prefs.secretKey = key
        prefs.workdir = binding.inputWorkdir.text?.toString().orEmpty().trim()

        if (url != snapshotUrl || key != snapshotKey || prefs.allowAnyCert != snapshotCert) {
            snapshotUrl = url
            snapshotKey = key
            snapshotCert = prefs.allowAnyCert
            connection.reconfigure()
        }
    }

    private fun renderLink(link: LinkInfo) {
        val server = if (link.ready) {
            listOfNotNull(link.agent?.label(), prefs.serverUrl.takeIf { it.isNotBlank() })
                .joinToString(" · ")
        } else {
            getString(R.string.settings_server_none)
        }
        binding.serverInfo.text = server
    }

    // --- проверка соединения ---------------------------------------------

    private fun testConnection() {
        val config = TransportConfig(
            baseUrl = binding.inputUrl.text?.toString().orEmpty(),
            secretKey = binding.inputKey.text?.toString().orEmpty(),
            allowAnyCert = binding.switchAnyCert.isChecked,
        )
        val base = config.httpUrl
        if (base == null) {
            showProbe(getString(R.string.probe_bad_url))
            return
        }
        binding.btnTest.isEnabled = false
        showProbe(getString(R.string.connecting))
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) { probe(base, config) }
            binding.btnTest.isEnabled = true
            outcome.onSuccess { code ->
                showProbe(getString(R.string.probe_ok, code))
                connection.reconfigure()
            }.onFailure { error ->
                showProbe(getString(R.string.probe_fail, error.message ?: error.javaClass.simpleName))
            }
        }
    }

    /**
     * /status и /health — оба текстовые и не требуют ACP-рукопожатия. Если
     * сервер отвечает 404 на /status, пробуем /health: ответ всё равно «ok».
     */
    private suspend fun probe(base: HttpUrl, config: TransportConfig): Result<Int> =
        runCatching { probeBlocking(base, config) }

    private fun probeBlocking(base: HttpUrl, config: TransportConfig): Int {
        val client = probeClient(config)
        val prefix = base.encodedPath.removeSuffix("/acp").trimEnd('/')
        val paths = listOf("$prefix/status", "$prefix/health")
        var lastStatus = 0
        var lastError: Exception? = null
        for (path in paths) {
            val raw = "${base.scheme}://${base.host}:${base.port}$path"
            val url = raw.toHttpUrlOrNull()
                ?: throw IllegalArgumentException(getString(R.string.probe_bad_url))
            val request = Request.Builder()
                .url(url)
                .header("Accept", "text/plain")
                .apply { if (config.secretKey.isNotBlank()) header(TransportConfig.HEADER_KEY, config.secretKey) }
                .get()
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    lastStatus = response.code
                    if (response.isSuccessful) return response.code
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (lastStatus != 0) return lastStatus
        throw (lastError ?: IllegalStateException("no answer"))
    }

    private fun probeClient(config: TransportConfig): OkHttpClient {
        val cached = probeClient
        if (cached != null && probeClientInsecure == config.allowAnyCert) return cached
        val fresh = buildHttpClient(config).newBuilder()
            .readTimeout(10, TimeUnit.SECONDS)
            // WebSocket-пинг для обычного GET только мешает.
            .pingInterval(0, TimeUnit.SECONDS)
            .build()
        probeClient = fresh
        probeClientInsecure = config.allowAnyCert
        return fresh
    }

    private fun showProbe(text: String) {
        binding.probeResult.visibility = View.VISIBLE
        binding.probeResult.text = text
    }

    // --- батарея EMUI -----------------------------------------------------

    /**
     * Белый список оптимизации батареи и автозапуск EMUI. Вся логика в
     * [BatteryHelp] — оттуда же её вызывает [SessionsActivity] сразу после
     * первого подключения, когда до настроек пользователь ещё не дошёл.
     */
    private fun openBatterySettings() {
        prefs.batteryHintShown = true
        val text = when (BatteryHelp.open(this)) {
            BatteryHelp.Result.Opened -> R.string.settings_battery_done
            BatteryHelp.Result.NothingOpened -> R.string.settings_battery_manual
        }
        Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG).show()
    }
}
