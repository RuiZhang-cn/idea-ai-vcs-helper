package dev.local.aivcshelper.settings

import dev.local.aivcshelper.model.SensitiveFinding
import dev.local.aivcshelper.model.VcsChangedFile
import dev.local.aivcshelper.spi.SensitiveDataScanner
import dev.local.aivcshelper.spi.SensitiveScanResult

/**
 * Scans unified diff texts (and plain multi-line diffs) for secrets and connection passwords,
 * reporting original line numbers and producing redacted copies for outbound AI prompts.
 */
class RegexSensitiveDataScanner : SensitiveDataScanner {

    override fun scanAndRedact(files: List<VcsChangedFile>): SensitiveScanResult {
        val allFindings = mutableListOf<SensitiveFinding>()
        val redactedFiles = files.map { file ->
            if (file.isBinary || file.diffText.isEmpty()) {
                file
            } else {
                val (findings, redactedDiff) = scanSingleDiff(file.relativePath, file.diffText)
                allFindings.addAll(findings)
                if (findings.isEmpty()) file else file.copy(diffText = redactedDiff)
            }
        }
        return SensitiveScanResult(
            findings = allFindings,
            redactedFiles = redactedFiles
        )
    }

    private fun scanSingleDiff(relativePath: String, diffText: String): Pair<List<SensitiveFinding>, String> {
        val lineSeparator = if (diffText.contains("\r\n")) "\r\n" else "\n"
        val rawLines = diffText.split(LINE_SPLIT_REGEX)
        val outLines = ArrayList<String>(rawLines.size)
        val findings = mutableListOf<SensitiveFinding>()

        var inHunk = false
        var inPemBlock = false
        var oldLine = 1
        var newLine = 1

        for ((index, rawLine) in rawLines.withIndex()) {
            val hunkMatch = HUNK_HEADER_REGEX.matchEntire(rawLine)
            if (hunkMatch != null) {
                inHunk = true
                inPemBlock = false
                oldLine = hunkMatch.groupValues[1].toInt()
                newLine = hunkMatch.groupValues[2].toInt()
                outLines.add(rawLine)
                continue
            }

            if (isGlobalDiffHeader(rawLine) || (!inHunk && isPreHunkMetadataHeader(rawLine))) {
                inHunk = false
                inPemBlock = false
                outLines.add(rawLine)
                continue
            }

            val lineNumber: Int
            val diffPrefix: String
            val content: String

            if (inHunk) {
                when {
                    rawLine.startsWith("+") -> {
                        lineNumber = newLine
                        newLine++
                        diffPrefix = "+"
                        content = rawLine.substring(1)
                    }

                    rawLine.startsWith("-") -> {
                        lineNumber = oldLine
                        oldLine++
                        diffPrefix = "-"
                        content = rawLine.substring(1)
                    }

                    rawLine.startsWith("\\") -> {
                        outLines.add(rawLine)
                        continue
                    }

                    rawLine.startsWith(" ") -> {
                        lineNumber = newLine
                        oldLine++
                        newLine++
                        diffPrefix = " "
                        content = rawLine.substring(1)
                    }

                    else -> {
                        lineNumber = newLine
                        oldLine++
                        newLine++
                        diffPrefix = ""
                        content = rawLine
                    }
                }
            } else {
                lineNumber = index + 1
                diffPrefix = ""
                content = rawLine
            }

            if (inPemBlock) {
                val endMatch = PEM_END_REGEX.find(content)
                if (endMatch != null) {
                    val suffix = content.substring(endMatch.range.last + 1)
                    outLines.add("${diffPrefix}[REDACTED:$RULE_PEM_PRIVATE_KEY]$suffix")
                    inPemBlock = false
                } else {
                    outLines.add("${diffPrefix}[REDACTED:$RULE_PEM_PRIVATE_KEY]")
                }
                continue
            }

            val beginMatch = PEM_BEGIN_REGEX.find(content)
            if (beginMatch != null) {
                findings.add(
                    SensitiveFinding(
                        filePath = relativePath,
                        ruleName = RULE_PEM_PRIVATE_KEY,
                        maskedSnippet = "${beginMatch.value} [REDACTED]",
                        lineNumber = lineNumber
                    )
                )
                val endMatch = PEM_END_REGEX.find(content, startIndex = beginMatch.range.last + 1)
                if (endMatch != null) {
                    val redacted = buildString {
                        append(content, 0, beginMatch.range.first)
                        append("[REDACTED:$RULE_PEM_PRIVATE_KEY]")
                        append(content, endMatch.range.last + 1, content.length)
                    }
                    outLines.add(diffPrefix + scanLineRules(relativePath, lineNumber, redacted, findings))
                } else {
                    val prefixBeforeBegin = content.substring(0, beginMatch.range.first)
                    outLines.add("$diffPrefix$prefixBeforeBegin[REDACTED:$RULE_PEM_PRIVATE_KEY]")
                    inPemBlock = true
                }
                continue
            }

            val redactedContent = scanLineRules(relativePath, lineNumber, content, findings)
            outLines.add(diffPrefix + redactedContent)
        }

        return findings to outLines.joinToString(lineSeparator)
    }

    private fun scanLineRules(
        relativePath: String,
        lineNumber: Int,
        initialContent: String,
        findings: MutableList<SensitiveFinding>
    ): String {
        var line = initialContent

        line = redactUrlCredential(
            line = line,
            regex = JDBC_URL_USERINFO_REGEX,
            ruleName = RULE_JDBC_PASSWORD,
            relativePath = relativePath,
            lineNumber = lineNumber,
            findings = findings
        )
        line = redactUrlCredential(
            line = line,
            regex = JDBC_ORACLE_THIN_REGEX,
            ruleName = RULE_JDBC_PASSWORD,
            relativePath = relativePath,
            lineNumber = lineNumber,
            findings = findings
        )
        line = redactPrefixSecret(
            line = line,
            regex = JDBC_PARAM_PASSWORD_REGEX,
            ruleName = RULE_JDBC_PASSWORD,
            relativePath = relativePath,
            lineNumber = lineNumber,
            findings = findings
        )
        line = redactUrlCredential(
            line = line,
            regex = REDIS_URL_REGEX,
            ruleName = RULE_REDIS_PASSWORD,
            relativePath = relativePath,
            lineNumber = lineNumber,
            findings = findings
        )
        line = redactUrlCredential(
            line = line,
            regex = MONGO_URL_REGEX,
            ruleName = RULE_MONGO_PASSWORD,
            relativePath = relativePath,
            lineNumber = lineNumber,
            findings = findings
        )
        line = redactPrefixSecret(
            line = line,
            regex = BEARER_TOKEN_REGEX,
            ruleName = RULE_BEARER_TOKEN,
            relativePath = relativePath,
            lineNumber = lineNumber,
            findings = findings
        )
        line = redactPrefixSecret(
            line = line,
            regex = AUTHORIZATION_OTHER_REGEX,
            ruleName = RULE_AUTHORIZATION_TOKEN,
            relativePath = relativePath,
            lineNumber = lineNumber,
            findings = findings
        )
        line = redactStandaloneSecret(
            line = line,
            regex = SK_API_KEY_REGEX,
            ruleName = RULE_SK_API_KEY,
            relativePath = relativePath,
            lineNumber = lineNumber,
            findings = findings
        )
        line = redactStandaloneSecret(
            line = line,
            regex = CLOUD_ACCESS_KEY_REGEX,
            ruleName = RULE_CLOUD_ACCESS_KEY,
            relativePath = relativePath,
            lineNumber = lineNumber,
            findings = findings
        )
        line = redactKeyValueCredential(
            line = line,
            regex = AK_SK_ASSIGNMENT_REGEX,
            ruleName = RULE_AK_SK_CREDENTIAL,
            relativePath = relativePath,
            lineNumber = lineNumber,
            findings = findings
        )

        return line
    }

    private fun redactUrlCredential(
        line: String,
        regex: Regex,
        ruleName: String,
        relativePath: String,
        lineNumber: Int,
        findings: MutableList<SensitiveFinding>
    ): String {
        return regex.replace(line) { match ->
            val prefix = match.groupValues[1]
            val secret = match.groupValues[2]
            val suffix = match.groupValues[3]
            if (isPlaceholder(secret)) {
                match.value
            } else {
                findings.add(
                    SensitiveFinding(
                        filePath = relativePath,
                        ruleName = ruleName,
                        maskedSnippet = "$prefix${maskSecret(secret)}$suffix",
                        lineNumber = lineNumber
                    )
                )
                "$prefix[REDACTED:$ruleName]$suffix"
            }
        }
    }

    private fun redactPrefixSecret(
        line: String,
        regex: Regex,
        ruleName: String,
        relativePath: String,
        lineNumber: Int,
        findings: MutableList<SensitiveFinding>
    ): String {
        return regex.replace(line) { match ->
            val prefix = match.groupValues[1]
            val secret = match.groupValues[2]
            if (isPlaceholder(secret)) {
                match.value
            } else {
                findings.add(
                    SensitiveFinding(
                        filePath = relativePath,
                        ruleName = ruleName,
                        maskedSnippet = "$prefix${maskSecret(secret)}",
                        lineNumber = lineNumber
                    )
                )
                "$prefix[REDACTED:$ruleName]"
            }
        }
    }

    private fun redactKeyValueCredential(
        line: String,
        regex: Regex,
        ruleName: String,
        relativePath: String,
        lineNumber: Int,
        findings: MutableList<SensitiveFinding>
    ): String {
        return regex.replace(line) { match ->
            val prefix = match.groupValues[1]
            val secret = match.groupValues[2]
            val quoteSuffix = match.groupValues[3]
            if (isPlaceholder(secret)) {
                match.value
            } else {
                findings.add(
                    SensitiveFinding(
                        filePath = relativePath,
                        ruleName = ruleName,
                        maskedSnippet = "$prefix${maskSecret(secret)}$quoteSuffix",
                        lineNumber = lineNumber
                    )
                )
                "$prefix[REDACTED:$ruleName]$quoteSuffix"
            }
        }
    }

    private fun redactStandaloneSecret(
        line: String,
        regex: Regex,
        ruleName: String,
        relativePath: String,
        lineNumber: Int,
        findings: MutableList<SensitiveFinding>
    ): String {
        return regex.replace(line) { match ->
            val secret = match.groupValues[1]
            if (isPlaceholder(secret)) {
                match.value
            } else {
                findings.add(
                    SensitiveFinding(
                        filePath = relativePath,
                        ruleName = ruleName,
                        maskedSnippet = maskSecret(secret),
                        lineNumber = lineNumber
                    )
                )
                "[REDACTED:$ruleName]"
            }
        }
    }

    private fun isGlobalDiffHeader(line: String): Boolean =
        line.startsWith("diff --git ") ||
            line.startsWith("Index: ") ||
            line.startsWith("===================================================================")

    private fun isPreHunkMetadataHeader(line: String): Boolean =
        line.startsWith("index ") ||
            line.startsWith("--- ") ||
            line.startsWith("+++ ") ||
            line.startsWith("new file mode ") ||
            line.startsWith("deleted file mode ") ||
            line.startsWith("old mode ") ||
            line.startsWith("new mode ") ||
            line.startsWith("similarity index ") ||
            line.startsWith("rename from ") ||
            line.startsWith("rename to ")

    private fun isPlaceholder(secret: String): Boolean {
        val trimmed = secret.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed.startsWith("[REDACTED")) return true
        if ((trimmed.startsWith("\${") && trimmed.endsWith("}")) ||
            (trimmed.startsWith("{{") && trimmed.endsWith("}}")) ||
            (trimmed.startsWith("<") && trimmed.endsWith(">"))
        ) {
            return true
        }
        return trimmed.all { it == '*' || it == 'x' || it == 'X' }
    }

    private fun maskSecret(secret: String): String {
        if (secret.length <= 6) return "******"
        val prefixLen = if (secret.length >= 12) 4 else 2
        val suffixLen = if (secret.length >= 12) 3 else 2
        return "${secret.take(prefixLen)}****${secret.takeLast(suffixLen)}"
    }

    companion object {
        const val RULE_PEM_PRIVATE_KEY = "PEM_PRIVATE_KEY"
        const val RULE_JDBC_PASSWORD = "JDBC_CONNECTION_PASSWORD"
        const val RULE_REDIS_PASSWORD = "REDIS_CONNECTION_PASSWORD"
        const val RULE_MONGO_PASSWORD = "MONGO_CONNECTION_PASSWORD"
        const val RULE_BEARER_TOKEN = "BEARER_TOKEN"
        const val RULE_AUTHORIZATION_TOKEN = "AUTHORIZATION_TOKEN"
        const val RULE_SK_API_KEY = "SK_API_KEY"
        const val RULE_CLOUD_ACCESS_KEY = "CLOUD_ACCESS_KEY_ID"
        const val RULE_AK_SK_CREDENTIAL = "AK_SK_CREDENTIAL"

        private val LINE_SPLIT_REGEX = Regex("""\r?\n""")
        private val HUNK_HEADER_REGEX = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@.*$""")
        private val PEM_BEGIN_REGEX = Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----""")
        private val PEM_END_REGEX = Regex("""-----END [A-Z0-9 ]*PRIVATE KEY-----""")

        private val JDBC_PARAM_PASSWORD_REGEX =
            Regex("""(?i)\b(jdbc:[a-z0-9_+.-]+:[^\s"'`<>]*?[?&;](?:password|pwd)=)([^&\s"'`;<>]+)""")
        private val JDBC_URL_USERINFO_REGEX =
            Regex("""(?i)\b(jdbc:[a-z0-9_+.-]+://[^:\s/@"'`<>]+:)([^@\s"'`<>]+)(@[^\s"'`<>]+)""")
        private val JDBC_ORACLE_THIN_REGEX =
            Regex("""(?i)\b(jdbc:oracle:thin:[^/\s@"'`<>]+/)([^@\s"'`<>]+)(@[^\s"'`<>]+)""")
        private val REDIS_URL_REGEX =
            Regex("""(?i)\b(rediss?://[^:\s/@"'`<>]*:)([^@\s"'`<>]+)(@[^\s"'`<>]+)""")
        private val MONGO_URL_REGEX =
            Regex("""(?i)\b(mongodb(?:\+srv)?://[^:\s/@"'`<>]+:)([^@\s"'`<>]+)(@[^\s"'`<>]+)""")

        private val BEARER_TOKEN_REGEX =
            Regex("""(?i)\b((?:Authorization["']?\s*[:=]\s*["']?)?Bearer\s+)([A-Za-z0-9._~+/=-]{12,})""")
        private val AUTHORIZATION_OTHER_REGEX =
            Regex("""(?i)\b(Authorization["']?\s*[:=]\s*["']?(?:Basic|Token|ApiKey)\s+)([A-Za-z0-9._~+/=-]{12,})""")

        private val SK_API_KEY_REGEX =
            Regex("""\b(sk-(?:proj-|live-|test-|ant-api\d*-)?[A-Za-z0-9_-]{16,})\b""")
        private val CLOUD_ACCESS_KEY_REGEX =
            Regex("""\b((?:AKIA|ASIA|AIDA|AROA)[0-9A-Z]{16}|LTAI[A-Za-z0-9]{12,24}|AKID[A-Za-z0-9]{20,40})\b""")
        private val AK_SK_ASSIGNMENT_REGEX =
            Regex("""(?i)\b((?:aws_)?(?:access[_-]?key(?:[_-]?id)?|secret[_-]?(?:access[_-]?)?key|app[_-]?secret|ak|sk)\b["']?\s*[:=]\s*["']?)([A-Za-z0-9/+=_-]{12,})(["']?)""")
    }
}
