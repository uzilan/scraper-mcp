package scraper.core

import java.nio.file.Path

data class DataDirs(val root: Path) {
    val index: Path = root.resolve("index")
    val uploads: Path = root.resolve("uploads")
    val logs: Path = root.resolve("logs")
    val browsers: Path = root.resolve("browsers")
    val tuiState: Path = root.resolve("tui_state.json")
    val models: Path = System.getenv("SCRAPER_MODEL_DIR")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        ?: root.resolve("models").resolve("all-MiniLM-L6-v2")

    fun uploads(ns: String): Path = uploads.resolve(ns)

    companion object {
        fun resolve(cliValue: String?, env: (String) -> String? = System::getenv): DataDirs {
            val p = cliValue ?: env("SCRAPER_DATA_DIR")?.takeIf { it.isNotBlank() } ?: "data"
            return DataDirs(Path.of(p).toAbsolutePath().normalize())
        }
    }
}
