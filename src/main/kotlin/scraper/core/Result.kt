package scraper.core

/** Core operation result: either a value or a user-facing error message. */
sealed interface Result<out T> {
    data class Ok<T>(val value: T) : Result<T>
    data class Err(val message: String) : Result<Nothing>
}

/** Thrown by core when an operation must stop with a user-facing message. */
class UserError(message: String) : RuntimeException(message)

/** Runs a best-effort cleanup step, ignoring failures. */
inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
    }
}
