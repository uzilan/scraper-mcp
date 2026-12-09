package scraper.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import scraper.core.openapi.OpenApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpenApiTest {
    private fun spec(s: String) = Json.parseToJsonElement(s) as JsonObject

    private val petSpec = spec(
        """
        {"openapi":"3.0.0","info":{"title":"Pet API"},
         "paths":{"/pets/{id}":{
            "parameters":[{"name":"id","in":"path","description":"Pet id"}],
            "get":{"operationId":"getPet","tags":["pets","read"],"summary":"Get a pet","description":"Returns one pet.",
                   "responses":{"404":{"description":"nf"},"200":{"content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/Pet"}}}}}},
            "put":{"requestBody":{"content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/Pet"}}}},"responses":{"204":{"description":"ok"}}},
            "options":{}
         }},
         "components":{"schemas":{
            "Pet":{"type":"object","required":["name"],"properties":{
                "name":{"type":"string","description":"Pet name"},
                "tags":{"type":"array","items":{"type":"string"}},
                "owner":{"${'$'}ref":"#/components/schemas/Owner"},
                "parent":{"${'$'}ref":"#/components/schemas/Pet"}}},
            "Owner":{"properties":{"email":{"type":"string"},"address":{"type":"object","properties":{"city":{"type":"object","properties":{"zip":{"type":"object","properties":{"deep":{"type":"string"}}}}}}}}}
         }}}
        """,
    )

    @Test fun `operation text format`() {
        val ops = OpenApi.operations(petSpec, "https://x/spec.json")
        assertEquals(listOf("get", "put"), ops.map { it.method })
        val get = ops[0]
        assertEquals("https://x/spec.json::getPet", get.id)
        val lines = get.text.lines()
        assertEquals("# GET /pets/{id}", lines[0])
        assertEquals("**API:** Pet API", lines[1])
        assertEquals("**Tags:** pets, read", lines[2])
        assertEquals("**Summary:** Get a pet", lines[3])
        assertEquals("Returns one pet.", lines[4])
        assertEquals("**Parameters:**", lines[5])
        assertEquals("- id (path): Pet id", lines[6])
        assertEquals("**Response:**", lines[7])
        assertTrue("- name* (string): Pet name" in lines)
        assertTrue("- tags (array[string])" in lines)
        assertTrue("- owner (Owner)" in lines)
        assertTrue("  - email (string)" in lines)
    }

    @Test fun `missing operationId uses method and path`() {
        val put = OpenApi.operations(petSpec, "u")[1]
        assertEquals("u::put_/pets/{id}", put.id)
        assertTrue(put.text.contains("**Request Body:**"))
        assertTrue(!put.text.contains("**Response:**"))
    }

    @Test fun `cycles and depth cap terminate`() {
        val text = OpenApi.operations(petSpec, "u")[0].text
        assertTrue(text.lines().count { it.trim().startsWith("- parent") } <= 1)
        assertTrue(text.lines().none { it.startsWith("        - ") }, "depth > 4 rendered:\n$text")
    }

    @Test fun `yaml to json`() {
        val el = OpenApi.yamlToJson("openapi: 3.0.0\ninfo:\n  title: Y\npaths:\n  /a:\n    get:\n      summary: hi\n")
        assertTrue(OpenApi.isSpec(el))
        assertEquals("# GET /a", OpenApi.operations(el as JsonObject, "f").single().text.lines()[0])
    }
}
