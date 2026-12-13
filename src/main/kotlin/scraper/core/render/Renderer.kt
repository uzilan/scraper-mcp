package scraper.core.render

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import scraper.core.Messages

/** When to render HTML pages with JavaScript (fetching: JavaScript rendering mode). */
enum class RenderMode(val id: String) {
    NEVER("never"), AUTO("auto"), ALWAYS("always");

    companion object {
        fun parse(value: String?): RenderMode? = entries.firstOrNull { it.id.equals(value?.trim(), ignoreCase = true) }

        fun parseOrThrow(value: String): RenderMode =
            parse(value) ?: throw scraper.core.UserError(Messages.invalidRenderMode(value))

        fun fromEnv(cli: String?): RenderMode =
            parse(cli) ?: parse(System.getenv("SCRAPER_RENDER")) ?: NEVER
    }
}

sealed interface RenderResult {
    data class Html(val html: String) : RenderResult
    /** The render itself failed; the caller falls back to the static HTML. */
    data class Failed(val reason: String) : RenderResult
    /** No browser could be started. */
    data class Unavailable(val reason: String) : RenderResult
}

sealed interface RendererStatus {
    data object Idle : RendererStatus
    data class Downloading(val bytes: Long, val total: Long) : RendererStatus
    data object Starting : RendererStatus
    data object Ready : RendererStatus
    data class Failed(val reason: String) : RendererStatus
}

/** Renders a page in a browser and returns its DOM as HTML (fetching: Rendering a page). */
interface Renderer {
    suspend fun render(url: String): RenderResult
    val status: StateFlow<RendererStatus>
    fun close() {}
}

/** Renderer used when rendering is not configured (tests, `never`). */
object NoRenderer : Renderer {
    override val status: StateFlow<RendererStatus> = MutableStateFlow(RendererStatus.Idle)
    override suspend fun render(url: String) = RenderResult.Unavailable("no renderer configured")
}
