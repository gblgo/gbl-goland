package com.github.gblgo.goland

import org.junit.Assert.*
import org.junit.Test
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

class GblAnnotationTest {
    private fun at(source: String): GoSource.Completion {
        val pos = source.indexOf('|')
        return requireNotNull(GoSource.completion(source.removeRange(pos, pos + 1), pos, "shop.go"))
    }

    @Test fun liveTemplatesExpandWithTheirDefaults() {
        val stream = requireNotNull(javaClass.getResourceAsStream("/liveTemplates/GBL.xml"))
        val doc = stream.use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
        val templates = doc.getElementsByTagName("template")
        val expected = setOf("gblClient", "gblConsumer", "gblMapper", "gblTransactional", "gblGlobalTransactional")
        val expanded = mutableMapOf<String, String>()
        for (i in 0 until templates.length) {
            val template = templates.item(i) as Element
            val name = template.getAttribute("name")
            if (name !in expected) continue
            val default = (template.getElementsByTagName("variable").item(0) as Element)
                .getAttribute("defaultValue").removeSurrounding("\"")
            val src = template.getAttribute("value").replace("\$VALUE\$", default)
            assertTrue(src.endsWith("\$END\$"))
            expanded[name] = src.removeSuffix("\$END\$")
        }
        assertEquals(expected, expanded.keys)
        assertTrue(expanded.getValue("gblMapper").endsWith("var userMapper UserMapper"))
        assertTrue(expanded.getValue("gblClient").endsWith("var users UserClient"))
        assertTrue(expanded.getValue("gblClient").startsWith("// @Client(\"user-service\")"))
        assertTrue(expanded.getValue("gblConsumer").startsWith("// @Consumer(\"Orders\")"))
    }

    @Test fun contexts() {
        assertEquals(listOf("Client", "Mapper"), at("// @|\ntype API interface {}").names)
        assertEquals("user-service", at("// @Cl|\ntype API interface {}").argument("Client"))
        assertEquals(listOf("Scan"), at("// @|\nfunc main() {}").names)
        assertEquals(listOf("Group"), at("// @|\npackage shop").names)
        val handlers = at("// @|\nfunc handle() {}")
        for (name in listOf("Worker","Async","Transactional","GlobalTransactional","BeforeRequest")) {
            assertTrue(name in handlers.names)
            assertNull(handlers.argument(name))
        }
        assertEquals("Orders", handlers.argument("Consumer"))
        assertNull(at("// @Con|(\"paid\")\nfunc consume() {}").argument("Consumer"))
    }

    @Test fun mapperAndHttpDeleteAreDifferent() {
        val mapper = at("// @Mapper\ntype Repo interface {\n// @Select(\"SELECT '}'\")\nAll() []User\n// @|\nRemove(id int) error\n}")
        assertEquals(listOf("Select","Insert","Update","Delete"), mapper.names)
        assertTrue(mapper.argument("Delete")!!.startsWith("DELETE FROM"))
        val client = at("// @Client(\"users\")\ntype Users interface {\n// @De|\nRemove(id int) error\n}")
        assertEquals(listOf("Delete"), client.names)
        assertEquals("/path", client.argument("Delete"))
        assertEquals(3, GoSource.highlights("// @Mapper\n// @Select(\"SELECT 1\")\nvar s = \"// @Async\"").size)
    }
}
