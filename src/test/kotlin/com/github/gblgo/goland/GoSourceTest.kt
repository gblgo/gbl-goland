package com.github.gblgo.goland

import org.junit.Assert.*
import org.junit.Test

class GoSourceTest {
    private fun complete(text: String, filename: String = "main.go"): GoSource.Completion? {
        val offset = text.indexOf('|')
        return GoSource.completion(text.replace("|", ""), offset, filename)
    }

    @Test fun routeCandidates() {
        assertEquals(GoSource.routes, complete("// @|\nfunc hello() {}")!!.names)
        assertEquals(listOf("Post", "Put", "Patch"), complete("// @P|\nfunc hello() {}")!!.names)
        assertEquals(listOf("Post"), complete("// @Po|\nfunc hello() {}")!!.names)
        assertEquals(listOf("Get"), complete("  // @g|\nfunc hello() {}")!!.names)
    }

    @Test fun emptyPositionsAndSupplementaryUnicodeTests() {
        assertNull(GoSource.completion("", 0, "main.go"))
        assertNull(GoSource.completion("\n", 0, "main.go"))
        assertEquals(listOf("Test𐐀"), GoSource.tests("func Test𐐨() {}\nfunc Test𐐀() {}").map { it.name })
    }

    @Test fun metadataContexts() {
        assertEquals(listOf("Scan"), complete("// @|\n// comment\nfunc main() {}")!!.names)
        assertEquals(listOf("Group"), complete("// @|\n/* comment */\npackage main")!!.names)
    }

    @Test fun excludesNonCommentsAndTests() {
        assertNull(complete("var value = `// @|`"))
        assertNull(complete("/*\n// @|\n*/"))
        assertNull(complete("// @|\nfunc TestHello() {}", "main_test.go"))
        assertNull(complete("// @|\nfunc hello() {}", "main.txt"))
    }

    @Test fun replacesWholeDirectiveAndPreservesArguments() {
        val context = complete("// @Po|st(\"/x\")\nfunc hello() {}")!!
        assertEquals(4, context.start)
        assertEquals(8, context.end)
        assertTrue(context.hasArguments)
    }

    @Test fun recognizesOnlySupportedLineDirectives() {
        val text = "// @Get(\"/x\")\nvar raw = `// @Post(\"/bad\")`\n/* // @Put(\"/bad\") */\n// @Unknown(\"/bad\")"
        val spans = GoSource.highlights(text)
        assertEquals(listOf("@Get", "\"/x\""), spans.map { text.substring(it.start, it.end) })
        assertFalse(spans[0].argument)
        assertTrue(spans[1].argument)
    }

    @Test fun handlesEscapedQuotesAndMetadata() {
        val text = "// @Scan(\"controller\", \"a\\\"b\")\n// @Group(\"/api\")"
        assertEquals(listOf("@Scan", "\"controller\"", "\"a\\\"b\"", "@Group", "\"/api\""),
            GoSource.highlights(text).map { text.substring(it.start, it.end) })
    }

    @Test fun discoversOrdinaryTestsAndUnicodeNames() {
        val source = "package p\nfunc TestHello(t *testing.T) {}\nfunc TestMain(m *testing.M) {}\nfunc Testhelper() {}\nfunc Test中文(t *testing.T) {}\nfunc Test(t *testing.T) {}"
        assertEquals(listOf("TestHello", "Test中文", "Test"), GoSource.tests(source).map { it.name })
    }

    @Test fun excludesMethodsCommentsStringsAndNestedFunctions() {
        val source = "// func TestComment() {}\nvar v = `func TestString() {}`\nfunc (x T) TestMethod() {}\nfunc helper() { func TestNested() {} }\nfunc TestReal() {}"
        assertEquals(listOf("TestReal"), GoSource.tests(source).map { it.name })
    }

    @Test fun exactSubtestFilters() {
        assertEquals("^TestHello$/^a\\.b$/^one\\+two$", GoSource.testFilter(listOf("TestHello/a.b/one+two")))
        assertEquals("^TestA$", GoSource.testFilter(listOf("TestA", "TestA/sub", "TestA")))
        assertEquals("^TestA$|^TestB$", GoSource.testFilter(listOf("TestA", "TestB")))
        assertEquals("", GoSource.testFilter(emptyList()))
        assertThrows(IllegalArgumentException::class.java) { GoSource.testFilter(listOf("TestA/one", "TestB/two")) }
    }
}
