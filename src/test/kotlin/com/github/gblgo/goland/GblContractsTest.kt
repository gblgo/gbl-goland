package com.github.gblgo.goland

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Path

class GblContractsTest {
    @Test fun pluginDescriptorAndLiveTemplatesAreComplete() {
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val descriptor = factory.newDocumentBuilder().parse(javaClass.getResourceAsStream("/META-INF/plugin.xml"))
        assertEquals("com.github.gblgo.gbl", descriptor.getElementsByTagName("id").item(0).textContent)
        val templates = factory.newDocumentBuilder().parse(javaClass.getResourceAsStream("/liveTemplates/GBL.xml"))
        val nodes = templates.getElementsByTagName("template")
        val names = (0 until nodes.length).map { nodes.item(it).attributes.getNamedItem("name").nodeValue }
        assertEquals((GoSource.routes + listOf("Scan", "Group")).map { "gbl$it" }.toSet(), names.toSet())
        val contexts = templates.getElementsByTagName("option")
        assertTrue((0 until contexts.length).all { contexts.item(it).attributes.getNamedItem("name").nodeValue in setOf("GO", "GO_FILE") })
    }

    @Test fun parsesAdjacentPackageRecords() {
        val records = packages("{\"Dir\":\"a{b}\",\"Name\":\"main\"}\n{\"Dir\":\"c\"}")
        assertEquals(2, records.size)
        assertEquals("a{b}", records[0].string("Dir"))
        assertEquals("", records[1].string("Name"))
    }

    @Test fun rejectsIncompleteOrNonObjectPackageData() {
        assertThrows(Exception::class.java) { packages("{\"Dir\":") }
        assertThrows(Exception::class.java) { packages("[]") }
    }

    @Test fun enforcesDirectoryBoundaries() {
        val root = Path.of("application").toAbsolutePath()
        assertTrue(within(root, root.resolve("cmd/server")))
        assertFalse(within(root, root.resolve("../elsewhere")))
        assertFalse(within(root, Path.of(root.toString() + "-other")))
    }

    @Test fun parsesRouteDiagnosticsAndRelatedDeclaration() {
        val root = Path.of("application").toAbsolutePath()
        val text = "gbl: ${root.resolve("main.go")}:12:5: duplicate GET /x (first declared at ${root.resolve("handler.go")}:3:2)\nexit status 1"
        val problem = GblProjectService.parseDiagnostics(root, text).single()
        assertEquals(root.resolve("main.go"), problem.location.file)
        assertEquals(12, problem.location.line)
        assertEquals(root.resolve("handler.go"), problem.first!!.file)
    }

    @Test fun refusesDiagnosticsOutsideApplication() {
        val root = Path.of("application").toAbsolutePath()
        assertTrue(GblProjectService.parseDiagnostics(root, "../other.go:1:1: error").isEmpty())
        assertTrue(GblProjectService.parseDiagnostics(root, "main.go:0:1: error").isEmpty())
    }

    @Test fun convertsGoByteColumnsToUtf16Offsets() {
        val source = "// 中文😀 route\nnext"
        val offset = source.indexOf("route")
        val bytes = source.substring(0, offset).toByteArray(Charsets.UTF_8).size + 1
        assertEquals(offset, GblAnnotator.locationRange(source, 1, bytes).startOffset)
        assertEquals(source.length, GblAnnotator.locationRange(source, 99, 999).startOffset)
    }

    @Test fun preservesBeforeLaunchStateAcrossSerialization() {
        val task = GblPrepareTask().apply {
            isEnabled = true
            application = "app"
            program = "app/package"
            originalGoFlags = "-tags=custom"
            injectedGoFlags = "-tags=custom -overlay=generated"
            overlayOption = "-overlay=generated"
        }
        val element = org.jdom.Element("option")
        task.writeExternal(element)
        val restored = GblPrepareTask()
        restored.readExternal(element)
        assertEquals(task.application, restored.application)
        assertEquals(task.program, restored.program)
        assertEquals(task.originalGoFlags, restored.originalGoFlags)
        assertEquals(task.injectedGoFlags, restored.injectedGoFlags)
        assertEquals(task.overlayOption, restored.overlayOption)
        restored.originalGoFlags = null
        restored.writeExternal(element)
        assertNull(element.getAttributeValue("originalGoFlags"))
    }

    @Test fun publishesStableContentIsolatedTestOverlays() {
        val root = java.nio.file.Files.createTempDirectory("gbl-overlay-test")
        val application = root.resolve("application with spaces")
        val first = GblPrepareTaskProvider.testManifest(application, "package main\n", root)
        assertEquals(first, GblPrepareTaskProvider.testManifest(application, "package main\n", root))
        assertNotEquals(first, GblPrepareTaskProvider.testManifest(application, "package main\n// changed\n", root))
        val manifest = com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(first)).asJsonObject
        val source = java.nio.file.Path.of(manifest.getAsJsonObject("Replace").get(application.resolve("zz_gbl_routes_test.go").toString()).asString)
        assertEquals("package main\n", java.nio.file.Files.readString(source))
    }

    @Test fun preservesOtherDiagnosticsAndNormalizesMissingFrameworkHint() {
        val message = "before\nno required module provides package $CLI; to add it:\n\tgo get $CLI\nafter"
        val formatted = GoCli.frameworkMessage(message)
        assertTrue(formatted.startsWith("before\nWARN GBL framework dependency"))
        assertTrue(formatted.endsWith("\nafter"))
        assertTrue(formatted.contains("go get $FRAMEWORK"))
        assertFalse(formatted.contains("go get $CLI"))
        assertEquals("unrelated\r\noutput", GoCli.frameworkMessage("unrelated\r\noutput"))
    }
}
