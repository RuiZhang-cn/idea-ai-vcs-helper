package dev.local.aivcshelper.ai

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonSyntaxException
import dev.local.aivcshelper.model.AiConflictResult
import dev.local.aivcshelper.model.AiProfile
import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.model.ConflictResolutionStatus
import dev.local.aivcshelper.model.ThreeWayContent
import dev.local.aivcshelper.model.VcsConflictFile
import dev.local.aivcshelper.model.VcsConflictType
import dev.local.aivcshelper.spi.AiGatewayClient
import dev.local.aivcshelper.spi.CancellationHandle
import dev.local.aivcshelper.spi.ConflictAiResolver

class DefaultConflictAiResolver(
    private val gatewayClient: AiGatewayClient,
    private val maxSideChars: Int = DEFAULT_MAX_SIDE_CHARS,
    private val gson: Gson = Gson()
) : ConflictAiResolver {

    init {
        require(maxSideChars > 0) { "maxSideChars must be > 0" }
    }

    override fun resolve(
        conflictFile: VcsConflictFile,
        threeWay: ThreeWayContent,
        userHint: String?,
        profile: AiProfile,
        apiKey: String?,
        cancellation: CancellationHandle
    ): AiConflictResult {
        ensureNotCancelled(cancellation)
        val relativePath = normalizeRelativePath(conflictFile.relativePath)

        when (conflictFile.conflictType) {
            VcsConflictType.BINARY -> {
                return AiConflictResult(
                    relativePath = relativePath,
                    status = ConflictResolutionStatus.CANNOT_RESOLVE,
                    reason = "二进制文件不支持文本级自动合并，请选择保留本地（Ours）、保留远端（Theirs）或手动处理。",
                    confidence = 0.0,
                    mergedContent = null,
                    suggestedOptions = DEFAULT_CANNOT_RESOLVE_OPTIONS
                )
            }
            VcsConflictType.TREE -> {
                val detail = conflictFile.description.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                return AiConflictResult(
                    relativePath = relativePath,
                    status = ConflictResolutionStatus.CANNOT_RESOLVE,
                    reason = "树冲突涉及文件删除、移动或重命名$detail，无法安全自动合并，请人工确认文件去留。",
                    confidence = 0.0,
                    mergedContent = null,
                    suggestedOptions = DEFAULT_CANNOT_RESOLVE_OPTIONS
                )
            }
            VcsConflictType.TEXT -> Unit
        }

        val sides = listOfNotNull(
            threeWay.baseContent,
            threeWay.oursContent,
            threeWay.theirsContent,
            threeWay.workingContent
        )
        if (sides.isEmpty()) {
            return AiConflictResult(
                relativePath = relativePath,
                status = ConflictResolutionStatus.CANNOT_RESOLVE,
                reason = "未获取到任何三方内容（Base/Ours/Theirs/Working 均为空），无法执行自动合并。",
                confidence = 0.0,
                mergedContent = null,
                suggestedOptions = DEFAULT_CANNOT_RESOLVE_OPTIONS
            )
        }

        val maxObservedLength = sides.maxOf { it.length }
        if (maxObservedLength > maxSideChars) {
            return AiConflictResult(
                relativePath = relativePath,
                status = ConflictResolutionStatus.CANNOT_RESOLVE,
                reason = "单侧文件内容长度（$maxObservedLength 字符）超过安全全文件合并上限（$maxSideChars 字符），为防止截断丢代码请使用原生三方合并器。",
                confidence = 0.0,
                mergedContent = null,
                suggestedOptions = DEFAULT_CANNOT_RESOLVE_OPTIONS
            )
        }

        val userPrompt = buildResolveUserPrompt(relativePath, threeWay, userHint)
        val parsed = requestAndParseWithSingleRepair(
            profile = profile,
            apiKey = apiKey,
            userPrompt = userPrompt,
            cancellation = cancellation
        )

        return applySafetyGates(relativePath, parsed)
    }

    private fun requestAndParseWithSingleRepair(
        profile: AiProfile,
        apiKey: String?,
        userPrompt: String,
        cancellation: CancellationHandle
    ): ParsedConflictJson {
        ensureNotCancelled(cancellation)
        val firstRaw = gatewayClient.chatCompletion(
            profile = profile,
            apiKey = apiKey,
            systemPrompt = RESOLVE_SYSTEM_PROMPT,
            userPrompt = userPrompt,
            cancellation = cancellation
        )

        val firstError = try {
            return parseConflictJson(firstRaw)
        } catch (e: AiVcsException) {
            if (e.code != AiVcsErrorCode.AI_BAD_RESPONSE) throw e
            e
        } catch (e: Exception) {
            e
        }

        ensureNotCancelled(cancellation)
        val repairUserPrompt = """
你上一次返回的解冲突响应无法解析为合法的 JSON Schema。
错误原因: ${firstError.message ?: firstError::class.java.simpleName}

上一次原始输出（截断前 8000 字符）：
${firstRaw.take(8000)}

请仅输出一个修复后的合法 JSON 对象（包含 status, reason, confidence, mergedContent, suggestedOptions），不要附加额外解释。
        """.trimIndent()

        val repairedRaw = gatewayClient.chatCompletion(
            profile = profile,
            apiKey = apiKey,
            systemPrompt = REPAIR_SYSTEM_PROMPT,
            userPrompt = repairUserPrompt,
            cancellation = cancellation
        )

        return try {
            parseConflictJson(repairedRaw)
        } catch (e: AiVcsException) {
            if (e.code != AiVcsErrorCode.AI_BAD_RESPONSE) throw e
            throw AiVcsException(
                AiVcsErrorCode.AI_BAD_RESPONSE,
                "AI 解冲突响应 JSON 解析失败（自动修复重试后仍无效）: ${e.message}",
                e
            )
        } catch (e: Exception) {
            throw AiVcsException(
                AiVcsErrorCode.AI_BAD_RESPONSE,
                "AI 解冲突响应 JSON 解析失败（自动修复重试后仍无效）: ${e.message}",
                e
            )
        }
    }

    private fun parseConflictJson(rawText: String): ParsedConflictJson {
        val root: JsonObject = try {
            AiJsonExtractor.extractJsonObject(rawText)
        } catch (e: JsonSyntaxException) {
            throw AiVcsException(AiVcsErrorCode.AI_BAD_RESPONSE, e.message ?: "JSON 语法错误", e)
        }

        val statusRaw = root.stringOrNull("status")?.trim()
            ?: throw AiVcsException(AiVcsErrorCode.AI_BAD_RESPONSE, "解冲突响应缺少 status 字段")

        val status = when (statusRaw.uppercase()) {
            "RESOLVED" -> ConflictResolutionStatus.RESOLVED
            "UNCERTAIN" -> ConflictResolutionStatus.UNCERTAIN
            "CANNOT_RESOLVE" -> ConflictResolutionStatus.CANNOT_RESOLVE
            else -> ConflictResolutionStatus.UNCERTAIN
        }

        val reason = root.stringOrNull("reason")?.trim().orEmpty().ifBlank {
            when (status) {
                ConflictResolutionStatus.RESOLVED -> "AI 已结合 Base/Ours/Theirs 语义完成合并"
                ConflictResolutionStatus.UNCERTAIN -> "AI 对冲突合并结果存疑，建议人工复核"
                ConflictResolutionStatus.CANNOT_RESOLVE -> "AI 认为存在语义或结构冲突，无法安全自动解决"
            }
        }

        val rawConfidence = root.doubleOrNull("confidence") ?: 0.0
        val confidence = if (rawConfidence.isFinite()) rawConfidence.coerceIn(0.0, 1.0) else 0.0
        val mergedContent = root.stringOrNull("mergedContent")
        val suggestedOptions = root.stringList("suggestedOptions")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        return ParsedConflictJson(
            status = status,
            reason = reason,
            confidence = confidence,
            mergedContent = mergedContent,
            suggestedOptions = suggestedOptions
        )
    }

    private fun applySafetyGates(relativePath: String, parsed: ParsedConflictJson): AiConflictResult {
        if (parsed.status == ConflictResolutionStatus.CANNOT_RESOLVE) {
            return AiConflictResult(
                relativePath = relativePath,
                status = ConflictResolutionStatus.CANNOT_RESOLVE,
                reason = parsed.reason,
                confidence = parsed.confidence,
                mergedContent = null,
                suggestedOptions = parsed.suggestedOptions.ifEmpty { DEFAULT_CANNOT_RESOLVE_OPTIONS }
            )
        }

        if (parsed.status == ConflictResolutionStatus.RESOLVED) {
            val content = parsed.mergedContent
            if (content.isNullOrBlank()) {
                return AiConflictResult(
                    relativePath = relativePath,
                    status = ConflictResolutionStatus.UNCERTAIN,
                    reason = "模型声称已解决冲突但未返回非空的 mergedContent，已自动降级为存疑状态。原说明: ${parsed.reason}",
                    confidence = minOf(parsed.confidence, 0.3),
                    mergedContent = content,
                    suggestedOptions = parsed.suggestedOptions.ifEmpty { DEFAULT_UNCERTAIN_OPTIONS }
                )
            }

            val residualMarkers = findResidualConflictMarkers(content)
            if (residualMarkers.isNotEmpty()) {
                return AiConflictResult(
                    relativePath = relativePath,
                    status = ConflictResolutionStatus.UNCERTAIN,
                    reason = "合并结果仍包含残留冲突标记（${residualMarkers.joinToString(" / ")}），已自动降级为存疑状态。原说明: ${parsed.reason}",
                    confidence = minOf(parsed.confidence, 0.3),
                    mergedContent = content,
                    suggestedOptions = parsed.suggestedOptions.ifEmpty { DEFAULT_UNCERTAIN_OPTIONS }
                )
            }
        }

        val finalOptions = if (parsed.status == ConflictResolutionStatus.UNCERTAIN && parsed.suggestedOptions.isEmpty()) {
            DEFAULT_UNCERTAIN_OPTIONS
        } else {
            parsed.suggestedOptions
        }

        return AiConflictResult(
            relativePath = relativePath,
            status = parsed.status,
            reason = parsed.reason,
            confidence = parsed.confidence,
            mergedContent = parsed.mergedContent,
            suggestedOptions = finalOptions
        )
    }

    private fun buildResolveUserPrompt(
        relativePath: String,
        threeWay: ThreeWayContent,
        userHint: String?
    ): String {
        val hintSection = if (!userHint.isNullOrBlank()) {
            "\n用户补充解决意图（请优先遵循）:\n${userHint.trim()}\n"
        } else {
            ""
        }
        val surroundingContext = extractConflictContext(threeWay.workingContent)
        val contextSection = if (surroundingContext.isNotEmpty()) {
            "\n=== 冲突块前后上下文片段（WORKING） ===\n$surroundingContext\n"
        } else {
            ""
        }

        return """
冲突文件相对路径: $relativePath
文件编码: ${threeWay.charsetName}
$hintSection$contextSection
=== BASE (共同祖先版本) ===
${threeWay.baseContent ?: "<未提供 BASE 内容>"}

=== OURS (当前本地版本) ===
${threeWay.oursContent ?: "<未提供 OURS 内容>"}

=== THEIRS (远端传入版本) ===
${threeWay.theirsContent ?: "<未提供 THEIRS 内容>"}

=== WORKING (当前工作区含冲突标记原文) ===
${threeWay.workingContent ?: "<未提供 WORKING 内容>"}
        """.trimIndent()
    }

    private fun extractConflictContext(workingContent: String?): String {
        if (workingContent.isNullOrBlank()) return ""
        val lines = workingContent.split(Regex("\r?\n"))
        val markerIndices = lines.indices.filter { idx ->
            val trimmed = lines[idx].trimStart()
            trimmed.startsWith("<<<<<<<") ||
                trimmed.startsWith("|||||||") ||
                trimmed.trimEnd() == "=======" ||
                trimmed.startsWith(">>>>>>>")
        }
        if (markerIndices.isEmpty()) return ""

        val ranges = mutableListOf<IntRange>()
        for (idx in markerIndices) {
            val start = maxOf(0, idx - CONTEXT_RADIUS_LINES)
            val end = minOf(lines.lastIndex, idx + CONTEXT_RADIUS_LINES)
            if (ranges.isNotEmpty() && start <= ranges.last().last + 1) {
                val prev = ranges.removeAt(ranges.lastIndex)
                ranges.add(prev.first..maxOf(prev.last, end))
            } else {
                ranges.add(start..end)
            }
        }

        val sb = StringBuilder()
        for (range in ranges) {
            sb.append("-- lines ").append(range.first + 1).append("..").append(range.last + 1).append(" --\n")
            for (lineIdx in range) {
                sb.append(lineIdx + 1).append(": ").append(lines[lineIdx]).append('\n')
                if (sb.length >= MAX_CONTEXT_SNIPPET_CHARS) {
                    return sb.toString().take(MAX_CONTEXT_SNIPPET_CHARS)
                }
            }
        }
        return sb.toString().trimEnd()
    }

    private data class ParsedConflictJson(
        val status: ConflictResolutionStatus,
        val reason: String,
        val confidence: Double,
        val mergedContent: String?,
        val suggestedOptions: List<String>
    )

    companion object {
        const val DEFAULT_MAX_SIDE_CHARS = 60_000
        private const val CONTEXT_RADIUS_LINES = 15
        private const val MAX_CONTEXT_SNIPPET_CHARS = 8_000

        private val DEFAULT_UNCERTAIN_OPTIONS = listOf(
            "保留本地（Ours）",
            "保留远端（Theirs）",
            "打开 IDEA 原生三方合并器",
            "补充意图让 AI 重试"
        )

        private val DEFAULT_CANNOT_RESOLVE_OPTIONS = listOf(
            "保留本地（Ours）",
            "保留远端（Theirs）",
            "打开 IDEA 原生三方合并器",
            "跳过手动处理"
        )

        fun findResidualConflictMarkers(content: String): List<String> {
            val found = LinkedHashSet<String>()
            for (line in content.lineSequence()) {
                val trimmedStart = line.trimStart()
                when {
                    trimmedStart.startsWith("<<<<<<<") -> found.add("<<<<<<<")
                    trimmedStart.trimEnd() == "=======" -> found.add("=======")
                    trimmedStart.startsWith(">>>>>>>") -> found.add(">>>>>>>")
                    trimmedStart.startsWith("|||||||") -> found.add("|||||||")
                }
            }
            return found.toList()
        }

        private val RESOLVE_SYSTEM_PROMPT = """
你是一名精通代码合并与三方冲突解决的资深工程师。请基于 BASE、OURS、THEIRS 及 WORKING 上下文进行语义级合并。
严格要求：
1. 若两侧修改互不冲突或业务语义明确可融合，返回 status="RESOLVED"，并输出完整、可直接写回磁盘的文件内容 mergedContent（绝对不可包含 <<<<<<<、=======、>>>>>>>、||||||| 等冲突标记，也不可省略未冲突的代码部分）。
2. 若合并存在多种合理理解或可能影响业务逻辑，返回 status="UNCERTAIN"，说明存疑原因并在 suggestedOptions 给出建议方案。
3. 若双方存在不可调和的破坏性逻辑冲突或信息不足以合并，返回 status="CANNOT_RESOLVE"，将 mergedContent 设为 null，并给出清晰原因。
4. 严格只输出一个 JSON 对象，格式如下：
{
  "status": "RESOLVED | UNCERTAIN | CANNOT_RESOLVE",
  "reason": "中文说明合并决策或不可合并的技术原因",
  "confidence": 0.92,
  "mergedContent": "完整合并后的文件内容或 null",
  "suggestedOptions": ["可选人工决策建议"]
}
        """.trimIndent()

        private val REPAIR_SYSTEM_PROMPT = """
你是 JSON 格式修复器。请将先前的解冲突输出修复为严格合法的单一 JSON 对象（含 status, reason, confidence, mergedContent, suggestedOptions），不得输出额外说明。
        """.trimIndent()
    }
}
