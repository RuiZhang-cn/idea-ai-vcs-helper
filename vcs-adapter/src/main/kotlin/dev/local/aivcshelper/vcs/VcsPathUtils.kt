package dev.local.aivcshelper.vcs

import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

internal object VcsPathUtils {

    private val IS_WINDOWS: Boolean = System.getProperty("os.name", "")
        .lowercase()
        .contains("win")

    private val IGNORED_DIR_SEGMENTS: Set<String> = setOf(
        "target",
        "build",
        ".gradle",
        "node_modules",
        "out",
        ".idea",
        "__pycache__",
        ".svn",
        ".git"
    )

    private val IGNORED_FILE_EXTENSIONS: Set<String> = setOf(
        ".class",
        ".pyc",
        ".pyo",
        ".swp"
    )

    private val IGNORED_FILE_NAMES: Set<String> = setOf(
        ".ds_store",
        "thumbs.db"
    )

    private val WINDOWS_DRIVE_PREFIX = Regex("^[A-Za-z]:.*")

    fun normalizeAbsolutePath(path: String): String {
        if (path.isBlank()) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "路径不能为空")
        }
        return Paths.get(path.trim()).toAbsolutePath().normalize().toString().replace('\\', '/')
    }

    fun normalizeRelativePath(rootPath: String, relativePath: String): String {
        val raw = relativePath.trim('\r', '\n')
        if (raw.isBlank()) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "相对路径不能为空")
        }
        val forward = raw.replace('\\', '/')
        if (forward.startsWith("/") || WINDOWS_DRIVE_PREFIX.matches(forward)) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "检测到非法绝对路径或路径穿越: $relativePath")
        }
        val segments = forward.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." }) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "检测到非法路径穿越: $relativePath")
        }

        val root = Paths.get(rootPath).toAbsolutePath().normalize()
        val resolved = root.resolve(forward).normalize()
        if (!resolved.startsWith(root) || resolved == root) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "检测到非法路径穿越: $relativePath")
        }
        return root.relativize(resolved).toString().replace('\\', '/')
    }

    fun resolveSafePath(rootPath: String, relativePath: String): Path {
        val normalizedRel = normalizeRelativePath(rootPath, relativePath)
        val root = Paths.get(rootPath).toAbsolutePath().normalize()
        val resolved = root.resolve(normalizedRel).normalize()
        if (!resolved.startsWith(root) || resolved == root) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "检测到非法路径穿越: $relativePath")
        }
        return resolved
    }

    fun toScopeRelativePrefixes(rootPath: String, scopePaths: List<String>): List<String> {
        if (scopePaths.isEmpty()) {
            return listOf("")
        }
        val root = Paths.get(rootPath).toAbsolutePath().normalize()
        val prefixes = LinkedHashSet<String>()
        for (scopePath in scopePaths) {
            if (scopePath.isBlank()) {
                continue
            }
            val scope = Paths.get(scopePath.trim()).toAbsolutePath().normalize()
            if (scope == root || root.startsWith(scope)) {
                return listOf("")
            }
            if (scope.startsWith(root)) {
                val rel = root.relativize(scope).toString().replace('\\', '/')
                if (rel.isNotEmpty()) {
                    prefixes.add(rel)
                }
            }
        }
        return prefixes.toList()
    }

    fun matchesScope(relativePath: String, scopePrefixes: List<String>): Boolean {
        if (scopePrefixes.isEmpty()) {
            return false
        }
        if (scopePrefixes.contains("")) {
            return true
        }
        return scopePrefixes.any { prefix ->
            relativePath.equals(prefix, ignoreCase = IS_WINDOWS) ||
                relativePath.startsWith("$prefix/", ignoreCase = IS_WINDOWS)
        }
    }

    fun isIgnoredBuildArtifact(relativePath: String): Boolean {
        val normalized = relativePath.replace('\\', '/').trim('/')
        if (normalized.isEmpty()) {
            return false
        }
        val segments = normalized.split('/')
        for (i in 0 until segments.size - 1) {
            if (isIgnoredDirectoryName(segments[i])) {
                return true
            }
        }
        val last = segments.last()
        if (isIgnoredDirectoryName(last)) {
            return true
        }
        val lowerLast = last.lowercase()
        if (lowerLast in IGNORED_FILE_NAMES) {
            return true
        }
        return IGNORED_FILE_EXTENSIONS.any { lowerLast.endsWith(it) }
    }

    fun isIgnoredDirectoryName(dirName: String): Boolean {
        val lower = dirName.lowercase()
        return lower in IGNORED_DIR_SEGMENTS || lower.startsWith(".gradle-cache")
    }

    fun isLikelyBinary(bytes: ByteArray): Boolean {
        val limit = minOf(bytes.size, 8192)
        for (i in 0 until limit) {
            if (bytes[i] == 0.toByte()) {
                return true
            }
        }
        return false
    }

    fun isLikelyBinaryFile(path: Path): Boolean {
        if (!Files.isRegularFile(path)) {
            return false
        }
        return Files.newInputStream(path).use { input ->
            val buf = ByteArray(8192)
            val read = input.read(buf)
            if (read <= 0) {
                false
            } else {
                for (i in 0 until read) {
                    if (buf[i] == 0.toByte()) {
                        return@use true
                    }
                }
                false
            }
        }
    }

    fun buildAddedTextDiffPreview(
        relativePath: String,
        file: Path,
        maxBytes: Int = 256 * 1024
    ): String {
        if (!Files.isRegularFile(file)) {
            return ""
        }
        val allBytes = Files.readAllBytes(file)
        if (isLikelyBinary(allBytes)) {
            return "Binary file added: $relativePath"
        }
        val truncated = allBytes.size > maxBytes
        val slice = if (truncated) allBytes.copyOf(maxBytes) else allBytes
        val text = String(slice, StandardCharsets.UTF_8)
        if (text.isEmpty()) {
            return "--- /dev/null\n+++ b/$relativePath\n@@ -0,0 +0,0 @@\n"
        }
        val normalizedText = text.replace("\r\n", "\n")
        val rawLines = normalizedText.split('\n')
        val lines = if (rawLines.isNotEmpty() && rawLines.last().isEmpty()) {
            rawLines.dropLast(1)
        } else {
            rawLines
        }
        val sb = StringBuilder()
        sb.append("--- /dev/null\n")
        sb.append("+++ b/").append(relativePath).append('\n')
        sb.append("@@ -0,0 +1,").append(lines.size).append(" @@\n")
        for (line in lines) {
            sb.append('+').append(line).append('\n')
        }
        if (truncated) {
            sb.append("\\ ... preview truncated (file exceeds $maxBytes bytes) ...\n")
        }
        return sb.toString()
    }

    fun findExecutable(candidates: List<String>, explicitPath: String? = null): String {
        val explicit = explicitPath?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) {
            val explicitFile = runCatching { Paths.get(explicit) }.getOrNull()
            return if (explicitFile != null && Files.isRegularFile(explicitFile)) {
                explicitFile.toAbsolutePath().normalize().toString().replace('\\', '/')
            } else {
                explicit
            }
        }
        val pathEnv = System.getenv("PATH").orEmpty()
        if (pathEnv.isNotEmpty()) {
            val dirs = pathEnv.split(File.pathSeparatorChar).filter { it.isNotBlank() }
            for (dir in dirs) {
                for (candidate in candidates) {
                    val file = runCatching { Paths.get(dir, candidate) }.getOrNull() ?: continue
                    if (Files.isRegularFile(file) && (IS_WINDOWS || Files.isExecutable(file))) {
                        return file.toAbsolutePath().normalize().toString().replace('\\', '/')
                    }
                }
            }
        }
        return candidates.first()
    }

    inline fun <T> withTempUtf8File(
        prefix: String,
        suffix: String,
        content: String,
        block: (Path) -> T
    ): T {
        val tempFile = Files.createTempFile(prefix, suffix)
        try {
            Files.writeString(tempFile, content, StandardCharsets.UTF_8)
            return block(tempFile)
        } finally {
            runCatching { Files.deleteIfExists(tempFile) }
        }
    }

    fun toDirectoryPath(path: String): Path {
        val p = Paths.get(path.trim()).toAbsolutePath().normalize()
        return if (Files.isRegularFile(p)) p.parent ?: p else p
    }
}
