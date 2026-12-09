package scraper.core

import org.junit.jupiter.api.io.TempDir
import scraper.TestSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NamespacesTest {
    @TempDir lateinit var dir: Path
    private val t by lazy { TestSession(dir) }
    private val ns get() = t.session.namespaces

    @Test fun `valid and invalid names`() {
        assertTrue(ns.isValid("abc"))
        assertTrue(ns.isValid("a".repeat(63)))
        assertFalse(ns.isValid("ab"))
        assertFalse(ns.isValid("a".repeat(64)))
        assertFalse(ns.isValid("-abc"))
        assertFalse(ns.isValid("abc-"))
        assertFalse(ns.isValid("a b c"))
        assertTrue(ns.isValid("my_docs-1"))
        assertEquals(Result.Err(Messages.invalidName("-x")), ns.create("-x"))
    }

    @Test fun `create is idempotent and activates`() {
        assertEquals(Result.Ok("Namespace 'docs' created and is now active."), ns.create("docs"))
        assertEquals(Result.Ok("Namespace 'docs' created and is now active."), ns.create("docs"))
        assertEquals(listOf("docs"), ns.list())
        assertEquals("docs", ns.current())
    }

    @Test fun `case collision maps to existing namespace`() {
        ns.create("Docs")
        ns.create("docs")
        assertEquals(listOf("Docs"), ns.list())
        assertEquals("Docs", t.session.namespace)
    }

    @Test fun `use missing namespace`() {
        assertEquals(Result.Err("Namespace 'nope' does not exist. Call create_namespace('nope') first."), ns.use("nope"))
        assertEquals("No namespace selected.", ns.current())
    }

    @Test fun `delete clears active and uploads`() {
        ns.create("docs")
        val up = t.dirs.uploads("docs").createDirectories()
        up.resolve("a.txt").writeText("x")
        assertEquals(Result.Ok("Namespace 'docs' deleted."), ns.delete("docs"))
        assertNull(t.session.namespace)
        assertFalse(up.exists())
        assertEquals(Result.Err("Namespace 'docs' does not exist."), ns.delete("docs"))
    }

    @Test fun `list sorted and ignores junk dirs`() {
        ns.create("zeta"); ns.create("alpha"); ns.create("mid")
        Files.createDirectories(t.dirs.index.resolve("no-meta"))
        Files.createDirectories(t.dirs.index.resolve("-bad"))
        assertEquals(listOf("alpha", "mid", "zeta"), ns.list())
    }

    @Test fun `incompatible namespace is listed but unusable`() {
        ns.create("old")
        t.dirs.index.resolve("old/namespace.json").writeText(
            """{"name":"old","createdAt":"x","schemaVersion":1,"embeddingModel":"other","dimensions":768,"similarity":"COSINE"}""",
        )
        assertEquals(listOf("old"), ns.list())
        assertFalse(ns.isCompatible("old"))
        val r = kotlinx.coroutines.runBlocking { t.session.search.searchDocs("q") }
        assertEquals(Result.Err(Messages.namespaceIncompatible("old")), r)
    }
}
