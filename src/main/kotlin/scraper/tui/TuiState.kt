package scraper.tui

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val log = KotlinLogging.logger {}

@Serializable
data class TuiState(
    val lastNamespace: String? = null,
    val sidebarWidth: Int = 32,
    /** Body rows of the Namespaces / Documents panes after the user dragged them; null = size to content. */
    val namespacesRows: Int? = null,
    val documentsRows: Int? = null,
    val theme: String = "dark",
    val inputHistory: Map<String, List<String>> = mapOf(
        "search" to emptyList(), "index-page" to emptyList(), "index-tree" to emptyList(), "discover" to emptyList(),
    ),
)

/** Loads and (debounced, atomically) writes data/tui_state.json (tui: Persisted state). */
class TuiStateStore(private val path: Path, private val enabled: Boolean, private val scope: CoroutineScope) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
    @Volatile var state = TuiState()
        private set
    private var pending: Job? = null

    fun load(): TuiState {
        if (!enabled || !path.exists()) return state
        state = try {
            json.decodeFromString(TuiState.serializer(), path.readText())
        } catch (e: Exception) {
            log.warn { "corrupt ${path.fileName}, renaming to .bak" }
            runCatching { Files.move(path, path.resolveSibling(path.fileName.toString() + ".bak"), StandardCopyOption.REPLACE_EXISTING) }
            TuiState()
        }
        return state
    }

    fun update(f: (TuiState) -> TuiState) {
        state = f(state)
        if (!enabled) return
        synchronized(this) {
            pending?.cancel()
            pending = scope.launch { delay(1000); write() }
        }
    }

    fun flush() {
        if (!enabled) return
        synchronized(this) { pending?.cancel() }
        write()
    }

    @Synchronized
    private fun write() {
        try {
            Files.createDirectories(path.parent)
            val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
            tmp.writeText(json.encodeToString(TuiState.serializer(), state))
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            log.warn(e) { "could not write ${path.fileName}" }
        }
    }
}
