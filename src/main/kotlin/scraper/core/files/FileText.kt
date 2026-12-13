package scraper.core.files

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import scraper.core.Messages
import scraper.core.openapi.OpenApi
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.inputStream
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText

/** Result of reading an uploaded file (document-upload: Upload results). */
sealed interface Extracted {
    data class Text(val text: String) : Extracted
    data class Spec(val spec: JsonObject) : Extracted
    data class Rejected(val message: String) : Extracted
}

object FileText {
    val SUPPORTED = listOf("pdf", "docx", "xlsx", "json", "yaml", "yml", "txt", "md")
    private val prettyJson = Json { prettyPrint = true; prettyPrintIndent = "  " }

    /** Extracts text or an OpenAPI spec. Throws on parse errors (corrupt PDF, invalid YAML…). */
    fun extract(file: Path): Extracted {
        val ext = file.extension.lowercase()
        return when (ext) {
            "json" -> {
                val el = Json.parseToJsonElement(file.readText())
                if (OpenApi.isSpec(el)) Extracted.Spec(el as JsonObject)
                else Extracted.Text(prettyJson.encodeToString(JsonElement.serializer(), el))
            }
            "yaml", "yml" -> {
                val text = file.readText()
                val el = OpenApi.yamlToJson(text)
                if (OpenApi.isSpec(el)) Extracted.Spec(el as JsonObject) else Extracted.Text(text)
            }
            "pdf" -> Loader.loadPDF(file.readBytes()).use { doc ->
                val stripper = PDFTextStripper()
                Extracted.Text(
                    (1..doc.numberOfPages).joinToString("\n") { p ->
                        stripper.startPage = p; stripper.endPage = p; stripper.getText(doc)
                    },
                )
            }
            "docx" -> file.inputStream().use { ins ->
                XWPFDocument(ins).use { d ->
                    Extracted.Text(d.paragraphs.map { it.text }.filter { it.isNotBlank() }.joinToString("\n"))
                }
            }
            "xlsx" -> file.inputStream().use { ins ->
                XSSFWorkbook(ins).use { wb ->
                    val fmt = DataFormatter()
                    val eval = wb.creationHelper.createFormulaEvaluator()
                    val lines = mutableListOf<String>()
                    for (sheet in wb) {
                        lines += "# ${sheet.sheetName}"
                        for (row in sheet) {
                            val cells = row.mapNotNull { c ->
                                val v = if (c.cellType == org.apache.poi.ss.usermodel.CellType.FORMULA) {
                                    fmt.formatCellValue(c, eval)
                                } else fmt.formatCellValue(c)
                                v.takeIf { it.isNotBlank() }
                            }
                            if (cells.isNotEmpty()) lines += cells.joinToString("\t")
                        }
                    }
                    Extracted.Text(lines.joinToString("\n"))
                }
            }
            "txt", "md" -> Extracted.Text(file.readText(Charsets.UTF_8))
            "doc" -> Extracted.Rejected(Messages.DOC_NOT_SUPPORTED)
            else -> Extracted.Rejected(Messages.unsupportedType(if (ext.isEmpty()) file.name else ".$ext"))
        }
    }

    private val CONTENT_TYPES = mapOf(
        "md" to "text/markdown",
        "yaml" to "application/yaml",
        "yml" to "application/yaml",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    )

    fun contentType(name: String): String =
        java.net.URLConnection.guessContentTypeFromName(name)
            ?: CONTENT_TYPES[name.substringAfterLast('.', "").lowercase()]
            ?: "application/octet-stream"
}
