package dev.local.aivcshelper.idea

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.util.PsiTreeUtil
import java.nio.file.Paths

data class SyntaxCheckResult(
    val passed: Boolean,
    val errorSummary: String? = null,
    val newErrorCount: Int = 0
)

fun interface ConflictSyntaxChecker {
    fun check(relativePath: String, mergedContent: String, baselineContents: List<String>): SyntaxCheckResult
}

/**
 * Checks whether AI-merged text introduces new [PsiErrorElement] syntax errors
 * compared to the baseline versions (Ours / Theirs / Base).
 */
class PsiConflictSyntaxChecker(
    private val project: Project?
) : ConflictSyntaxChecker {

    override fun check(
        relativePath: String,
        mergedContent: String,
        baselineContents: List<String>
    ): SyntaxCheckResult {
        val targetProject = project ?: return SyntaxCheckResult(passed = true)
        if (targetProject.isDisposed) return SyntaxCheckResult(passed = true)
        val app = ApplicationManager.getApplication() ?: return SyntaxCheckResult(passed = true)
        if (app.isDisposed) return SyntaxCheckResult(passed = true)

        val fileName = runCatching { Paths.get(relativePath.replace('\\', '/')).fileName?.toString() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return SyntaxCheckResult(passed = true)

        return runCatching {
            ReadAction.compute<SyntaxCheckResult, RuntimeException> {
                val fileType = FileTypeRegistry.getInstance().getFileTypeByFileName(fileName)
                if (shouldSkipPsiCheck(fileType)) {
                    return@compute SyntaxCheckResult(passed = true)
                }

                val factory = PsiFileFactory.getInstance(targetProject)
                val mergedErrors = collectSyntaxErrors(factory, fileName, fileType, mergedContent)
                if (mergedErrors.isEmpty()) {
                    return@compute SyntaxCheckResult(passed = true)
                }

                val nonEmptyBaselines = baselineContents.filter { it.isNotBlank() }
                val maxBaselineErrors = if (nonEmptyBaselines.isEmpty()) {
                    0
                } else {
                    nonEmptyBaselines.maxOf { collectSyntaxErrors(factory, fileName, fileType, it).size }
                }

                if (mergedErrors.size <= maxBaselineErrors) {
                    return@compute SyntaxCheckResult(passed = true)
                }

                val delta = mergedErrors.size - maxBaselineErrors
                val details = mergedErrors.take(MAX_REPORTED_ERRORS).joinToString("；") { error ->
                    val line = computeOneBasedLine(mergedContent, error.offset)
                    "第${line}行: ${error.description}"
                }
                SyntaxCheckResult(
                    passed = false,
                    errorSummary = "PSI 语法检查发现新增 $delta 处语法错误（总计 ${mergedErrors.size} 处，基线最多 $maxBaselineErrors 处）：$details",
                    newErrorCount = delta
                )
            }
        }.getOrElse {
            SyntaxCheckResult(passed = true)
        }
    }

    private data class PsiSyntaxErrorInfo(
        val offset: Int,
        val description: String
    )

    private fun shouldSkipPsiCheck(fileType: FileType): Boolean =
        fileType.isBinary || fileType == PlainTextFileType.INSTANCE || fileType == UnknownFileType.INSTANCE

    private fun collectSyntaxErrors(
        factory: PsiFileFactory,
        fileName: String,
        fileType: FileType,
        content: String
    ): List<PsiSyntaxErrorInfo> {
        val psiFile = factory.createFileFromText(fileName, fileType, content)
        return PsiTreeUtil.findChildrenOfType(psiFile, PsiErrorElement::class.java)
            .map { err ->
                PsiSyntaxErrorInfo(
                    offset = err.textOffset.coerceIn(0, content.length),
                    description = err.errorDescription.ifBlank { "语法错误" }
                )
            }
            .sortedBy { it.offset }
    }

    private fun computeOneBasedLine(text: String, offset: Int): Int {
        val clamped = offset.coerceIn(0, text.length)
        var line = 1
        for (i in 0 until clamped) {
            if (text[i] == '\n') {
                line++
            }
        }
        return line
    }

    private companion object {
        const val MAX_REPORTED_ERRORS = 5
    }
}
