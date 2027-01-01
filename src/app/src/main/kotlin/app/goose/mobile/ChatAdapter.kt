package app.goose.mobile

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.TextUtils
import android.text.util.Linkify
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import app.goose.acp.PlanStatus
import app.goose.acp.ToolStatus
import app.goose.mobile.databinding.ItemAgentBinding
import app.goose.mobile.databinding.ItemErrorBinding
import app.goose.mobile.databinding.ItemNoticeBinding
import app.goose.mobile.databinding.ItemPlanBinding
import app.goose.mobile.databinding.ItemThoughtBinding
import app.goose.mobile.databinding.ItemToolBinding
import app.goose.mobile.databinding.ItemUserBinding
import app.goose.mobile.databinding.ItemUserThumbBinding
import io.noties.markwon.Markwon
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.linkify.LinkifyPlugin

/**
 * Транскрипт чата. Тип строки выбирается по [ItemKind], содержимое — только
 * текстом: протокол может прислать что угодно, а нам нужно это прочитать.
 */
class ChatAdapter(
    context: Context,
    private val onToggleDetails: (ChatItem) -> Unit,
    private val onOpenImage: (Attachment) -> Unit,
    private val onOpenLink: (String) -> Unit,
    private val onEditMessage: (ChatItem) -> Unit,
) : ListAdapter<ChatItem, RecyclerView.ViewHolder>(DIFF) {

    private val markwon: Markwon = Markwon.builder(context)
        .usePlugin(TablePlugin.create(context))
        .usePlugin(LinkifyPlugin.create())
        .build()

    override fun getItemCount(): Int = super.getItemCount()

    override fun getItemViewType(position: Int): Int = when (getItem(position).kind) {
        ItemKind.USER -> TYPE_USER
        ItemKind.AGENT -> TYPE_AGENT
        ItemKind.THOUGHT -> TYPE_THOUGHT
        ItemKind.TOOL -> TYPE_TOOL
        ItemKind.PLAN -> TYPE_PLAN
        ItemKind.ERROR -> TYPE_ERROR
        ItemKind.NOTICE -> TYPE_NOTICE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_USER -> UserHolder(ItemUserBinding.inflate(inflater, parent, false))
            TYPE_AGENT -> AgentHolder(ItemAgentBinding.inflate(inflater, parent, false))
            TYPE_THOUGHT -> ThoughtHolder(ItemThoughtBinding.inflate(inflater, parent, false))
            TYPE_TOOL -> ToolHolder(ItemToolBinding.inflate(inflater, parent, false))
            TYPE_PLAN -> PlanHolder(ItemPlanBinding.inflate(inflater, parent, false))
            TYPE_ERROR -> ErrorHolder(ItemErrorBinding.inflate(inflater, parent, false))
            else -> NoticeHolder(ItemNoticeBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = getItem(position)
        when (holder) {
            is UserHolder -> holder.bind(item)
            is AgentHolder -> holder.bind(item)
            is ThoughtHolder -> holder.bind(item)
            is ToolHolder -> holder.bind(item)
            is PlanHolder -> holder.bind(item)
            is ErrorHolder -> holder.bind(item)
            is NoticeHolder -> holder.bind(item)
        }
    }

    private inner class UserHolder(private val binding: ItemUserBinding) :
        RecyclerView.ViewHolder(binding.root) {

        init {
            binding.bubbleText.enableLinkTaps(onOpenLink)
        }

        fun bind(item: ChatItem) {
            val context = binding.root.context

            // Текст может отсутствовать: ход «что на картинке?» состоит только из
            // вложения, и пустой пузырь с фоном выглядел бы как тёмное пятно.
            // Текст пользователя — не markdown, но ссылки в нём люди пишут
            // словами: «глянь example.com/x». Linkify кладёт те же URLSpan, что
            // markdown у агента, и тап по ним ловит enableLinkTaps; никакого
            // LinkMovementMethod при этом не появляется — выделение остаётся.
            if (binding.bubbleText.tag != item.text) {
                binding.bubbleText.tag = item.text
                val spanned = SpannableString(item.text)
                Linkify.addLinks(spanned, Linkify.WEB_URLS or Linkify.EMAIL_ADDRESSES)
                binding.bubbleText.text = spanned
            }
            binding.bubbleText.visibility = if (item.text.isBlank()) View.GONE else View.VISIBLE

            // Метка «изменено» и вход в правку. Кнопкой, а не долгим нажатием:
            // длинное нажатие в пузыре занято выделением текста, и отдать его
            // означало бы лишить человека возможности скопировать свой же вопрос.
            binding.bubbleEdited.visibility = if (item.edited) View.VISIBLE else View.GONE
            binding.editAction.visibility = if (item.text.isNotBlank()) View.VISIBLE else View.GONE
            binding.editAction.setOnClickListener { onEditMessage(item) }

            val images = item.attachments.filter { it.kind == AttachmentKind.IMAGE }
            binding.attachImages.removeAllViews()
            binding.attachImages.visibility = if (images.isEmpty()) View.GONE else View.VISIBLE
            val edge = (context.resources.displayMetrics.density * THUMB_DP * 2).toInt()
            for (image in images) {
                val thumb = ItemUserThumbBinding.inflate(
                    LayoutInflater.from(context),
                    binding.attachImages,
                    false,
                )
                val bitmap = Thumbnails.bitmap(image, edge)
                if (bitmap != null) {
                    thumb.thumb.setImageBitmap(bitmap)
                } else {
                    // Раскодировать не удалось (формат, о котором узнали поздно) —
                    // оставляем серую плашку: сообщение о том, что картинка была,
                    // важнее чем пустое место.
                    thumb.thumb.setBackgroundColor(ContextCompat.getColor(context, R.color.surface_alt))
                }
                thumb.thumb.contentDescription =
                    context.getString(R.string.attachment_file_line, image.label)
                thumb.thumb.setOnClickListener { onOpenImage(image) }
                binding.attachImages.addView(thumb.thumb)
            }

            val files = item.attachments.filter { it.kind == AttachmentKind.TEXT }
            binding.attachFiles.removeAllViews()
            binding.attachFiles.visibility = if (files.isEmpty()) View.GONE else View.VISIBLE
            for (file in files) {
                binding.attachFiles.addView(
                    TextView(context).apply {
                        text = context.getString(R.string.attachment_file_line, file.label)
                        setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                        textSize = 13f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                        maxWidth = (context.resources.displayMetrics.density * 260).toInt()
                    },
                )
            }
        }
    }

    private inner class AgentHolder(private val binding: ItemAgentBinding) :
        RecyclerView.ViewHolder(binding.root) {

        init {
            binding.agentText.enableLinkTaps(onOpenLink)
        }

        fun bind(item: ChatItem) {
            // Курсор в конце потока: видно, что агент ещё пишет.
            val text = if (item.streaming) item.text + " ▍" else item.text
            // setMarkdown пересобирает ВЕСЬ текст сообщения: commonmark парсит
            // его заново, TextView заново мёрит и раскладывает строки. На длинном
            // ответе при прокрутке это десятки парсингов подряд, поэтому готовый
            // результат переиспользуем — тег хранит последний отрисованный текст.
            if (binding.agentText.tag == text) return
            binding.agentText.tag = text
            markwon.setMarkdown(binding.agentText, text)
        }
    }

    private inner class ThoughtHolder(private val binding: ItemThoughtBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(item: ChatItem) {
            // Карточка на ход одна, и пользователь мог развернуть её в середине
            // хода: повторная привязка обязана сохранить это состояние, а не
            // вернуть свёрнутый вид.
            binding.thoughtLabel.setText(
                if (item.streaming) R.string.thought_running else R.string.thought,
            )
            // Пока карточка свернута, текст в TextView не кладём: поле с
            // textIsSelectable перекладывается целиком, а на стриминге это
            // происходит несколько раз в секунду — ровно те лишние раскладки,
            // из-за которых лента дёргалась. При разворачивании bind вызывается
            // заново (expanded входит в равенство ChatItem), текст появится там.
            if (item.expanded) binding.thoughtText.text = item.text
            binding.thoughtText.visibility = if (item.expanded) View.VISIBLE else View.GONE
            binding.thoughtToggle.setText(
                if (item.expanded) R.string.collapse_thought else R.string.expand_thought,
            )
            // Кнопка внизу — не второй переключатель «развернуть/свернуть», а
            // только «свернуть»: в свёрнутом состоянии её не видно, поэтому
            // текст у неё неподвижный и expand-строку она не получает.
            binding.thoughtFooter.visibility = if (item.expanded) View.VISIBLE else View.GONE
            val toggle = View.OnClickListener { onToggleDetails(item) }
            binding.thoughtToggle.setOnClickListener(toggle)
            binding.thoughtHeader.setOnClickListener(toggle)
            binding.thoughtCollapse.setOnClickListener(toggle)
        }
    }

    private inner class ToolHolder(private val binding: ItemToolBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(item: ChatItem) {
            val context = binding.root.context
            val tool = item.tool ?: return
            val label = tool.title.ifBlank { tool.name ?: tool.id }
            binding.toolTitle.text = when {
                tool.kind.name.isNotBlank() && tool.kind.name != "OTHER" ->
                    "${tool.kind.name.lowercase()}: $label"
                else -> label
            }
            binding.toolStatus.text = statusLabel(context, tool.status)
            val color = when (tool.status) {
                ToolStatus.COMPLETED -> R.color.status_ok
                ToolStatus.FAILED -> R.color.status_bad
                else -> R.color.status_wait
            }
            binding.toolDot.background.mutate()
                .setTint(ContextCompat.getColor(context, color))

            val subtitle = tool.subtitle()
            binding.toolSubtitle.text = subtitle.orEmpty()
            binding.toolSubtitle.visibility = if (subtitle.isNullOrBlank()) View.GONE else View.VISIBLE

            val details = tool.body()
            val hasDetails = !details.isNullOrBlank()
            binding.toolDetails.text = details.orEmpty()
            binding.toolDetails.visibility = if (hasDetails && item.expanded) View.VISIBLE else View.GONE
            binding.toolToggle.visibility = if (hasDetails) View.VISIBLE else View.GONE
            binding.toolToggle.text = context.getString(
                if (item.expanded) R.string.hide_details else R.string.show_details,
            )
            binding.toolToggle.setOnClickListener { onToggleDetails(item) }
            binding.root.setOnClickListener { if (hasDetails) onToggleDetails(item) }
        }

        private fun statusLabel(context: Context, status: ToolStatus): String = when (status) {
            ToolStatus.PENDING -> context.getString(R.string.tool_pending)
            ToolStatus.IN_PROGRESS -> context.getString(R.string.tool_in_progress)
            ToolStatus.COMPLETED -> context.getString(R.string.tool_completed)
            ToolStatus.FAILED -> context.getString(R.string.tool_failed)
            ToolStatus.UNKNOWN -> status.name.lowercase()
        }
    }

    private inner class PlanHolder(private val binding: ItemPlanBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(item: ChatItem) {
            val done = item.entries.count { it.status == PlanStatus.COMPLETED }
            binding.planTitle.text = binding.root.context
                .getString(R.string.plan_progress, done, item.entries.size)
            binding.planText.text = item.entries.joinToString("\n") { entry ->
                "${marker(entry.status)} ${entry.content}"
            }
        }

        private fun marker(status: PlanStatus): String = when (status) {
            PlanStatus.COMPLETED -> "☑"
            PlanStatus.IN_PROGRESS -> "▶"
            PlanStatus.FAILED -> "✗"
            PlanStatus.PENDING -> "☐"
            PlanStatus.UNKNOWN -> "•"
        }
    }

    private inner class ErrorHolder(private val binding: ItemErrorBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(item: ChatItem) {
            binding.errorText.text = item.text
        }
    }

    private inner class NoticeHolder(private val binding: ItemNoticeBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(item: ChatItem) {
            binding.noticeText.text = item.text
        }
    }

    companion object {
        private const val TYPE_USER = 0
        private const val TYPE_AGENT = 1
        private const val TYPE_THOUGHT = 2
        private const val TYPE_TOOL = 3
        private const val TYPE_PLAN = 4
        private const val TYPE_ERROR = 5
        private const val TYPE_NOTICE = 6

        /** Сторона миниатюры в.dp — так же задан размер в item_user_thumb.xml. */
        private const val THUMB_DP = 96

        private val DIFF = object : DiffUtil.ItemCallback<ChatItem>() {
            override fun areItemsTheSame(oldItem: ChatItem, newItem: ChatItem) = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: ChatItem, newItem: ChatItem) = oldItem == newItem
        }
    }
}
