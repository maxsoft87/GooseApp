package app.goose.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Общие настройки JSON для всего модуля.
 *
 * `ignoreUnknownKeys` и `coerceInputValues` — принципиальны: goose добавляет в
 * протокол новые поля быстрее, чем успевает обновиться клиент, и падать из-за
 * непонравившегося поля мы не имеем права.
 */
val AcpJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    isLenient = true
    encodeDefaults = false
    explicitNulls = false
}

/** Идентификатор запроса JSON-RPC: спека допускает число или строку. */
sealed class RpcId {
    // Внимание: у data class toString генерируется автоматически («Str(value=x)»),
    // переопределение в базовом классе его не перебивает. Для сопоставления id
    // в тестах и диагностике используют [content], а не toString.
    data class Num(val value: Long) : RpcId()

    data class Str(val value: String) : RpcId()

    fun toElement(): JsonElement = when (this) {
        is Num -> JsonPrimitive(value)
        is Str -> JsonPrimitive(value)
    }

    /** Содержимое id без различия число/строка — «1» или «srv-9». */
    val content: String get() = when (this) {
        is Num -> value.toString()
        is Str -> value
    }

    companion object {
        fun from(element: JsonElement?): RpcId? = when {
            element == null || element is JsonNull -> null
            element is JsonPrimitive && element.isString -> Str(element.content)
            element is JsonPrimitive -> element.longOrNull?.let(::Num) ?: Str(element.content)
            else -> null
        }
    }
}

/** Тело JSON-RPC error. */
data class RpcErrorData(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
) {
    fun dataString(path: String): String? = find(data, path)?.jsonPrimitive?.contentOrNullSafe()

    override fun toString(): String = "$code: $message"
}

/** Кодек ошибок ACP/JSON-RPC (значения взяты из agent-client-protocol-schema). */
object RpcCodes {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
    const val AUTH_REQUIRED = -32000
    const val RESOURCE_NOT_FOUND = -32002
    const val REQUEST_CANCELLED = -32800

    fun isAuth(code: Int): Boolean = code == AUTH_REQUIRED
}

/**
 * Удалённая ошибка, полученная в ответ на наш запрос.
 *
 * [message] — человекочитаемый текст от goose без числового кода: именно его
 * показывает чат. Код остаётся доступным отдельно ([code]) и попадает в
 * [toString] для логов.
 */
class AcpRemoteException(val rpc: RpcErrorData) : Exception(rpc.message) {
    val code: Int get() = rpc.code
    val data: JsonElement? get() = rpc.data

    override fun toString(): String = "${javaClass.simpleName}($code): $message"
}

/** Разворачиваем текст ошибки в одну строку, включая вложенные данные goose. */
fun Throwable.displayMessage(): String {
    val base = message ?: javaClass.simpleName
    val data = (this as? AcpRemoteException)?.data ?: return base
    // goose кладёт пояснение то в details, то в message, то в error
    // (у ошибок десериализации — именно error: «data did not match any variant…»).
    val detail = find(data, "details")?.jsonPrimitive?.contentOrNullSafe()
        ?: find(data, "message")?.jsonPrimitive?.contentOrNullSafe()
        ?: find(data, "error")?.jsonPrimitive?.contentOrNullSafe()
    return if (detail.isNullOrBlank() || detail == base) base else "$base\n$detail"
}

/**
 * Рамка JSON-RPC 2.0 в том виде, в каком она ходит по WebSocket.
 *
 * Разбор сознательно ручной (через [JsonElement]), а не через @Serializable:
 * unknown-поля и unknown-варианты не должны ронять соединение.
 */
sealed class RpcFrame {
    data class Request(val id: RpcId, val method: String, val params: JsonObject? = null) : RpcFrame()
    data class Notification(val method: String, val params: JsonObject? = null) : RpcFrame()
    data class Success(val id: RpcId?, val result: JsonElement? = null) : RpcFrame()
    data class Failure(val id: RpcId?, val error: RpcErrorData) : RpcFrame()
}

object JsonRpc {
    const val VERSION = "2.0"

    /** Разбор входящего текста. Возвращает null, если это не JSON-RPC или пакет непонятный. */
    fun parse(text: String): List<RpcFrame> = try {
        when (val root = AcpJson.parseToJsonElement(text)) {
            is JsonObject -> parseObject(root).let { listOfNotNull(it) }
            is JsonArray -> root.mapNotNull { it as? JsonObject }.mapNotNull { parseObject(it) }
            else -> emptyList()
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun parseObject(obj: JsonObject): RpcFrame? {
        val id = RpcId.from(obj["id"])
        val method = obj["method"]?.jsonPrimitive?.contentOrNullSafe()
        val params = obj["params"] as? JsonObject
        return when {
            method != null && id != null -> RpcFrame.Request(id, method, params)
            method != null -> RpcFrame.Notification(method, params)
            obj.containsKey("error") -> {
                val err = obj["error"] as? JsonObject
                FailureBuilder(id, err)
            }
            id != null -> RpcFrame.Success(id, obj["result"])
            else -> null
        }
    }

    private fun FailureBuilder(id: RpcId?, err: JsonObject?): RpcFrame.Failure =
        RpcFrame.Failure(
            id = id,
            error = RpcErrorData(
                code = err?.get("code")?.jsonPrimitive?.intOrNull ?: RpcCodes.INTERNAL_ERROR,
                message = err?.get("message")?.jsonPrimitive?.contentOrNullSafe() ?: "error",
                data = err?.get("data"),
            ),
        )

    fun encode(frame: RpcFrame): String = buildJsonObject {
        put("jsonrpc", VERSION)
        when (frame) {
            is RpcFrame.Request -> {
                put("id", frame.id.toElement())
                put("method", frame.method)
                if (frame.params != null) put("params", frame.params)
            }
            is RpcFrame.Notification -> {
                put("method", frame.method)
                if (frame.params != null) put("params", frame.params)
            }
            is RpcFrame.Success -> {
                if (frame.id != null) put("id", frame.id.toElement())
                put("result", frame.result ?: JsonObject(emptyMap()))
            }
            is RpcFrame.Failure -> {
                if (frame.id != null) put("id", frame.id.toElement())
                put("error", buildJsonObject {
                    put("code", frame.error.code)
                    put("message", frame.error.message)
                    if (frame.error.data != null) put("data", frame.error.data)
                })
            }
        }
    }.toString()

    fun request(id: Long, method: String, params: JsonObject? = null): RpcFrame.Request =
        RpcFrame.Request(RpcId.Num(id), method, params)

    fun success(id: RpcId?, result: JsonObject): String =
        encode(RpcFrame.Success(id, result))

    fun failure(id: RpcId?, code: Int, message: String): String =
        encode(RpcFrame.Failure(id, RpcErrorData(code, message)))
}

/* ---------------------------------------------------------------------------
 * Мелкие помощники доступа к JsonElement. Все они «мягкие»: нет поля или не тот
 * тип — вернули null, а не исключение.
 * ------------------------------------------------------------------------ */

fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNullSafe()

fun JsonObject.longValue(key: String): Long? = this[key]?.jsonPrimitive?.longOrNull

fun JsonObject.intValue(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull

fun JsonObject.boolValue(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull

fun JsonObject.dblValue(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull

fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

fun JsonObject.objects(key: String): List<JsonObject> =
    (this[key] as? JsonArray)?.filterIsInstance<JsonObject>() ?: emptyList()

fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { it.jsonPrimitive?.contentOrNullSafe() } ?: emptyList()

/** Запрос вложенного поля вида "a/b/c". */
fun find(element: JsonElement?, path: String): JsonElement? {
    var current = element ?: return null
    for (part in path.split("/")) {
        current = (current as? JsonObject)?.get(part) ?: return null
    }
    return current
}

/** content у JsonPrimitive-«строки» без кавычек; для не-строк — content как есть. */
fun JsonPrimitive.contentOrNullSafe(): String? = if (this is JsonNull) null else content
