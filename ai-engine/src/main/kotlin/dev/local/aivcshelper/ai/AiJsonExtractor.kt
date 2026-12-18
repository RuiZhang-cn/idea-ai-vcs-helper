package dev.local.aivcshelper.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.spi.CancellationHandle
import java.util.concurrent.CancellationException

internal fun ensureNotCancelled(
    cancellation: CancellationHandle,
    message: String = "操作已取消"
) {
    if (cancellation.isCancelled()) {
        throw AiVcsException(AiVcsErrorCode.CANCELLED, message)
    }
    try {
        cancellation.checkCancelled()
    } catch (e: AiVcsException) {
        throw e
    } catch (e: Throwable) {
        val className = e::class.java.simpleName
        if (cancellation.isCancelled() ||
            e is InterruptedException ||
            e is CancellationException ||
            className.contains("Cancel", ignoreCase = true)
        ) {
            throw AiVcsException(AiVcsErrorCode.CANCELLED, message, e)
        }
        throw e
    }
}

internal fun normalizeRelativePath(path: String): String {
    var normalized = path.trim()
        .replace('\\', '/')
        .replace(Regex("/+"), "/")
    while (normalized.startsWith("./")) {
        normalized = normalized.removePrefix("./")
    }
    normalized = normalized.trimStart('/')
    return normalized
}

internal object AiJsonExtractor {
    private val THINK_BLOCK_REGEX = Regex("(?is)<think>.*?</think>")
    private val FENCE_REGEX = Regex("(?is)```(?:json)?\\s*([\\s\\S]*?)```")

    fun extractJsonObject(rawText: String): JsonObject {
        val cleaned = THINK_BLOCK_REGEX.replace(rawText, "").trim()
        if (cleaned.isBlank()) {
            throw JsonSyntaxException("模型响应为空")
        }

        tryParseObject(cleaned)?.let { return it }

        for (match in FENCE_REGEX.findAll(cleaned)) {
            val candidate = match.groupValues.getOrNull(1)?.trim().orEmpty()
            tryParseObject(candidate)?.let { return it }
        }

        findBalancedObject(cleaned)?.let { return it }

        throw JsonSyntaxException("无法从模型响应中提取合法 JSON 对象")
    }

    private fun findBalancedObject(text: String): JsonObject? {
        var searchFrom = 0
        while (searchFrom < text.length) {
            val start = text.indexOf('{', searchFrom)
            if (start < 0) break

            var depth = 0
            var inString = false
            var escaped = false

            for (i in start until text.length) {
                val ch = text[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (inString) {
                    if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            val candidate = text.substring(start, i + 1)
                            tryParseObject(candidate)?.let { return it }
                            break
                        }
                    }
                }
            }

            searchFrom = start + 1
        }
        return null
    }

    private fun tryParseObject(candidate: String): JsonObject? {
        if (candidate.isBlank()) return null
        return try {
            val parsed = JsonParser.parseString(candidate)
            if (parsed != null && parsed.isJsonObject) parsed.asJsonObject else null
        } catch (_: Exception) {
            null
        }
    }
}

internal fun JsonObject.stringOrNull(key: String): String? {
    if (!has(key)) return null
    val elem = get(key) ?: return null
    if (elem.isJsonNull || !elem.isJsonPrimitive) return null
    return elem.asString
}

internal fun JsonObject.intOrNull(key: String): Int? {
    if (!has(key)) return null
    val elem = get(key) ?: return null
    if (elem.isJsonNull || !elem.isJsonPrimitive) return null
    val primitive = elem.asJsonPrimitive
    return if (primitive.isNumber) {
        try {
            primitive.asInt
        } catch (_: Exception) {
            null
        }
    } else if (primitive.isString) {
        primitive.asString.trim().toIntOrNull()
    } else {
        null
    }
}

internal fun JsonObject.doubleOrNull(key: String): Double? {
    if (!has(key)) return null
    val elem = get(key) ?: return null
    if (elem.isJsonNull || !elem.isJsonPrimitive) return null
    val primitive = elem.asJsonPrimitive
    return if (primitive.isNumber) {
        try {
            primitive.asDouble
        } catch (_: Exception) {
            null
        }
    } else if (primitive.isString) {
        primitive.asString.trim().toDoubleOrNull()
    } else {
        null
    }
}

internal fun JsonObject.stringList(key: String): List<String> {
    if (!has(key)) return emptyList()
    val elem = get(key) ?: return emptyList()
    if (!elem.isJsonArray) return emptyList()
    val arr: JsonArray = elem.asJsonArray
    val result = ArrayList<String>(arr.size())
    for (item in arr) {
        if (item != null && !item.isJsonNull && item.isJsonPrimitive) {
            result.add(item.asString)
        }
    }
    return result
}
