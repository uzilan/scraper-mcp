package scraper.core

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import scraper.TestSession
import scraper.core.openapi.OpenApi
import scraper.html
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EmbeddedSpecTest {
    @TempDir lateinit var dir: Path

    private val yamlBlock = """
        ```yaml
        openapi: 3.0.1
        info:
          title: ''
        paths:
          /races/{race_id}.json:
            delete:
              summary: Delete Race
              operationId: deleteRace
              parameters:
                - name: race_id
                  in: path
                  description: ID of the Race
        ```
    """.trimIndent()

    private val apidogPage = "# Delete Race\n\n## OpenAPI Specification\n\n$yamlBlock\n"

    @Test fun `extracts yaml and json blocks, ignores info string, keeps other code`() {
        val json = "~~~~ _code_6qbls_1 hljs\n{\"swagger\":\"2.0\",\"info\":{\"title\":\"J\"},\"paths\":{\"/b\":{\"get\":{}}}}\n~~~~"
        val other = "```bash\ncurl https://api.example.com/paths  # mentions openapi\n```"
        val e = OpenApi.extractEmbedded("# Title\n\nIntro text.\n\n$yamlBlock\n\n$json\n\n$other\n\nOutro.")
        assertEquals(2, e.specs.size)
        assertTrue(e.remainder.contains("Intro text."))
        assertTrue(e.remainder.contains("curl https://api.example.com/paths"))
        assertTrue(e.remainder.contains("Outro."))
        assertTrue(!e.remainder.contains("operationId"))
    }

    @Test fun `schema-only spec block stays as text`() = runTest {
        val schemaOnly = "# TournamentModel\n\n```yaml\nopenapi: 3.0.1\ninfo:\n  title: ''\npaths: {}\ncomponents:\n  schemas:\n    Tournament:\n      type: object\n      properties:\n        name:\n          type: string\n```\n"
        assertEquals(emptyList(), OpenApi.extractEmbedded(schemaOnly).specs)
        val t = TestSession(dir).withNamespace()
        t.routes.text("https://d.com/model.md", schemaOnly, "text/markdown")
        assertEquals(Result.Ok("Indexed 1 chunks from https://d.com/model.md"), t.session.indexer.indexPage("https://d.com/model.md"))
        assertTrue(t.session.indexer.recordsFor("https://d.com/model.md").single().text.contains("Tournament:"))
    }

    @Test fun `text without specs is untouched`() {
        val t = "# Guide\n\n```yaml\nkey: value\n```\n"
        assertEquals(OpenApi.Embedded(emptyList(), t), OpenApi.extractEmbedded(t))
    }

    @Test fun `markdown response becomes operations, title from heading, sources marked api`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.text("https://d.com/delete-race.md", apidogPage, "text/markdown")
        assertEquals(
            Result.Ok("Indexed 1 operations from https://d.com/delete-race.md"),
            t.session.indexer.indexPage("https://d.com/delete-race.md"),
        )
        val recs = t.session.indexer.recordsFor("https://d.com/delete-race.md")
        val op = recs.single { it.isOpenapi }
        assertEquals("https://d.com/delete-race.md::deleteRace", op.id)
        assertEquals("/races/{race_id}.json", op.apiPath)
        assertEquals("delete", op.apiMethod)
        assertTrue(op.text.startsWith("# DELETE /races/{race_id}.json\n**API:** Delete Race"), op.text)
        assertTrue(op.text.contains("- race_id (path): ID of the Race"))
        assertTrue(recs.all { it.isOpenapi }) // heading-only remainder dropped
        assertEquals(true, t.session.indexer.listIndexedPages().single().isOpenapi)
    }

    @Test fun `blank remainder stores only operations and duplicates are dropped`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.text("https://d.com/spec.md", "$yamlBlock\n\n$yamlBlock", "text/markdown")
        assertEquals(Result.Ok("Indexed 1 operations from https://d.com/spec.md"), t.session.indexer.indexPage("https://d.com/spec.md"))
    }

    @Test fun `markdown alternate with embedded spec`() = runTest {
        val t = TestSession(dir).withNamespace()
        t.routes.text("https://d.com/llms.txt", "- [Delete Race](https://d.com/delete-race.md)")
        t.routes.html("https://d.com/delete-race", html("<p>html shell</p><a href='/next'>n</a>"))
        t.routes.text("https://d.com/delete-race.md", apidogPage, "text/markdown")
        t.routes.html("https://d.com/next", html("<p>next</p>"))
        assertEquals(
            Result.Ok("Indexed 1 operations from https://d.com/delete-race (Markdown version: https://d.com/delete-race.md)"),
            t.session.indexer.indexPage("https://d.com/delete-race"),
        )
        // the crawl still follows links of a page that has embedded specs
        val r = t.session.indexer.indexTree("https://d.com/delete-race", 1, force = true)
        assertEquals(Result.Ok("Indexed 2 pages (0 skipped, 0 failed, 0 blocked by robots.txt) starting from https://d.com/delete-race"), r)
    }

    @Test fun `spec in an html pre block`() = runTest {
        val t = TestSession(dir).withNamespace()
        val yaml = yamlBlock.lines().drop(1).dropLast(1).joinToString("\n")
        t.routes.html("https://d.com/page", html("<h1>Delete Race</h1><p>Deletes a race.</p><pre><code class=\"_code_1 hljs language-yaml\">$yaml</code></pre>"))
        assertEquals(Result.Ok("Indexed 1 operations and 1 chunks from https://d.com/page"), t.session.indexer.indexPage("https://d.com/page"))
    }

    @Test fun `uploaded markdown with embedded spec`() = runTest {
        val t = TestSession(dir).withNamespace()
        assertEquals(Result.Ok("Indexed 1 operations from race.md"), t.session.documents.upload("race.md", apidogPage.toByteArray()))
        val withText = "# Races\n\nHow races work.\n\n" + apidogPage
        assertEquals(Result.Ok("Indexed 1 operations and 1 chunks from races.md"), t.session.documents.upload("races.md", withText.toByteArray()))
    }
}
