package scraper.core

import kotlinx.coroutines.test.runTest
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.jupiter.api.io.TempDir
import scraper.TestSession
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DocumentsTest {
    @TempDir lateinit var dir: Path
    private val t by lazy { TestSession(dir).withNamespace("docs") }
    private val docs get() = t.session.documents
    private fun up(ns: String = "docs") = t.dirs.uploads(ns)

    private fun pdf(text: String): ByteArray = PDDocument().use { d ->
        repeat(2) { i ->
            val p = PDPage(); d.addPage(p)
            PDPageContentStream(d, p).use { cs ->
                cs.beginText(); cs.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                cs.newLineAtOffset(50f, 700f); cs.showText("$text page ${i + 1}"); cs.endText()
            }
        }
        ByteArrayOutputStream().also { d.save(it) }.toByteArray()
    }

    private fun docx(vararg paras: String): ByteArray = XWPFDocument().use { d ->
        paras.forEach { d.createParagraph().createRun().setText(it) }
        ByteArrayOutputStream().also { d.write(it) }.toByteArray()
    }

    private fun xlsx(): ByteArray = XSSFWorkbook().use { wb ->
        val s = wb.createSheet("Prices")
        s.createRow(0).apply { createCell(0).setCellValue("item"); createCell(1).setCellValue("price") }
        s.createRow(2).apply { createCell(0).setCellValue("apple"); createCell(1).setCellValue(3.0); createCell(2).cellFormula = "B3*2" }
        wb.creationHelper.createFormulaEvaluator().evaluateAll()
        ByteArrayOutputStream().also { wb.write(it) }.toByteArray()
    }

    @Test fun `each supported extension`() = runTest {
        assertEquals(Result.Ok("Indexed 1 chunks from a.pdf"), docs.upload("a.pdf", pdf("Hello PDF")))
        assertEquals(Result.Ok("Indexed 1 chunks from b.docx"), docs.upload("b.docx", docx("One", "", "Two")))
        assertEquals(Result.Ok("Indexed 1 chunks from c.xlsx"), docs.upload("c.xlsx", xlsx()))
        assertEquals(Result.Ok("Indexed 1 chunks from d.txt"), docs.upload("d.txt", "plain".toByteArray()))
        assertEquals(Result.Ok("Indexed 1 chunks from e.md"), docs.upload("e.md", "# Title\n\nBody".toByteArray()))
        assertEquals(Result.Ok("Indexed 1 chunks from f.json"), docs.upload("f.json", """{"a":1}""".toByteArray()))
        assertEquals(Result.Ok("Indexed 1 chunks from g.yaml"), docs.upload("g.yaml", "a: 1".toByteArray()))
        val recs = t.session.indexer.recordsFor("file://docs/c.xlsx")
        assertEquals("# Prices\nitem\tprice\napple\t3\t6", recs.single().text)
        assertEquals("One\nTwo", t.session.indexer.recordsFor("file://docs/b.docx").single().text)
        assertTrue(t.session.indexer.recordsFor("file://docs/a.pdf").single().text.contains("Hello PDF page 2"))
        assertEquals("{\n  \"a\": 1\n}", t.session.indexer.recordsFor("file://docs/f.json").single().text)
        assertEquals(listOf("a.pdf", "b.docx", "c.xlsx", "d.txt", "e.md", "f.json", "g.yaml"), docs.list().map { it.name })
        assertEquals("text/markdown", docs.list().first { it.name == "e.md" }.contentType)
        assertEquals("application/pdf", docs.list().first { it.name == "a.pdf" }.contentType)
    }

    @Test fun `openapi uploads`() = runTest {
        val yaml = "openapi: 3.0.0\ninfo:\n  title: Y\npaths:\n  /a:\n    get: {}\n    post: {}\n"
        assertEquals(Result.Ok("Indexed 2 operations from api.yml"), docs.upload("api.yml", yaml.toByteArray()))
        val json = """{"swagger":"2.0","info":{"title":"J"},"paths":{"/b":{"get":{}}}}"""
        assertEquals(Result.Ok("Indexed 1 operations from api.json"), docs.uploadBase64("api.json", Base64.getEncoder().encodeToString(json.toByteArray())))
        assertTrue(t.session.indexer.listIndexedPages().all { it.isOpenapi })
    }

    @Test fun `rejections remove the file`() = runTest {
        assertEquals(Result.Err(".doc is not supported — convert to .docx first."), docs.upload("x.doc", byteArrayOf(1)))
        assertEquals(Result.Err("Unsupported file type: .exe"), docs.upload("x.exe", byteArrayOf(1)))
        assertEquals(Result.Err("No content extracted from e.txt"), docs.upload("e.txt", "  \n\n ".toByteArray()))
        val bad = docs.upload("bad.pdf", "not a pdf".toByteArray())
        assertTrue(bad is Result.Err && bad.message.startsWith("Failed to read bad.pdf: "), bad.toString())
        val badYaml = docs.upload("bad.yaml", "a: [1, 2".toByteArray())
        assertTrue(badYaml is Result.Err && badYaml.message.startsWith("Failed to read bad.yaml: "))
        assertEquals(Result.Err(Messages.INVALID_BASE64), docs.uploadBase64("z.txt", "!!!notbase64"))
        assertEquals(emptyList(), docs.list())
    }

    @Test fun `filename traversal sanitized`() = runTest {
        assertEquals(Result.Ok("Indexed 1 chunks from passwd.txt"), docs.upload("../../etc/passwd.txt", "x".toByteArray()))
        assertTrue(up().resolve("passwd.txt").exists())
        assertFalse(dir.resolve("etc").exists())
        assertTrue(docs.upload("..", "x".toByteArray()) is Result.Err)
        assertTrue(docs.upload("", "x".toByteArray()) is Result.Err)
    }

    @Test fun `delete document`() = runTest {
        docs.upload("a.txt", "hello".toByteArray())
        assertEquals(Result.Ok("Deleted a.txt"), docs.delete("a.txt"))
        assertFalse(up().resolve("a.txt").exists())
        assertEquals(emptyList(), t.session.indexer.listIndexedPages())
        assertEquals(Result.Err("File a.txt not found"), docs.delete("a.txt"))
    }

    @Test fun `reindex single, all, missing, failures keep files`() = runTest {
        docs.upload("a.txt", "alpha".toByteArray())
        docs.upload("b.md", "beta".toByteArray())
        t.session.indexer.clearIndex()
        assertEquals(listOf(false, false), docs.list().map { it.indexed })

        val one = docs.reindex("a.txt") as Result.Ok
        assertEquals("Indexed 1 chunks from a.txt", one.value.text)
        assertEquals(listOf(true, false), docs.list().map { it.indexed })
        assertEquals(Result.Err("File zzz.txt not found"), docs.reindex("zzz.txt"))

        up().resolve("c.doc").writeText("legacy")
        val all = docs.reindex() as Result.Ok
        assertEquals(
            "Indexed 1 chunks from a.txt\nIndexed 1 chunks from b.md\n.doc is not supported — convert to .docx first.\nRe-indexed 2 of 3 documents.",
            all.value.text,
        )
        assertTrue(up().resolve("c.doc").exists())
        assertEquals(2, t.store.count("docs")) // no duplicates

        // failure keeps old records
        up().resolve("a.txt").writeText("   ")
        docs.reindex("a.txt")
        assertEquals("alpha", t.session.indexer.recordsFor("file://docs/a.txt").single().text)
    }

    @Test fun `no documents to reindex`() = runTest {
        assertEquals("No documents to re-index.", (docs.reindex() as Result.Ok).value.text)
    }
}
