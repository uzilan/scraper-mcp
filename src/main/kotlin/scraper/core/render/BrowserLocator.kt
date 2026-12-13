package scraper.core.render

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.inputStream
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream

private val log = KotlinLogging.logger {}

class BrowserUnavailableException(val reason: String) : RuntimeException(reason)

/** Finds a Chrome-family browser or downloads `chrome-headless-shell` (fetching: Locating a browser). */
class BrowserLocator(
    private val browsersDir: Path,
    private val configured: String? = null,
    private val status: MutableStateFlow<RendererStatus>? = null,
    private val env: (String) -> String? = System::getenv,
    private val osName: String = System.getProperty("os.name"),
    private val osArch: String = System.getProperty("os.arch"),
    private val isExecutable: (Path) -> Boolean = { Files.isRegularFile(it) && Files.isExecutable(it) },
    private val download: (suspend (url: String, target: Path, onProgress: (Long, Long) -> Unit) -> String)? = null,
) {
    private val os = osName.lowercase()
    private val isMac = "mac" in os
    private val isWindows = "win" in os

    /** Returns the browser executable, downloading it if needed. Throws [BrowserUnavailableException]. */
    suspend fun locate(): Path {
        (configured ?: env("SCRAPER_CHROME")?.takeIf { it.isNotBlank() })?.let { p ->
            val path = Path.of(p)
            if (!isExecutable(path)) throw BrowserUnavailableException("browser not found at $p")
            return path
        }
        installed()?.let { return it }
        downloaded()?.let { return it }
        if (env("SCRAPER_NO_BROWSER_DOWNLOAD") == "1") {
            throw BrowserUnavailableException("no Chrome, Chromium or Edge found and SCRAPER_NO_BROWSER_DOWNLOAD=1")
        }
        return downloadHeadlessShell()
    }

    /** Installed Chrome/Chromium/Edge in standard locations. */
    fun installed(): Path? {
        val candidates: List<Path> = when {
            isMac -> listOf(
                "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
                "/Applications/Chromium.app/Contents/MacOS/Chromium",
                "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
            ).map { Path.of(it) }
            isWindows -> listOfNotNull(env("ProgramFiles"), env("ProgramFiles(x86)"), env("LOCALAPPDATA")).flatMap { base ->
                listOf("Google\\Chrome\\Application\\chrome.exe", "Microsoft\\Edge\\Application\\msedge.exe").map { Path.of(base, it) }
            }
            else -> listOf("google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "microsoft-edge").flatMap { name ->
                env("PATH").orEmpty().split(File.pathSeparator).filter { it.isNotEmpty() }.map { Path.of(it, name) }
            }
        }
        return candidates.firstOrNull(isExecutable)
    }

    fun platform(): String? {
        val arm = osArch.lowercase().let { "aarch64" in it || "arm64" in it }
        return when {
            isMac -> if (arm) "mac-arm64" else "mac-x64"
            isWindows -> "win64"
            "linux" in os -> if (arm) "linux-arm64" else "linux64"
            else -> null
        }
    }

    private fun installDir(): Path = browsersDir.resolve("chrome-headless-shell-$VERSION")

    private fun executableIn(dir: Path, platform: String): Path =
        dir.resolve("chrome-headless-shell-$platform").resolve(if (isWindows) "chrome-headless-shell.exe" else "chrome-headless-shell")

    private fun downloaded(): Path? {
        val p = platform() ?: return null
        return executableIn(installDir(), p).takeIf(isExecutable)
    }

    private suspend fun downloadHeadlessShell(): Path {
        val p = platform() ?: throw BrowserUnavailableException("no browser download for $osName/$osArch")
        val sha = SHA256[p] ?: throw BrowserUnavailableException("no browser download for $p")
        val url = "https://storage.googleapis.com/chrome-for-testing-public/$VERSION/$p/chrome-headless-shell-$p.zip"
        Files.createDirectories(browsersDir)
        val zip = browsersDir.resolve("chrome-headless-shell-$p.zip.part")
        val staging = browsersDir.resolve("chrome-headless-shell-$VERSION.partial")
        try {
            status?.value = RendererStatus.Downloading(0, 0)
            val actual = (download ?: ::httpDownload)(url, zip) { done, total -> status?.value = RendererStatus.Downloading(done, total) }
            if (actual != sha) throw BrowserUnavailableException(scraper.core.Messages.browserDownloadFailed("checksum mismatch"))
            withContext(Dispatchers.IO) {
                staging.toFile().deleteRecursively()
                unzip(zip, staging)
                installDir().toFile().deleteRecursively()
                Files.move(staging, installDir(), StandardCopyOption.ATOMIC_MOVE)
            }
            return executableIn(installDir(), p).takeIf { it.isRegularFile() }
                ?: throw BrowserUnavailableException(scraper.core.Messages.browserDownloadFailed("executable missing in archive"))
        } catch (e: BrowserUnavailableException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(e) { "browser download failed" }
            throw BrowserUnavailableException(scraper.core.Messages.browserDownloadFailed(e.message ?: e.javaClass.simpleName))
        } finally {
            withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                Files.deleteIfExists(zip)
                staging.toFile().deleteRecursively()
            }
        }
    }

    private fun unzip(zip: Path, target: Path) {
        val root = target.toAbsolutePath().normalize()
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                val out = root.resolve(e.name).normalize()
                require(out.startsWith(root)) { "bad zip entry ${e.name}" }
                if (e.isDirectory) { Files.createDirectories(out); continue }
                Files.createDirectories(out.parent)
                out.outputStream().use { zin.copyTo(it) }
                if (!isWindows) out.toFile().setExecutable(true, false)
            }
        }
    }

    private suspend fun httpDownload(url: String, target: Path, onProgress: (Long, Long) -> Unit): String {
        log.info { "downloading $url" }
        val digest = MessageDigest.getInstance("SHA-256")
        HttpClient(CIO) { install(HttpTimeout) { requestTimeoutMillis = 30 * 60_000; connectTimeoutMillis = 30_000 } }.use { client ->
            client.prepareGet(url).execute { resp ->
                if (!resp.status.isSuccess()) throw BrowserUnavailableException(scraper.core.Messages.browserDownloadFailed("HTTP ${resp.status.value}"))
                val total = resp.contentLength() ?: -1
                val ch = resp.bodyAsChannel()
                val buf = ByteArray(64 * 1024)
                var read = 0L
                withContext(Dispatchers.IO) {
                    target.outputStream().use { out ->
                        while (true) {
                            val n = ch.readAvailable(buf)
                            if (n == -1) break
                            if (n == 0) { if (ch.isClosedForRead) break else continue }
                            out.write(buf, 0, n); digest.update(buf, 0, n); read += n
                            onProgress(read, total)
                        }
                    }
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Chrome for Testing version of `chrome-headless-shell` downloaded when no browser is installed. */
        const val VERSION = "159.0.8154.59"

        /** SHA-256 of each platform's zip at [VERSION]. */
        val SHA256 = mapOf(
            "mac-arm64" to "ecc6d4de24a3b0319fd1c6b7c284d05c6798ce4649c4b74a7d657fd6ad1b4c3b",
            "mac-x64" to "a4d6ed656087e7465f2a72a59878680497b3b1771c38fa10292b576bd0bc6566",
            "linux64" to "175781202ddace36fc99c5f7ea3d610bb43a6e0bebe318ac61fd4480b0d3f693",
            "linux-arm64" to "d5ab64c278bdc6902aa45101a5b35901436e6f1334c4792a5272a1f1976f1359",
            "win64" to "634e2d077112b1e86f8cdea50aaecd6c47e53c247009fe9c200c54aa281f2ea2",
        )

    }
}
