package com.github.gblgo.goland

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionConfidence
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.util.ThreeState
import java.nio.charset.StandardCharsets
import java.nio.file.Path

internal class GblCompletionContributor : CompletionContributor() {
    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        val file = parameters.originalFile
        val context = GoSource.completion(file.text, parameters.offset, file.name) ?: return
        val variants = result.withPrefixMatcher(file.text.substring(context.start, parameters.offset))
        for (name in context.names) {
            variants.addElement(com.intellij.codeInsight.lookup.AutoCompletionPolicy.NEVER_AUTOCOMPLETE.applyPolicy(
                LookupElementBuilder.create(name).withPresentableText("@$name")
                .withTypeText(context.detail(name))
                .withInsertHandler { insertion, _ ->
                    val document = insertion.document
                    val tail = insertion.tailOffset
                    val suffix = document.charsSequence.substring(tail).takeWhile { it in 'A'..'Z' || it in 'a'..'z' }.length
                    if (suffix > 0) document.deleteString(tail, tail + suffix)
                    val remaining = document.charsSequence.substring(tail).takeWhile { it != '\n' && it != '\r' }
                    val value = context.argument(name)
                    if (value != null && !remaining.trimStart().startsWith("(")) {
                        val args = context.arguments(name, value)
                        document.insertString(tail, args)
                        val start = tail + args.indexOf(value)
                        insertion.editor.caretModel.moveToOffset(start + value.length)
                        insertion.editor.selectionModel.setSelection(start, start + value.length)
                    }
                    insertion.setAddCompletionChar(false)
                }))
        }
    }
}

internal class GblCompletionConfidence : CompletionConfidence() {
    override fun shouldSkipAutopopup(contextElement: PsiElement, psiFile: PsiFile, offset: Int): ThreeState =
        if (GoSource.completion(psiFile.text, offset, psiFile.name) != null) ThreeState.NO else ThreeState.UNSURE
}

internal class GblTypedHandler : TypedHandlerDelegate() {
    override fun charTyped(c: Char, project: Project, editor: Editor, file: PsiFile): Result {
        if (c == '@' || c in 'A'..'Z' || c in 'a'..'z') {
            val context = GoSource.completion(editor.document.text, editor.caretModel.offset, file.name) ?: return Result.CONTINUE
            if (c != '@' && context.names.size == 1) {
                val document = editor.document
                val stamp = document.modificationStamp
                val offset = editor.caretModel.offset
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed && !editor.isDisposed && document.modificationStamp == stamp &&
                        editor.caretModel.offset == offset && !editor.selectionModel.hasSelection()) {
                        WriteCommandAction.runWriteCommandAction(project) {
                            val name = context.names.single()
                            val value = context.argument(name)
                            val replacement = if (value == null) name else name + context.arguments(name, value)
                            document.replaceString(context.start, context.end, replacement)
                            val start = context.start + if (value == null) replacement.length else replacement.indexOf(value, name.length)
                            val end = start + (value?.length ?: 0)
                            editor.caretModel.moveToOffset(end)
                            if (value != null) editor.selectionModel.setSelection(start, end)
                        }
                    }
                }
            } else AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
        }
        return Result.CONTINUE
    }
}

internal class GblAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        if (element !is PsiFile || element.virtualFile?.extension != "go") return
        for (span in GoSource.highlights(element.text)) {
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION).range(TextRange(span.start, span.end))
                .textAttributes(if (span.argument) DefaultLanguageHighlighterColors.STRING else DefaultLanguageHighlighterColors.FUNCTION_DECLARATION).create()
        }
        val document = element.viewProvider.document ?: return
        val path = Path.of(element.virtualFile.path).toAbsolutePath().normalize()
        for (problem in element.project.getService(GblProjectService::class.java).diagnostics(path)) {
            val range = locationRange(document.text, problem.location.line, problem.location.column)
            holder.newAnnotation(HighlightSeverity.ERROR, problem.message).range(range).create()
        }
    }

    companion object {
        fun locationRange(text: String, line: Int, byteColumn: Int): TextRange {
            var start = 0
            repeat((line - 1).coerceAtLeast(0)) {
                val next = text.indexOf('\n', start)
                start = if (next < 0) text.length else next + 1
            }
            val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
            val row = text.substring(start, end)
            var bytes = 0
            var column = 0
            while (column < row.length) {
                val count = Character.charCount(row.codePointAt(column))
                val length = row.substring(column, column + count).toByteArray(StandardCharsets.UTF_8).size
                if (bytes + length > byteColumn - 1) break
                bytes += length; column += count
            }
            val offset = start + column
            return TextRange(offset, (offset + if (column < row.length) Character.charCount(row.codePointAt(column)) else 0).coerceAtMost(end))
        }
    }
}
