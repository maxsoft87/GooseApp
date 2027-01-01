package app.goose.acp

/**
 * Помощники тестов, общие для всех файлов модуля.
 *
 * Собственный `assertNotNull`: вариант из JUnit возвращает nullable-значение, из-за чего
 * дальнейшие `x.y` в Kotlin не компилируются. Здесь возврат заведомо непустой.
 */

internal fun <T : Any> assertNotNull(value: T?, message: String = "ожидалось значение, получено null"): T =
    value ?: throw AssertionError(message)

/** Ждёт, пока условие станет истинным; иначе падает с внятным текстом. */
internal fun awaitTrue(message: String, deadlineMs: Long, timeoutMs: Long = 25, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + deadlineMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(timeoutMs)
    }
    throw AssertionError("$message (ожидание ${deadlineMs} мс)")
}
