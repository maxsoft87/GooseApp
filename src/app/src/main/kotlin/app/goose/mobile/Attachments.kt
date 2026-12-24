package app.goose.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Что умеет вложение: картинка уходит в кадр отдельным image-блоком, а текст
 * подмешивается прямо в реплику — отдельного транспорта сервер для него не просит.
 */
enum class AttachmentKind { IMAGE, TEXT }

/**
 * Файл, готовый к отправке.
 *
 * [payload] для [AttachmentKind.IMAGE] — base64 без переносов ровно в том виде,
 * в каком он поедет в `session/prompt`; для [AttachmentKind.TEXT] — сам текст
 * файла. Разделение намеренное: сборкой кадров занимается :acp, а сюда попадает
 * уже упакованное содержимое.
 *
 * Равенство [payload] не учитывает — см. [equals].
 */
data class Attachment(
    val id: String,
    val kind: AttachmentKind,
    val mimeType: String,
    val label: String,
    val payload: String,
    val bytes: Int,
) {
    /**
     * base64 картинки из сравнения исключён.
     *
     * DiffUtil вызывает [equals] на каждую строку ленты при каждом кадре
     * стриминга (см. ChatAdapter.DIFF), а сравнивать мегабайтную строку — работа
     * вникуда: содержимое вложения за жизнь сообщения не меняется, так что
     * достаточно id, MIME-типа и подписи.
     */
    override fun equals(other: Any?): Boolean = other is Attachment &&
        other.id == id &&
        other.kind == kind &&
        other.mimeType == mimeType &&
        other.label == label &&
        other.bytes == bytes

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + bytes
        return result
    }
}

/** Причина отказа — под неё в UI отдельное сообщение, а не «что-то пошло не так». */
enum class RejectReason { UNSUPPORTED, TOO_LARGE, BROKEN }

sealed class PrepResult {
    data class Ready(val attachment: Attachment) : PrepResult()
    data class Rejected(val reason: RejectReason, val detail: String? = null) : PrepResult()
}

/**
 * Читает файл из выборщика и упаковывает в [Attachment].
 *
 * Телефонный модем и Wi-Fi тут ни при чём: всё делается на месте, до отправки.
 * Ключевое ограничение: картинка уезжает base64 поверх WebSocket, то есть
 * исходный растр в 4 МБ превратился бы в кадр на 5.3 МБ, а длинный кадр — это
 * уже риск, что ход не примет ни транспорт, ни модель. Поэтому размер приводим
 * здесь, до отправки: длинная сторона [MAX_EDGE], JPEG с подбором качества,
 * предел [MAX_IMAGE_BYTES]. Для скриншотов это компромисс — 1280 px остаются
 * читаемыми, а 4000 px экранного текста модели всё равно не нужны.
 */
object ImagePrep {

    /**
     * Больше четырёх вложений за ход: модель различает не количество, а смысл,
     * а размер кадра при этом растёт линейно.
     */
    const val MAX_COUNT = 4

    /** Длинная сторона после сжатия. */
    const val MAX_EDGE = 1280

    /** Потолок для картиночного содержимого до base64. */
    const val MAX_IMAGE_BYTES = 1_200_000

    /** Потолок для текстового вложения: свыше этого файл уже забивает контекст. */
    const val MAX_TEXT_BYTES = 200_000

    /** PNG выгоднее оставить PNG: JPEG по тексту скриншота размазывает буквы. */
    private const val PNG_KEEP_BYTES = 900_000

    /** MIME-типы, которые считаем текстом, хотя `text/` к ним не относится. */
    private val TEXT_MIMES = setOf(
        "application/json",
        "application/xml",
        "application/yaml",
        "application/x-yaml",
        "application/toml",
        "application/sql",
        "application/javascript",
        "application/typescript",
        "application/x-sh",
        "application/csv",
        "application/x-empty",
    )

    /** Расширения для случаев, когда выборщик MIME-тип не вернул. */
    private val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "log", "csv", "tsv", "json", "jsonl", "yaml", "yml",
        "toml", "xml", "html", "css", "sql", "sh", "bash", "zsh", "py", "kt", "kts",
        "java", "go", "rs", "js", "ts", "tsx", "jsx", "ini", "conf", "env", "gradle",
    )

    private var counter = 0L

    /** Читает файл по [uri] и готовит его к отправке. Тяжёлую работу делает на IO-диспетчере. */
    suspend fun read(context: Context, uri: Uri): PrepResult = withContext(Dispatchers.IO) {
        val mime = normalizeMime(context, uri)
        val label = displayName(context, uri)
        if (mime.startsWith("image/")) image(context, uri, mime, label)
        else text(context, uri, mime, label)
    }

    // --- картинки ---------------------------------------------------------

    private fun image(context: Context, uri: Uri, mime: String, label: String): PrepResult {
        val raw = runCatching { readAll(context, uri) }.getOrNull()
            ?: return PrepResult.Rejected(RejectReason.BROKEN, mime)
        if (raw.isEmpty()) return PrepResult.Rejected(RejectReason.BROKEN, mime)

        // Небольшой PNG отдаём как есть: перекодировка только навредит, а
        // прозрачность JPEG потерял бы.
        if (mime == "image/png" && raw.size <= PNG_KEEP_BYTES) {
            return PrepResult.Ready(
                Attachment(newId(), AttachmentKind.IMAGE, "image/png", label, encode(raw), raw.size),
            )
        }

        val bitmap = decodeSampled(raw, MAX_EDGE)
            ?: return PrepResult.Rejected(RejectReason.BROKEN, mime)
        var current = bitmap
        val rotated = runCatching { rotate(context, uri, current) }.getOrDefault(current)
        if (rotated !== current) {
            current.recycle()
            current = rotated
        }
        val bytes = compressWithin(current, MAX_EDGE) ?: compressWithin(current, MAX_EDGE / 2)
        current.recycle()
        if (bytes == null) return PrepResult.Rejected(RejectReason.TOO_LARGE, label)
        return PrepResult.Ready(
            Attachment(newId(), AttachmentKind.IMAGE, "image/jpeg", label, encode(bytes), bytes.size),
        )
    }

    /**
     * Разбор растра с понижением разрешения прямо на декодировании.
     *
     * `inSampleSize` читает картинку уменьшенной за один проход, тогда как
     * сначала полный decode(), а потом createScaledBitmap() на 12-МП снимке — это
     * пик памяти под 50 МБ на телефон, где EMUI снимает процесс за такое без колебаний.
     */
    private fun decodeSampled(raw: ByteArray, edge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, edge)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
    }

    internal fun sampleSize(width: Int, height: Int, edge: Int): Int {
        var sample = 1
        while (max(width, height) / (sample * 2) >= edge) sample *= 2
        return sample
    }

    /**
     * Поворот по EXIF.
     *
     * Смартфон снимает в ландшафте сенсора и пишет поворот только в метаданные, а
     * BitmapFactory их не применяет. Без этого шага фото, снятое стоя, уезжает
     * агенту повёрнутым на 90°.
     */
    private fun rotate(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: return bitmap
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val mirror = orientation == ExifInterface.ORIENTATION_FLIP_HORIZONTAL ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE
        if (degrees == 0f && !mirror) return bitmap
        val matrix = Matrix()
        if (mirror) matrix.preScale(-1f, 1f)
        if (degrees != 0f) matrix.postRotate(degrees)
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    /**
     * Подгоняет растр под [edge] и подбирает качество JPEG до [MAX_IMAGE_BYTES].
     *
     * Ступеньки жёсткие, а не «качество на глаз»: предельный размер кадра важнее
     * полутонов, а шаг 12 единиц — это четыре попытки вместо десятка.
     */
    private fun compressWithin(bitmap: Bitmap, edge: Int): ByteArray? {
        val long = max(bitmap.width, bitmap.height)
        val target = if (long > edge) shrink(bitmap, edge) else bitmap
        var quality = 85
        while (quality >= 42) {
            val bytes = runCatching { jpeg(target, quality) }.getOrNull()
            if (bytes != null && bytes.size <= MAX_IMAGE_BYTES) {
                if (target !== bitmap) target.recycle()
                return bytes
            }
            quality -= 12
        }
        if (target !== bitmap) target.recycle()
        return null
    }

    private fun shrink(bitmap: Bitmap, edge: Int): Bitmap {
        val long = max(bitmap.width, bitmap.height)
        val ratio = edge.toFloat() / long.toFloat()
        val width = max(1, (bitmap.width * ratio).toInt())
        val height = max(1, (bitmap.height * ratio).toInt())
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun jpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream(128 * 1024)
        // У JPEG альфы нет, и прозрачные места при кодировании чернеют, поэтому
        // подложку кладём белую — так скриншот с прозрачностью остаётся читаемым.
        val opaque = flatten(bitmap)
        opaque.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (opaque !== bitmap) opaque.recycle()
        return out.toByteArray()
    }

    /** Заливает прозрачные пиксели белым: JPEG альфы не знает. */
    private fun flatten(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val result = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(result)
        canvas.drawColor(-1)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return result
    }

    // --- текст ------------------------------------------------------------

    private fun text(context: Context, uri: Uri, mime: String, label: String): PrepResult {
        val raw = runCatching { readAll(context, uri, MAX_TEXT_BYTES + 1) }.getOrNull()
            ?: return PrepResult.Rejected(RejectReason.BROKEN, mime)
        if (raw.isEmpty()) return PrepResult.Rejected(RejectReason.BROKEN, mime)
        val textLike = TEXT_MIMES.contains(mime) || mime.startsWith("text/") ||
            TEXT_EXTENSIONS.contains(label.substringAfterLast('.', "").lowercase()) ||
            looksLikeText(raw)
        if (!textLike) return PrepResult.Rejected(RejectReason.UNSUPPORTED, mime)
        val body = String(raw, 0, min(raw.size, MAX_TEXT_BYTES), Charsets.UTF_8)
            .replace("\u0000", "")
        if (body.isBlank()) return PrepResult.Rejected(RejectReason.BROKEN, mime)
        return PrepResult.Ready(
            Attachment(newId(), AttachmentKind.TEXT, mime, label, body, raw.size),
        )
    }

    /**
     * Признак текста для файлов без внятного MIME-типа: в тексте не бывает
     * нулевых байтов, и почти все байты там печатные.
     */
    private fun looksLikeText(raw: ByteArray): Boolean {
        val limit = min(raw.size, 4096)
        if (limit == 0) return false
        var printable = 0
        for (i in 0 until limit) {
            val b = raw[i].toInt() and 0xFF
            if (b == 0) return false
            if (b in 9..13 || b == 27 || b in 32..126 || b >= 160) printable++
        }
        return printable * 100 / limit >= 85
    }

    // --- мелочи -----------------------------------------------------------

    private fun readAll(context: Context, uri: Uri, limit: Int = Int.MAX_VALUE): ByteArray {
        val stream: InputStream = context.contentResolver.openInputStream(uri) ?: return ByteArray(0)
        return stream.use { input ->
            val out = ByteArrayOutputStream(64 * 1024)
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (total < limit) {
                val read = input.read(buffer, 0, min(buffer.size, limit - total))
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
            out.toByteArray()
        }
    }

    private fun normalizeMime(context: Context, uri: Uri): String {
        val declared = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            ?.substringBefore(';')?.trim()?.lowercase()
        if (!declared.isNullOrBlank() && declared != "application/octet-stream") return declared
        val extension = displayName(context, uri).substringAfterLast('.', "").lowercase()
        return when {
            extension == "jpg" || extension == "jpeg" -> "image/jpeg"
            extension == "png" -> "image/png"
            extension == "gif" -> "image/gif"
            extension == "webp" -> "image/webp"
            extension == "heic" || extension == "heif" -> "image/heic"
            else -> declared ?: "application/octet-stream"
        }
    }

    private fun displayName(context: Context, uri: Uri): String {
        val fallback = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
        return runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index < 0 || cursor.isNull(index)) null else cursor.getString(index)
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback.ifBlank { "file" }
    }

    private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun newId(): String = "a${++counter}"
}

/**
 * Собирает текст prompt-блока: реплику пользователя плюс содержимое текстовых
 * файлов.
 *
 * ACP умеет везти файл отдельным блоком `resource`, но живьём мы его не
 * проверяли, а неподдержанный блок роняет весь ход целиком. Текст внутри
 * текстового блока сервер читает точно, поэтому выбираем надёжность, а не
 * форму.
 *
 * Ограждение кода берётся на символ длиннее самой длинной цепочки обратных
 * кавычек внутри файла: содержимое с примером markdown иначе закрыло бы блок
 * раньше времени и остаток поехал бы в текст.
 */
internal fun composePromptText(text: String, files: List<Attachment>): String {
    if (files.isEmpty()) return text
    val builder = StringBuilder()
    if (text.isNotBlank()) {
        builder.append(text).append("\n\n")
    }
    for (file in files) {
        builder.append("📎 ").append(file.label).append(" (").append(file.mimeType).append(")\n")
        val fence = fenceFor(file.payload)
        builder.append(fence).append('\n').append(file.payload).append('\n').append(fence).append('\n')
    }
    return builder.toString().trimEnd()
}

private fun fenceFor(body: String): String {
    var longest = 0
    var run = 0
    for (ch in body) {
        if (ch == '`') {
            run += 1
            if (run > longest) longest = run
        } else {
            run = 0
        }
    }
    return "`".repeat(maxOf(3, longest + 1))
}

/**
 * Кэшированные миниатюры вложений.
 *
 * Лента перерисовывается на каждый чанк ответа агента, а base64 картинки —
 * мегабайты: декодировать их при каждом bind() нельзя. Кэш маленький и по ключу
 * «вложение + размер», потому что миниатюра в ленте и картинка в полноэкранном
 * просмотре — это разные растры, и держать их в одном ключе означало бы дёргать
 * декодер туда-сюда.
 */
object Thumbnails {

    private const val ENTRIES = 8


    private val cache = LruCache<String, Bitmap>(ENTRIES)

    fun bitmap(attachment: Attachment, edgePx: Int): Bitmap? {
        if (attachment.kind != AttachmentKind.IMAGE) return null
        val key = "${attachment.id}@${edgePx}"
        cache.get(key)?.let { return it }
        val decoded = runCatching {
            val raw = Base64.decode(attachment.payload, Base64.NO_WRAP)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = ImagePrep.sampleSize(bounds.outWidth, bounds.outHeight, edgePx)
            }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
        }.getOrNull() ?: return null
        cache.put(key, decoded)
        return decoded
    }

    fun clear() {
        cache.evictAll()
    }
}
