package dev.local.aivcshelper.ai

import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.model.CommitConventionSettings
import dev.local.aivcshelper.model.CommitLanguage
import dev.local.aivcshelper.model.CommitStyle
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.spi.AiGatewayClient
import dev.local.aivcshelper.spi.CancellationHandle
import dev.local.aivcshelper.spi.CommitMessageGenerator

/**
 * Generates a single ready-to-use commit message directly from the user's checked files and diffs.
 */
class DefaultCommitMessageGenerator(
    private val gatewayClient: AiGatewayClient,
    private val diffBudgetTrimmer: DiffBudgetTrimmer = DiffBudgetTrimmer()
) : CommitMessageGenerator {

    override fun generate(
        vcsType: VcsType,
        changes: List<VcsChangedFile>,
        convention: CommitConventionSettings,
        profile: AiProfile,
        apiKey: String?,
        cancellation: CancellationHandle
    ): String {
        ensureNotCancelled(cancellation)
        if (changes.isEmpty()) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "当前没有待生成提交信息的变更文件")
        }

        val canonicalByPath = LinkedHashMap<String, VcsChangedFile>()
        for (change in changes) {
            val normalized = normalizeRelativePath(change.relativePath)
            if (normalized.isNotBlank() && !canonicalByPath.containsKey(normalized)) {
                canonicalByPath[normalized] = change.copy(relativePath = normalized)
            }
        }
        val canonicalChanges = canonicalByPath.values.toList()
        if (canonicalChanges.isEmpty()) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "当前没有有效的文件变更路径")
        }

        val trimResult = diffBudgetTrimmer.trim(canonicalChanges)
        val systemPrompt = buildSystemPrompt(convention)
        val userPrompt = if (trimResult.requiresTwoStageGrouping) {
            val batches = diffBudgetTrimmer.splitIntoStageOneBatches(trimResult)
            val batchSummaries = ArrayList<String>(batches.size)
            for ((index, batch) in batches.withIndex()) {
                ensureNotCancelled(cancellation)
                val summary = gatewayClient.chatCompletion(
                    profile = profile,
                    apiKey = apiKey,
                    systemPrompt = STAGE_ONE_SYSTEM_PROMPT,
                    userPrompt = buildStageOneUserPrompt(index + 1, batches.size, batch),
                    cancellation = cancellation
                )
                batchSummaries.add("批次 ${index + 1}/${batches.size}:\n$summary")
            }
            buildStageTwoUserPrompt(vcsType, trimResult, batchSummaries)
        } else {
            buildSingleStageUserPrompt(vcsType, trimResult)
        }

        ensureNotCancelled(cancellation)
        val rawReply = gatewayClient.chatCompletion(
            profile = profile,
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            cancellation = cancellation
        )
        return sanitizeCommitMessage(rawReply)
    }

    internal fun sanitizeCommitMessage(raw: String): String {
        var text = raw.replace("\r\n", "\n").trim()
        val fencedMatch = CODE_FENCE_REGEX.matchEntire(text)
        if (fencedMatch != null) {
            text = fencedMatch.groupValues[1].trim()
        }
        if (text.length >= 2 &&
            ((text.startsWith('"') && text.endsWith('"')) || (text.startsWith('\'') && text.endsWith('\'')))
        ) {
            text = text.substring(1, text.length - 1).trim()
        }
        val cleaned = text.lines()
            .dropWhile { it.isBlank() }
            .reversed()
            .dropWhile { it.isBlank() }
            .reversed()
            .joinToString("\n")
            .trim()
        if (cleaned.isBlank()) {
            throw AiVcsException(AiVcsErrorCode.AI_BAD_RESPONSE, "AI 未返回有效的提交信息内容")
        }
        return cleaned
    }

    private fun buildSystemPrompt(convention: CommitConventionSettings): String {
        val styleRule = when (convention.style) {
            CommitStyle.CONVENTIONAL_COMMITS ->
                "提交信息必须遵守 Conventional Commits（首行使用 feat(scope): ... / fix(scope): ... / refactor(scope): ... / test(scope): ... / docs(scope): ... / chore(scope): ... 等规范前缀）。"
            CommitStyle.SIMPLE_CHINESE ->
                "提交信息采用简洁明了的中文描述核心改动，无需强制使用英文 type(scope) 前缀。"
            CommitStyle.CUSTOM ->
                "提交风格需严格遵循自定义规范：${convention.customPrompt.ifBlank { "按功能内聚编写清晰提交信息" }}。"
        }

        val languageRule = when (convention.language) {
            CommitLanguage.ZH_CN -> "提交主题与正文说明必须使用简体中文（代码标识符和文件路径保持原样）。"
            CommitLanguage.EN_US -> "The commit subject and body MUST be written in concise, idiomatic English."
        }

        val ticketRule = if (convention.ticketPrefixTemplate.isNotBlank()) {
            "提交信息第一行必须包含单号前缀模板：${convention.ticketPrefixTemplate.trim()}"
        } else {
            "无需额外添加工单号前缀。"
        }

        val extraCustomRule = if (convention.style != CommitStyle.CUSTOM && convention.customPrompt.isNotBlank()) {
            "\n额外提交规范要求：${convention.customPrompt.trim()}"
        } else {
            ""
        }

        return """
你是一名资深软件工程师。请根据用户勾选的待提交文件清单与 Diff 变更，直接生成一条可直接填入 IDE 提交框的高质量 Commit Message。

规范与格式要求：
1. $styleRule
2. $languageRule
3. $ticketRule$extraCustomRule
4. 结构简洁清晰：第 1 行为准确概括本次核心改动的标题（建议不超过 72 个字符）；若改动涉及多个要点，空一行后用简洁的 `- ` 列表补充 2–5 条关键变更要点；若改动单一聚焦，直接输出 1 行即可。
5. 只依据真实可见的变更内容归纳“做了什么及关键目的”，严禁编造未出现的修改。
6. 严格只输出最终可用的 Commit Message 纯文本：禁止输出 JSON、禁止包裹 Markdown 代码块（```）、禁止添加任何解释性前后缀或引号。
        """.trimIndent()
    }

    private fun buildSingleStageUserPrompt(vcsType: VcsType, trimResult: DiffTrimResult): String {
        val manifest = trimResult.files.joinToString("\n") { "- ${it.relativePath} [${it.status.name}]" }
        val diffs = diffBudgetTrimmer.renderForPrompt(trimResult)
        return """
VCS 类型: ${vcsType.name}
本次勾选待提交文件: ${trimResult.files.size} 个

文件清单：
$manifest

变更详情：
$diffs
        """.trimIndent()
    }

    private fun buildStageOneUserPrompt(batchIndex: Int, totalBatches: Int, batch: List<TrimmedFileDiff>): String {
        val rendered = diffBudgetTrimmer.renderBatchForPrompt(batch)
        return """
这是本次待提交变更的第 $batchIndex/$totalBatches 批次，请用简洁要点总结各文件的核心修改内容与意图：

$rendered
        """.trimIndent()
    }

    private fun buildStageTwoUserPrompt(
        vcsType: VcsType,
        trimResult: DiffTrimResult,
        batchSummaries: List<String>
    ): String {
        val manifest = trimResult.files.joinToString("\n") { "- ${it.relativePath} [${it.status.name}]" }
        val summaries = batchSummaries.joinToString("\n\n")
        return """
VCS 类型: ${vcsType.name}
本次勾选待提交文件总计: ${trimResult.files.size} 个

完整文件清单：
$manifest

各批次变更摘要：
$summaries
        """.trimIndent()
    }

    private companion object {
        val CODE_FENCE_REGEX = Regex("^```[^\\n]*\\n([\\s\\S]*?)\\n```$")

        val STAGE_ONE_SYSTEM_PROMPT = """
你是一名代码变更摘要助手。请用简明结构化要点概括本批次内文件的核心改动与业务意图，保留关键模块/类名信息。
        """.trimIndent()
    }
}
