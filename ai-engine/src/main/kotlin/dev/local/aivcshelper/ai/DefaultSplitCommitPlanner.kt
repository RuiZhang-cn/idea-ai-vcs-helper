package dev.local.aivcshelper.ai

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonSyntaxException
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.model.CommitConventionSettings
import dev.local.aivcshelper.model.CommitLanguage
import dev.local.aivcshelper.model.CommitStyle
import dev.local.aivcshelper.model.SplitCommitGroup
import dev.local.aivcshelper.model.SplitCommitPlan
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.model.VcsType
import dev.local.aivcshelper.spi.AiGatewayClient
import dev.local.aivcshelper.spi.CancellationHandle
import dev.local.aivcshelper.spi.SplitCommitPlanner

class DefaultSplitCommitPlanner(
    private val gatewayClient: AiGatewayClient,
    private val diffBudgetTrimmer: DiffBudgetTrimmer = DiffBudgetTrimmer(),
    private val gson: Gson = Gson()
) : SplitCommitPlanner {

    override fun plan(
        rootPath: String,
        vcsType: VcsType,
        changes: List<VcsChangedFile>,
        convention: CommitConventionSettings,
        profile: AiProfile,
        apiKey: String?,
        cancellation: CancellationHandle
    ): SplitCommitPlan {
        ensureNotCancelled(cancellation)
        if (changes.isEmpty()) {
            return SplitCommitPlan(
                rootPath = rootPath,
                vcsType = vcsType,
                groups = emptyList(),
                warnings = listOf("当前没有待提交的变更文件")
            )
        }

        val canonicalByPath = LinkedHashMap<String, VcsChangedFile>()
        for (change in changes) {
            val normalized = normalizeRelativePath(change.relativePath)
            if (normalized.isNotBlank() && !canonicalByPath.containsKey(normalized)) {
                canonicalByPath[normalized] = change.copy(relativePath = normalized)
            }
        }
        val canonicalChanges = canonicalByPath.values.toList()
        val validPaths = canonicalByPath.keys.toList()
        val validPathSet = canonicalByPath.keys

        val trimResult = diffBudgetTrimmer.trim(canonicalChanges)
        val warnings = trimResult.warnings.toMutableList()

        val systemPrompt = buildSystemPrompt(convention)
        val userPrompt = if (trimResult.requiresTwoStageGrouping) {
            warnings.add(
                "变更规模超出单次上下文阈值（${canonicalChanges.size} 个文件），已启用两阶段分组摘要"
            )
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

        val parsed = requestAndParseWithSingleRepair(
            profile = profile,
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            validPaths = validPaths,
            warnings = warnings,
            cancellation = cancellation
        )

        return buildValidatedPlan(
            rootPath = rootPath,
            vcsType = vcsType,
            parsed = parsed,
            validPaths = validPaths,
            validPathSet = validPathSet,
            convention = convention,
            warnings = warnings
        )
    }

    private fun requestAndParseWithSingleRepair(
        profile: AiProfile,
        apiKey: String?,
        systemPrompt: String,
        userPrompt: String,
        validPaths: List<String>,
        warnings: MutableList<String>,
        cancellation: CancellationHandle
    ): ParsedSplitJson {
        ensureNotCancelled(cancellation)
        val firstRaw = gatewayClient.chatCompletion(
            profile = profile,
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            cancellation = cancellation
        )

        val firstError = try {
            return parseSplitResponse(firstRaw)
        } catch (e: AiVcsException) {
            if (e.code != AiVcsErrorCode.AI_BAD_RESPONSE) throw e
            e
        } catch (e: Exception) {
            e
        }

        ensureNotCancelled(cancellation)
        val repairUserPrompt = buildRepairUserPrompt(
            parseError = firstError.message ?: firstError::class.java.simpleName,
            rawResponse = firstRaw,
            validPaths = validPaths
        )
        val repairedRaw = gatewayClient.chatCompletion(
            profile = profile,
            apiKey = apiKey,
            systemPrompt = REPAIR_SYSTEM_PROMPT,
            userPrompt = repairUserPrompt,
            cancellation = cancellation
        )

        return try {
            val result = parseSplitResponse(repairedRaw)
            warnings.add("模型首次返回 JSON 格式异常，已自动修复重试成功")
            result
        } catch (e: AiVcsException) {
            if (e.code != AiVcsErrorCode.AI_BAD_RESPONSE) throw e
            throw AiVcsException(
                AiVcsErrorCode.AI_BAD_RESPONSE,
                "AI 拆分提交响应 JSON 解析失败（自动修复重试后仍无效）: ${e.message}",
                e
            )
        } catch (e: Exception) {
            throw AiVcsException(
                AiVcsErrorCode.AI_BAD_RESPONSE,
                "AI 拆分提交响应 JSON 解析失败（自动修复重试后仍无效）: ${e.message}",
                e
            )
        }
    }

    private fun parseSplitResponse(rawText: String): ParsedSplitJson {
        val root: JsonObject = try {
            AiJsonExtractor.extractJsonObject(rawText)
        } catch (e: JsonSyntaxException) {
            throw AiVcsException(AiVcsErrorCode.AI_BAD_RESPONSE, e.message ?: "JSON 语法错误", e)
        }

        val groupsElem = root.get("groups")
        if (groupsElem == null || !groupsElem.isJsonArray) {
            throw AiVcsException(AiVcsErrorCode.AI_BAD_RESPONSE, "JSON 缺少 groups 数组字段")
        }

        val rawGroups = mutableListOf<RawGroup>()
        for ((idx, item) in groupsElem.asJsonArray.withIndex()) {
            if (item == null || !item.isJsonObject) {
                throw AiVcsException(AiVcsErrorCode.AI_BAD_RESPONSE, "groups[$idx] 必须是 JSON 对象")
            }
            val obj = item.asJsonObject
            val orderIndex = maxOf(0, obj.intOrNull("orderIndex") ?: idx)
            val title = obj.stringOrNull("title").orEmpty().trim()
            val commitMessage = obj.stringOrNull("commitMessage").orEmpty().trim()
            val rationale = obj.stringOrNull("rationale").orEmpty().trim()
            val filePaths = obj.stringList("filePaths")
            rawGroups.add(
                RawGroup(
                    originalPosition = idx,
                    orderIndex = orderIndex,
                    title = title,
                    commitMessage = commitMessage,
                    rationale = rationale,
                    filePaths = filePaths
                )
            )
        }

        val modelWarnings = root.stringList("warnings")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        return ParsedSplitJson(groups = rawGroups, warnings = modelWarnings)
    }

    private fun buildValidatedPlan(
        rootPath: String,
        vcsType: VcsType,
        parsed: ParsedSplitJson,
        validPaths: List<String>,
        validPathSet: Set<String>,
        convention: CommitConventionSettings,
        warnings: MutableList<String>
    ): SplitCommitPlan {
        warnings.addAll(parsed.warnings)

        val sortedRawGroups = parsed.groups.sortedWith(
            compareBy<RawGroup> { it.orderIndex }.thenBy { it.originalPosition }
        )

        val assignedPaths = HashSet<String>()
        val finalGroups = mutableListOf<SplitCommitGroup>()

        for (rawGroup in sortedRawGroups) {
            val cleanPaths = mutableListOf<String>()
            for (rawPath in rawGroup.filePaths) {
                val normalized = normalizeRelativePath(rawPath)
                if (normalized.isEmpty()) continue
                if (normalized !in validPathSet) {
                    warnings.add("已剔除模型幻觉/不存在的文件路径: $normalized")
                    continue
                }
                if (!assignedPaths.add(normalized)) {
                    warnings.add("文件路径重复出现在多个分组，已保留在首次出现的分组: $normalized")
                    continue
                }
                cleanPaths.add(normalized)
            }

            if (cleanPaths.isEmpty()) {
                val label = rawGroup.title.ifBlank { rawGroup.commitMessage.lineSequence().firstOrNull().orEmpty() }
                warnings.add("分组 '${label.ifBlank { "#${rawGroup.orderIndex}" }}' 无有效待提交文件，已忽略")
                continue
            }

            val resolvedCommitMsg = rawGroup.commitMessage.ifBlank {
                rawGroup.title.ifBlank { buildFallbackCommitMessage(convention, cleanPaths) }
            }
            val resolvedTitle = rawGroup.title.ifBlank {
                resolvedCommitMsg.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { "提交分组 ${finalGroups.size + 1}" }
            }

            finalGroups.add(
                SplitCommitGroup(
                    id = "group-${finalGroups.size + 1}",
                    orderIndex = finalGroups.size,
                    title = resolvedTitle,
                    commitMessage = resolvedCommitMsg,
                    rationale = rawGroup.rationale,
                    filePaths = cleanPaths,
                    selectedFilePaths = cleanPaths.toSet()
                )
            )
        }

        val missingPaths = validPaths.filter { it !in assignedPaths }
        if (missingPaths.isNotEmpty()) {
            warnings.add(
                "模型遗漏了 ${missingPaths.size} 个待提交文件，已自动归入兜底未分组: ${missingPaths.joinToString(", ")}"
            )
            val fallbackMessage = buildFallbackCommitMessage(convention, missingPaths)
            finalGroups.add(
                SplitCommitGroup(
                    id = "group-fallback",
                    orderIndex = finalGroups.size,
                    title = "未分组变更（自动兜底）",
                    commitMessage = fallbackMessage,
                    rationale = "模型返回方案遗漏了部分待提交文件，系统自动归入兜底分组以确保全量覆盖。",
                    filePaths = missingPaths,
                    selectedFilePaths = missingPaths.toSet()
                )
            )
        }

        return SplitCommitPlan(
            rootPath = rootPath,
            vcsType = vcsType,
            groups = finalGroups,
            warnings = warnings.distinct()
        )
    }

    private fun buildSystemPrompt(convention: CommitConventionSettings): String {
        val styleRule = when (convention.style) {
            CommitStyle.CONVENTIONAL_COMMITS ->
                "提交格式必须遵守 Conventional Commits（如 feat(scope): ... / fix(scope): ... / refactor(scope): ... / test(scope): ... / docs(scope): ... / chore(scope): ...）。"
            CommitStyle.SIMPLE_CHINESE ->
                "提交信息采用简洁明了的中文描述核心改动，无需强制使用英文 type(scope) 前缀。"
            CommitStyle.CUSTOM ->
                "提交风格需严格遵循自定义规范：${convention.customPrompt.ifBlank { "按功能内聚编写清晰提交信息" }}。"
        }

        val languageRule = when (convention.language) {
            CommitLanguage.ZH_CN -> "title、commitMessage 的正文说明以及 rationale 必须使用简体中文（代码标识符和文件路径保持原样）。"
            CommitLanguage.EN_US -> "title, commitMessage, and rationale MUST be written in concise English."
        }

        val ticketRule = if (convention.ticketPrefixTemplate.isNotBlank()) {
            "每条 commitMessage 第一行必须包含单号前缀模板：${convention.ticketPrefixTemplate.trim()}"
        } else {
            "无需额外添加工单号前缀。"
        }

        val extraCustomRule = if (convention.style != CommitStyle.CUSTOM && convention.customPrompt.isNotBlank()) {
            "\n额外提交规范要求：${convention.customPrompt.trim()}"
        } else {
            ""
        }

        return """
你是一名资深版本控制与软件工程架构专家，需要将一组待提交文件按「业务功能主题高内聚」原则拆分为少量清晰、可独立提交与回滚的 Commit 分组。

规范与拆分粒度要求：
1. $styleRule
2. $languageRule
3. $ticketRule$extraCustomRule
4. 高内聚功能分组原则（禁止按代码分层硬拆）：属于同一业务需求、功能模块或 Bug 修复的所有关联文件——包括 Model/Entity/DTO、配置类、Controller/Service/Mapper/Util 实现以及对应的单元测试——必须合并到同一个 Commit 分组中，禁止为了拆分而拆出大量仅包含 1 个文件的碎片提交。
5. 合理收敛分组规模：若全部改动都属于同一个功能或修复，允许且推荐只输出 1 个分组；通常 5–20 个文件的改动应收敛为 2–4 个高内聚分组（原则上不超过 5–6 组），仅当单个文件确属完全独立的配置/文档/单点 Bugfix 时才单独成组。
6. 依赖顺序：仅在不同功能主题分组之间存在真实依赖时，用从小到大连续递增的 orderIndex 表示提交顺序（从 0 开始）。
7. 严格路径约束：filePaths 中的每个路径必须与输入待提交文件清单完全一致，不得编造不存在的路径，也不得遗漏任何一个输入文件，且每个文件只能出现一次。
8. 严格只输出一个 JSON 对象，禁止附加额外解释或非 JSON 文本，JSON Schema 如下：
{
  "groups": [
    {
      "orderIndex": 0,
      "title": "简短分组标题",
      "commitMessage": "完整提交信息",
      "rationale": "拆分依据与依赖说明",
      "filePaths": ["relative/path/File.kt"]
    }
  ],
  "warnings": ["可选风险或注意事项"]
}
        """.trimIndent()
    }

    private fun buildSingleStageUserPrompt(vcsType: VcsType, trimResult: DiffTrimResult): String {
        val manifest = trimResult.files.joinToString("\n") { "- ${it.relativePath} [${it.status.name}]" }
        val diffs = diffBudgetTrimmer.renderForPrompt(trimResult)
        return """
VCS 类型: ${vcsType.name}
待提交文件总计: ${trimResult.files.size} 个（必须 100% 全部归入分组，严禁遗漏或编造路径）

文件清单：
$manifest

变更详情：
$diffs
        """.trimIndent()
    }

    private fun buildStageOneUserPrompt(batchIndex: Int, totalBatches: Int, batch: List<TrimmedFileDiff>): String {
        val rendered = diffBudgetTrimmer.renderBatchForPrompt(batch)
        return """
这是大型变更的第 $batchIndex/$totalBatches 批次，请总结每个文件的职责、所属功能主题及依赖关系，务必保留每个文件的准确路径：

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
待提交文件总计: ${trimResult.files.size} 个（最终输出 JSON 的 filePaths 必须 100% 覆盖下列全部路径，且不得编造不存在的路径）
拆分粒度提示：请按业务功能或修复主题高内聚合并不同代码分层的文件，避免拆分出过多仅有 1 个文件的碎片提交。

完整文件清单：
$manifest

各批次变更摘要：
$summaries
        """.trimIndent()
    }

    private fun buildRepairUserPrompt(
        parseError: String,
        rawResponse: String,
        validPaths: List<String>
    ): String {
        val pathList = validPaths.joinToString("\n") { "- $it" }
        return """
你上一次返回的拆分提交响应无法解析为合法的 JSON Schema。
错误原因: $parseError

允许使用的完整文件路径清单：
$pathList

你的上一次原始输出（截断前 8000 字符）：
${rawResponse.take(8000)}

请仅输出一个修复后的合法 JSON 对象（包含 groups 数组），不要包含任何解释。
        """.trimIndent()
    }

    private fun buildFallbackCommitMessage(
        convention: CommitConventionSettings,
        filePaths: List<String>
    ): String {
        val prefix = convention.ticketPrefixTemplate.trim().let {
            if (it.isEmpty()) "" else "$it "
        }
        val base = when (convention.language) {
            CommitLanguage.EN_US -> {
                if (convention.style == CommitStyle.CONVENTIONAL_COMMITS) {
                    "chore: commit remaining ${filePaths.size} ungrouped file(s)"
                } else {
                    "Commit remaining ${filePaths.size} ungrouped file(s)"
                }
            }
            CommitLanguage.ZH_CN -> {
                if (convention.style == CommitStyle.CONVENTIONAL_COMMITS) {
                    "chore: 提交其余 ${filePaths.size} 个未分组变更文件"
                } else {
                    "提交其余 ${filePaths.size} 个未分组变更文件"
                }
            }
        }
        return "$prefix$base"
    }

    private data class RawGroup(
        val originalPosition: Int,
        val orderIndex: Int,
        val title: String,
        val commitMessage: String,
        val rationale: String,
        val filePaths: List<String>
    )

    private data class ParsedSplitJson(
        val groups: List<RawGroup>,
        val warnings: List<String>
    )

    companion object {
        private val STAGE_ONE_SYSTEM_PROMPT = """
你是一名代码变更分析助手。请用简洁结构化文本概括当前批次内各文件的改动要点、功能归属及依赖关系，务必保留每个文件的原始相对路径（不要省略或改名）。
        """.trimIndent()

        private val REPAIR_SYSTEM_PROMPT = """
你是 JSON 格式修复器。请将先前的模型输出修复为严格合法的单一 JSON 对象，必须包含 groups 数组（每项含 orderIndex, title, commitMessage, rationale, filePaths），不得输出任何额外说明。
        """.trimIndent()
    }
}
