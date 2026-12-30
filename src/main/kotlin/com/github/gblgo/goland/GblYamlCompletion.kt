package com.github.gblgo.goland

import com.google.gson.JsonParser
import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.lookup.AutoCompletionPolicy
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.openapi.editor.Document

/** Complete partially typed block mappings without evaluating YAML tags or reading secrets. */
internal class GblYamlCompletion : CompletionContributor() {
    private companion object {
        val catalog by lazy {
            checkNotNull(GblYamlCompletion::class.java.getResourceAsStream("/application-settings.json"))
                .bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
        }
        val filename = Regex("""application(?:-[\w-]+)?\.ya?ml""")
        val editing = Regex("""( *)(- +)?(?:([\w-]+) *: +)?([\w-]*)""")
        val keyLine = Regex("""( *)(- +)?([\w-]+) *:(.*)""")
        fun Document.line(row: Int) = charsSequence.substring(getLineStartOffset(row), getLineEndOffset(row))
        fun String.ignored() = isBlank() || trimStart().startsWith('#')
        fun String.boundary() = startsWith("---") || startsWith("...")
        fun word(c: Char) = c.isLetterOrDigit() || c == '-' || c == '_'
    }

    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        if (!filename.matches(parameters.originalFile.name)) return
        val document = parameters.editor.document
        val offset = parameters.offset
        val row = document.getLineNumber(offset)
        val before = document.charsSequence.substring(document.getLineStartOffset(row), offset)
        val after = document.charsSequence.substring(offset, document.getLineEndOffset(row))
        val (spaces, dash, key, prefix) = editing.matchEntire(before)?.destructured ?: return
        val indent = spaces.length + dash.length
        val parents = mutableListOf<String>()
        val used = mutableSetOf<String>()
        var level = spaces.length
        var siblings = dash.isEmpty()
        // Only suppress keys from this mapping, including the current list item.
        for (i in row - 1 downTo 0) {
            val text = document.line(i)
            if (text.ignored()) continue
            if (text.boundary()) break
            val match = keyLine.matchEntire(text)
            if (match == null) {
                if (text.takeWhile { it == ' ' }.length < level) return
                continue
            }
            val (pad, marker, name, value) = match.destructured
            val depth = pad.length + marker.length
            if (siblings && depth == indent) used.add(name)
            if (marker.isNotEmpty() && depth == indent) siblings = false
            if (depth < level) {
                if (!value.ignored()) return
                parents.add(0, name)
                siblings = false
                level = pad.length
            }
        }
        if (level != 0) return
        // Preserve the user's source name in the detail shown for each suggestion.
        val path = parents.joinToString(".")
        val section = when {
            // Resolve legacy fields without suggesting the old group for new configurations.
            path == "gbl.cloud.rocketmq" -> "gbl.mq.rocketmq"
            parents.size == 4 && path.startsWith("gbl.datasource.sources.") -> "gbl.datasource.sources.*"
            else -> path
        }
        val fields = catalog.getAsJsonObject(section) ?: return
        for (i in row + 1 until document.lineCount) {
            val text = document.line(i)
            if (text.ignored()) continue
            if (text.boundary() || text.takeWhile { it == ' ' }.length < indent) break
            val match = keyLine.matchEntire(text) ?: continue
            if (match.groupValues[1].length == indent) used.add(match.groupValues[3])
        }
        val rest = after.dropWhile(::word).trimStart()
        if (rest.isNotEmpty() && !rest.startsWith('#') && (key.isNotEmpty() || !rest.startsWith(':'))) return
        val names = if (key.isEmpty()) fields.keySet() - used else
            fields.getAsJsonObject(key)?.getAsJsonArray("values")?.map { it.asString } ?: return
        val variants = result.withPrefixMatcher(prefix)
        for (name in names.filter { it.startsWith(prefix) }) {
            val property = key.ifEmpty { name }
            val full = (parents + property).joinToString(".")
            val field = fields.getAsJsonObject(property)
            val suffix = when {
                key.isNotEmpty() || rest.startsWith(':') -> ""
                catalog.has(full) -> ":"
                else -> ": "
            }
            val item = LookupElementBuilder.create(name).withTypeText(full)
                .withTailText("  " + field.get("description").asString, true)
                .withInsertHandler { context, _ ->
                    val tail = context.tailOffset
                    val doc = context.document
                    val end = doc.getLineEndOffset(doc.getLineNumber(tail))
                    val remaining = doc.charsSequence.substring(tail, end).takeWhile(::word)
                    doc.replaceString(tail, tail + remaining.length, suffix)
                    context.editor.caretModel.moveToOffset(tail + suffix.length)
                    context.setAddCompletionChar(false)
                    if (suffix == ": " && field.has("values")) {
                        AutoPopupController.getInstance(context.project).scheduleAutoPopup(context.editor)
                    }
                }
            variants.addElement(AutoCompletionPolicy.NEVER_AUTOCOMPLETE.applyPolicy(item))
        }
    }
}
