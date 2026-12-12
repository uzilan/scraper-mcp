package scraper.core

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import scraper.core.render.BrowserLocator
import scraper.core.render.BrowserUnavailableException
import scraper.core.render.Intercept
import scraper.core.render.InterceptRules
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.outputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RenderSupportTest {
    @TempDir lateinit var dir: Path

    @Test fun `interception rules`() {
        val page = "https://d.com/app#x"
        assertEquals(Intercept.CONTINUE, InterceptRules.classify("Document", "https://d.com/app", page))
        assertEquals(Intercept.BLOCK, InterceptRules.classify("Document", "https://d.com/other", page))
        for (t in listOf("Image", "Media", "Font", "Stylesheet")) assertEquals(Intercept.BLOCK, InterceptRules.classify(t, "https://cdn.com/x", page))
        for (t in listOf("Script", "XHR", "Fetch", "Other")) assertEquals(Intercept.CHECK_ROBOTS, InterceptRules.classify(t, "https://cdn.com/x", page))
        assertEquals(Intercept.CONTINUE, InterceptRules.classify("Image", "data:image/png;base64,xx", page))
        assertEquals(Intercept.BLOCK, InterceptRules.classify("Script", "chrome-extension://abc/x.js", page))
    }

    private fun locator(
        os: String = "Mac OS X", arch: String = "aarch64", env: Map<String, String> = emptyMap(),
        executables: Set<String> = emptySet(), zip: ((Path) -> String)? = null,
    ) = BrowserLocator(
        dir.resolve("browsers"), null, null, { env[it] }, os, arch,
        isExecutable = { it.toString() in executables || (it.toString().startsWith(dir.toString()) && it.toFile().isFile) },
        download = zip?.let { make -> { _, target, _ -> make(target) } },
    )

    @Test fun `configured path, env, installed, then download`() = runTest {
        val chrome = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
        assertEquals(Path.of("/x/chrome"), locator(env = mapOf("SCRAPER_CHROME" to "/x/chrome"), executables = setOf("/x/chrome", chrome)).locate())
        assertFailsWith<BrowserUnavailableException> { locator(env = mapOf("SCRAPER_CHROME" to "/missing")).locate() }
        assertEquals(Path.of(chrome), locator(executables = setOf(chrome)).locate())
        val linux = locator(os = "Linux", arch = "amd64", env = mapOf("PATH" to "/usr/bin:/opt/bin"), executables = setOf("/opt/bin/chromium"))
        assertEquals(Path.of("/opt/bin/chromium"), linux.locate())
        val e = assertFailsWith<BrowserUnavailableException> { locator(env = mapOf("SCRAPER_NO_BROWSER_DOWNLOAD" to "1")).locate() }
        assertTrue(e.reason.contains("SCRAPER_NO_BROWSER_DOWNLOAD"))
    }

    @Test fun `platform names`() {
        assertEquals("mac-arm64", locator().platform())
        assertEquals("mac-x64", locator(arch = "x86_64").platform())
        assertEquals("linux64", locator(os = "Linux", arch = "amd64").platform())
        assertEquals("linux-arm64", locator(os = "Linux", arch = "aarch64").platform())
        assertEquals("win64", locator(os = "Windows 11", arch = "amd64").platform())
    }

    @Test fun `download verifies checksum and extracts`() = runTest {
        // A fake archive with the expected layout; the fake downloader reports the pinned hash.
        val good = locator(zip = { target ->
            ZipOutputStream(target.outputStream()).use { z ->
                z.putNextEntry(ZipEntry("chrome-headless-shell-mac-arm64/chrome-headless-shell")); z.write("#!/bin/sh".toByteArray()); z.closeEntry()
            }
            BrowserLocator.SHA256.getValue("mac-arm64")
        })
        val exe = good.locate()
        assertTrue(exe.toString().endsWith("chrome-headless-shell-${BrowserLocator.VERSION}/chrome-headless-shell-mac-arm64/chrome-headless-shell"))
        assertTrue(exe.toFile().canExecute())
        // already downloaded: no second download
        assertEquals(exe, locator(zip = { error("should not download again") }).locate())

        dir.resolve("browsers").toFile().deleteRecursively()
        val bad = locator(zip = { target -> target.toFile().writeText("x"); "0".repeat(64) })
        val e = assertFailsWith<BrowserUnavailableException> { bad.locate() }
        assertEquals("Failed to download browser: checksum mismatch", e.reason)
        assertTrue(dir.resolve("browsers").toFile().listFiles().orEmpty().isEmpty())
    }
}
