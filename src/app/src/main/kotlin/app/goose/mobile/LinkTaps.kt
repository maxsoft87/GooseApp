package app.goose.mobile

import android.annotation.SuppressLint
import android.text.Spanned
import android.text.style.URLSpan
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.TextView
import kotlin.math.abs

/**
 * Тапы по ссылкам в тексте, который можно выделять.
 *
 * Ссылки в чате кладутся в текст спанами: markdown-ссылку делает `LinkSpan`,
 * а голый адрес из текста — `LinkifyPlugin`; оба — потомки `URLSpan`, так что
 * адрес href читается одинаково. Но спан сам по себе ничего не открывает: его
 * `onClick` дёргает метод прокрутки текста, а у нас там `ArrowKeyMovementMethod`
 * (его ставит `textIsSelectable`), который про спаны не знает. Отсюда и
 * «ссылка не работает, даже попытки перейти нет»: событие касается TextView, а
 * до ссылки никому нет дела.
 *
 * Ставить вместо него `LinkMovementMethod` нельзя: он один на весь текст и
 * умеет либо ссылки, либо выделение, — а выделение в чате нужнее (скопировать
 * путь, команду, номер ошибки). Поэтому перехват делаем слушателем касаний,
 * который вызывается ДО обработки TextView:
 *
 *  - DOWN записывает точку и ссылку под пальцем (если она там есть);
 *  - MOVE с уходом дальше touch slop ссылку забывает — это жест прокрутки или
 *    выделения, и трогать его нельзя;
 *  - UP по той же ссылке возвращает `true`, то есть событие до TextView не
 *    доходит: ссылка открывается, а курсор и выделение остаются в покое.
 *
 * Всё остальное время слушатель возвращает `false` и не мешает ни TextView, ни
 * RecyclerView: перехват чужого жеста — как раз то, из-за ленты раньше ломались
 * прокрутка и выделение.
 */
@SuppressLint("ClickableViewAccessibility") // клик здесь — ссылка, а не кнопка; performClick не нужен
fun TextView.enableLinkTaps(onLink: (String) -> Unit) {
    val slop = ViewConfiguration.get(context).scaledTouchSlop
    var downX = 0f
    var downY = 0f
    var target: String? = null

    setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                target = urlAt(event.x, event.y)
                false
            }

            MotionEvent.ACTION_MOVE -> {
                // Палец ушёл — это скролл или выделение пальцем, не тап.
                if (target != null && (abs(event.x - downX) > slop || abs(event.y - downY) > slop)) {
                    target = null
                }
                false
            }

            MotionEvent.ACTION_UP -> {
                val link = target
                target = null
                val still = abs(event.x - downX) <= slop && abs(event.y - downY) <= slop
                if (link != null && still) {
                    onLink(link)
                    true
                } else {
                    false
                }
            }

            // CANCEL — жест забрал родитель (лента пошла прокруткой).
            else -> {
                target = null
                false
            }
        }
    }
}

/**
 * Ссылка под точкой (координаты слушателя, то есть относительно вида).
 *
 * Offset считаем по строке раскладки; тап правее короткой строки попадает в её
 * конец, поэтому границу строки проверяем — иначе ссылка открывалась бы тапом
 * по пустому месту рядом с ней.
 */
private fun TextView.urlAt(x: Float, y: Float): String? {
    val spanned = text as? Spanned ?: return null
    val layout = layout ?: return null
    val px = x - totalPaddingLeft + scrollX
    val py = y - totalPaddingTop + scrollY
    if (px < 0f || py < 0f) return null
    val line = layout.getLineForVertical(py.toInt())
    if (px > layout.getLineRight(line) + resources.displayMetrics.density) return null
    val offset = layout.getOffsetForHorizontal(line, px)
    val spans = spanned.getSpans(offset, offset, URLSpan::class.java)
    return spans.firstOrNull { spanned.getSpanStart(it) <= offset && offset < spanned.getSpanEnd(it) }
        ?.url
        ?.takeIf { it.isNotBlank() }
}

/**
 * Адрес ссылки из текста чата в виде, пригодном для браузера.
 *
 * Goose пишет и `https://example.com`, и `example.com/docs`, и `mailto:`.
 * `ACTION_VIEW` понимает только полную схему, поэтому адресу без схемы
 * дописываем `https://` — как это делают мессенджеры.
 *
 * Отдельный объект затем, чтобы правило можно было проверить тестом, без
 * Android: ссылка в сообщении читается вместе с пунктуацией, и
 * «смотри (https://x.ru/y).» без очистки увезла бы в адрес скобку и точку, а
 * «`https://x.ru/y`» — кавычки. Обёртку снимаем с обоих концов, потому что и
 * открывающая скобка, и закрывающая к адресу отношения не имеют.
 */
internal object ChatLinks {

    /** Чем ссылку оборачивают слева — в адресе такого быть не может. */
    private const val OPEN = "`([{<«\"'"

    /** Чем она обрывается справа: пунктуация предложения и закрывающая обёртка. */
    private const val CLOSE = ".,;:!?)]}>»\"'`"

    /**
     * Схемы, которым доверяем: их пишет goose и их понимает `ACTION_VIEW`.
     *
     * По RFC схема — любое «буква + буквы/цифры/+-.», и `example.com:8080/ui`
     * синтаксически тоже схема, только открывать её нечем. Поэтому список
     * закрытый: всё остальное считаем голым адресом и дописываем `https://`.
     */
    private val SCHEMES = setOf("http", "https", "mailto", "tel")

    fun normalize(raw: String): String? {
        var link = raw.trim()
        while (link.isNotEmpty() && link.first() in OPEN) {
            link = link.substring(1)
        }
        while (link.isNotEmpty() && link.last() in CLOSE) {
            link = link.substring(0, link.length - 1)
        }
        if (link.isEmpty()) return null
        return if (schemeOf(link) in SCHEMES) link else "https://$link"
    }

    /** Схема до первого двоеточия или `null`, если её там нет. */
    private fun schemeOf(link: String): String? {
        val colon = link.indexOf(':')
        if (colon <= 0 || !link[0].isLetter()) return null
        val head = link.substring(0, colon)
        if (!head.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return null
        return head.lowercase()
    }
}
