package app.goose.mobile

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import app.goose.mobile.databinding.ItemSessionBinding
import app.goose.acp.Iso8601
import app.goose.acp.SessionInfo
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Список сессий: заголовок, каталог, короткий id и время последнего обновления. */
class SessionAdapter(
    private val onOpen: (SessionInfo) -> Unit,
    private val onLongPress: (SessionInfo) -> Unit,
) : ListAdapter<SessionInfo, SessionAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemSessionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(private val binding: ItemSessionBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(info: SessionInfo) {
            val context = binding.root.context
            val fallback = info.cwd.substringAfterLast('/').ifBlank { info.cwd }
            binding.sessionTitle.text = info.title?.takeIf { it.isNotBlank() }
                ?: fallback.ifBlank { context.getString(R.string.session_untitled) }
            binding.sessionCwd.text = info.cwd.ifBlank { "—" }
            binding.sessionCwd.visibility = if (info.cwd.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
            binding.sessionId.text = info.sessionId.take(8)
            binding.sessionDate.text = formatStamp(context, info.updatedAt)

            binding.root.setOnClickListener { onOpen(info) }
            binding.root.setOnLongClickListener {
                onLongPress(info)
                true
            }
        }
    }

    companion object {
        private const val DAY_MILLIS = 24L * 60 * 60 * 1000

        // SimpleDateFormat не потокобезопасен, но onBindViewHolder у RecyclerView
        // вызывается только в основном потоке — одним экземпляром пользоваться можно.
        //
        // Форматы держим в кэше по локали, а не в статическом поле: пользователь
        // может переключить язык, не убивая процесс (в том числе через per-app
        // language в Android 13), и тогда захардкоженная при запуске локаль
        // показывала бы «дек» вместо «декабря» до следующего старта.
        private var cachedFormats: Formats? = null
        private var cachedTag: String? = null

        private class Formats(locale: Locale) {
            val time = SimpleDateFormat("HH:mm", locale)
            val dayMonth = SimpleDateFormat("d MMMM", locale)
            val full = SimpleDateFormat("d MMM yyyy", locale)
        }

        private fun formats(): Formats {
            val locale = Locale.getDefault()
            val tag = locale.toLanguageTag()
            cachedFormats?.let { if (cachedTag == tag) return it }
            return Formats(locale).also {
                cachedFormats = it
                cachedTag = tag
            }
        }

        /**
         * goose отдаёт updatedAt в ISO-8601; если разобрать не вышли — показываем
         * строку как есть, пустое место в списке хуже некрасивой даты.
         *
         * `java.time` тут не при чём сознательно: он в Android только с API 26, а
         * minSdk у нас 24 — на устройстве до Android 8 список сессий падал бы
         * `NoClassDefFoundError`. Эпоху считает [Iso8601] в модуле :acp (там это
         * покрыто тестами), а формат берём из `SimpleDateFormat`, который живёт
         * с API 1.
         */
        fun formatStamp(context: Context, value: String?): String {
            if (value.isNullOrBlank()) return ""
            val millis = Iso8601.epochMillis(value) ?: return value
            return stamp(context, millis, System.currentTimeMillis())
        }

        /**
         * Сегодня — только часы, вчера — «вчера», в этом году — день и месяц,
         * дальше — с годом. На узком экране телефона «14:32» читается лучше,
         * чем «21.12 14:32», а год нужен только для старых сессий.
         */
        internal fun stamp(context: Context, at: Long, now: Long): String {
            val fmt = formats()
            return when {
                at >= midnightOf(now) -> fmt.time.format(Date(at))
                at >= midnightOf(now - DAY_MILLIS) -> context.getString(R.string.when_yesterday)
                isSameYear(at, now) -> fmt.dayMonth.format(Date(at))
                else -> fmt.full.format(Date(at))
            }
        }

        private fun midnightOf(millis: Long): Long = Calendar.getInstance().apply {
            timeInMillis = millis
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        private fun isSameYear(a: Long, b: Long): Boolean {
            val first = Calendar.getInstance().apply { timeInMillis = a }
            val second = Calendar.getInstance().apply { timeInMillis = b }
            return first.get(Calendar.YEAR) == second.get(Calendar.YEAR)
        }

        private val DIFF = object : DiffUtil.ItemCallback<SessionInfo>() {
            override fun areItemsTheSame(oldItem: SessionInfo, newItem: SessionInfo) =
                oldItem.sessionId == newItem.sessionId

            override fun areContentsTheSame(oldItem: SessionInfo, newItem: SessionInfo) =
                oldItem == newItem
        }
    }
}
