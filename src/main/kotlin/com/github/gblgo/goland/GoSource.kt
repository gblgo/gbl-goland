package com.github.gblgo.goland

internal object GoSource {
    val routes = listOf("Get", "Post", "Put", "Patch", "Delete", "Head", "Options")
    private val interfaces = listOf("Client", "Mapper")
    private val functions = listOf("BeforeRequest", "Consumer", "Async", "Worker", "Transactional", "GlobalTransactional",
        "Operation", "Description", "Tag", "Param", "Response", "Hidden")
    private val sql = mapOf(
        "Select" to "SELECT * FROM users WHERE id = @id",
        "Insert" to "INSERT INTO users (name) VALUES (@name)",
        "Update" to "UPDATE users SET name = @name WHERE id = @id",
        "Delete" to "DELETE FROM users WHERE id = @id"
    )
    val directives = (routes + "Group" + "TCC" + interfaces + functions + sql.keys).toSet()
    private val marker = Regex("^//\\s*(@(?:Mapper|Client))\\b")
    private val owner = Regex("@(Mapper|Client)\\s+type\\s+\\S+\\s+interface\\s*\\{[^{}]*$")
    private val directiveName = Regex("^//[ \\t]*@([A-Za-z]+)\\b")
    private val tokens = Regex("//[^\\n]*|/\\*[\\s\\S]*?(?:\\*/|$)|\"(?:\\\\[\\s\\S]|[^\"\\\\])*(?:\"|$)|'(?:\\\\[\\s\\S]|[^'\\\\])*(?:'|$)|`[^`]*(?:`|$)")
    private val prefix = Regex("\\s*//\\s*@([A-Za-z]*)")

    data class Completion(val start: Int, val end: Int, val names: List<String>, val hasArguments: Boolean, val mapper: Boolean) {
        fun argument(name: String): String? = when {
            hasArguments -> null
            mapper -> sql[name]
            name in routes || name == "Group" -> "/path"
            name == "Client" -> "user-service"
            name == "TCC" -> "inventory.reserve"
            name == "Consumer" -> "Orders"
            name == "Operation" -> "Summary"
            name == "Description" -> "Description"
            name == "Tag" -> "Users"
            name == "Param" -> "id"
            name == "Response" -> "Success"
            else -> null
        }

        // Both automatic and explicit completion select the editable argument.
        fun arguments(name: String, value: String): String = when (name) {
            "Param" -> "(\"$value\", \"Description\")"
            "Response" -> "(200, \"$value\")"
            else -> "(\"$value\")"
        }

        fun detail(name: String): String = when {
            mapper -> "SQL " + name.uppercase()
            name in routes -> name.uppercase() + " route"
            name == "Group" -> "Package prefix"
            name == "Client" -> "HTTP client interface"
            name == "BeforeRequest" -> "Outgoing HTTP request hook"
            name == "Mapper" -> "SQL mapper interface"
            name == "Consumer" -> "RocketMQ topic handler (gbl.mq.rocketmq)"
            name == "Transactional" -> "Local database transaction"
            name == "GlobalTransactional" -> "Seata global transaction"
            name == "TCC" -> "Seata TCC action"
            name == "Async" -> "Task submission function"
            name == "Operation" -> "Operation summary"
            name == "Description" -> "Operation description"
            name == "Tag" -> "Swagger group"
            name == "Param" -> "Parameter description and optional example"
            name == "Response" -> "HTTP status and description"
            name == "Hidden" -> "Omit this operation from the API document"
            else -> "Worker loop"
        }
    }
    data class Span(val start: Int, val end: Int, val argument: Boolean)
    data class Test(val name: String, val offset: Int)

    fun completion(text: String, offset: Int, filename: String): Completion? {
        if (!filename.endsWith(".go") || filename.endsWith("_test.go") || offset !in 0..text.length) return null
        val lineStart = if (offset == 0) 0 else text.lastIndexOf('\n', offset - 1) + 1
        val match = prefix.matchEntire(text.substring(lineStart, offset)) ?: return null
        val slash = text.indexOf("//", lineStart)
        if (tokens.findAll(text).none { it.range.first == slash && it.value.startsWith("//") }) return null
        val lineEnd = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
        val after = text.substring(lineEnd).replaceFirst(Regex("^(?:\\s*//[^\\n]*|\\s*/\\*[\\s\\S]*?\\*/)*"), "").trimStart()
        val code = tokens.replace(text.substring(0, slash)) { marker.find(it.value)?.groupValues?.get(1) ?: " " }
        // The enclosing interface determines whether @Delete takes SQL or a route.
        val kind = owner.find(code)?.groupValues?.get(1)
        val names = when {
            kind == "Mapper" -> sql.keys.toList()
            kind == "Client" -> routes
            Regex("^package\\b").containsMatchIn(after) -> listOf("Group")
            Regex("^func\\s+main\\s*\\(").containsMatchIn(after) -> emptyList()
            Regex("^type\\s+\\S+\\s+interface\\b").containsMatchIn(after) -> interfaces
            Regex("^type\\s+\\S+\\s+struct\\b").containsMatchIn(after) -> listOf("TCC")
            Regex("^func\\b").containsMatchIn(after) -> routes + functions
            else -> routes + functions + interfaces + "TCC"
        }
        val name = match.groupValues[1]
        val end = offset + text.substring(offset, lineEnd).takeWhile { it.isLetter() && it.code < 128 }.length
        return Completion(offset - name.length, end, names.filter { it.startsWith(name, true) },
            text.substring(end, lineEnd).trimStart().startsWith("("), kind == "Mapper")
    }

    fun highlights(text: String): List<Span> = buildList {
        for (token in tokens.findAll(text)) {
            if (!token.value.startsWith("//")) continue
            val name = directiveName.find(token.value) ?: continue
            if (name.groupValues[1] !in directives) continue
            val group = name.groups[1]!!
            add(Span(token.range.first + group.range.first - 1, token.range.first + group.range.last + 1, false))
            val tail = token.value.substring(name.range.last + 1)
            val open = Regex("^[ \\t]*\\(").find(tail) ?: continue
            val base = token.range.first + name.range.last + 1 + open.value.length
            for (quoted in Regex("\"(?:\\\\[^\\r\\n]|[^\"\\\\\\r\\n])*\"|\\)").findAll(tail.substring(open.value.length))) {
                if (quoted.value == ")") break
                add(Span(base + quoted.range.first, base + quoted.range.last + 1, true))
            }
        }
    }

    fun tests(text: String): List<Test> {
        val masked = text.toCharArray()
        for (token in tokens.findAll(text)) {
            for (i in token.range) if (masked[i] != '\n' && masked[i] != '\r') masked[i] = ' '
        }
        val source = String(masked)
        val pattern = Regex("\\bfunc\\s+(Test[\\p{L}\\p{Nd}_]*)\\s*\\(")
        var cursor = 0
        var depth = 0
        return buildList {
            for (match in pattern.findAll(source)) {
                while (cursor < match.range.first) {
                    when (source[cursor++]) { '{' -> depth++; '}' -> depth-- }
                }
                val name = match.groupValues[1]
                if (depth == 0 && name != "TestMain" && (name.length == 4 || !Character.isLowerCase(name.codePointAt(4)))) {
                    add(Test(name, match.groups[1]!!.range.first))
                }
            }
        }
    }

    fun testFilter(names: Collection<String>): String {
        val selected = names.distinct().filter { name -> names.none { parent -> parent != name && name.startsWith("$parent/") } }
        require(selected.size <= 1 || selected.none { '/' in it }) { "Run distinct subtest selections separately to preserve exact filters." }
        return selected.joinToString("|") { name ->
            name.split('/').joinToString("/") { part -> "^" + part.replace(Regex("[\\\\^$.*+?()\\[\\]{}|]")) { "\\" + it.value } + "$" }
        }
    }
}
