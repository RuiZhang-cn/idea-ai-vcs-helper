package dev.local.aivcshelper.vcs

import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.spi.CommandOutput
import dev.local.aivcshelper.spi.VcsCommandExecutor
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ProcessVcsCommandExecutor(
    private val defaultEnv: Map<String, String> = DEFAULT_ENV
) : VcsCommandExecutor {

    companion object {
        val DEFAULT_ENV: Map<String, String> = mapOf(
            "GIT_TERMINAL_PROMPT" to "0",
            "GCM_INTERACTIVE" to "never",
            "LC_ALL" to "C.UTF-8",
            "LANG" to "C.UTF-8"
        )
    }

    override fun execute(
        workingDir: String,
        command: List<String>,
        timeoutSeconds: Int,
        envOverrides: Map<String, String>
    ): CommandOutput {
        if (command.isEmpty()) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "执行命令不能为空")
        }
        if (timeoutSeconds <= 0) {
            throw AiVcsException(AiVcsErrorCode.VALIDATION_ERROR, "超时时间必须大于 0: $timeoutSeconds")
        }

        val pb = ProcessBuilder(command)
        if (workingDir.isNotBlank()) {
            val rawDir = Paths.get(workingDir.trim()).toAbsolutePath().normalize()
            val dir = if (Files.isRegularFile(rawDir)) rawDir.parent else rawDir
            if (dir == null || !Files.isDirectory(dir)) {
                throw AiVcsException(AiVcsErrorCode.VCS_COMMAND_FAILED, "工作目录不存在: $workingDir")
            }
            pb.directory(dir.toFile())
        }

        val env = pb.environment()
        defaultEnv.forEach { (k, v) -> env[k] = v }
        envOverrides.forEach { (k, v) -> env[k] = v }

        val process = try {
            pb.start()
        } catch (e: IOException) {
            throw AiVcsException(
                AiVcsErrorCode.VCS_COMMAND_FAILED,
                "无法启动命令 '${command.first()}': ${e.message}",
                e
            )
        }

        // 关闭标准输入，避免外部 VCS 工具阻塞等待交互输入
        runCatching { process.outputStream.close() }

        val stdoutBytes = AtomicReference(ByteArray(0))
        val stderrBytes = AtomicReference(ByteArray(0))

        val stdoutThread = Thread {
            runCatching { stdoutBytes.set(process.inputStream.readAllBytes()) }
        }.apply {
            isDaemon = true
            name = "vcs-stdout-reader"
            start()
        }

        val stderrThread = Thread {
            runCatching { stderrBytes.set(process.errorStream.readAllBytes()) }
        }.apply {
            isDaemon = true
            name = "vcs-stderr-reader"
            start()
        }

        val finished = try {
            process.waitFor(timeoutSeconds.toLong(), TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            destroyProcessTree(process)
            joinQuietly(stdoutThread, 1000)
            joinQuietly(stderrThread, 1000)
            throw AiVcsException(AiVcsErrorCode.CANCELLED, "VCS 命令执行被中断: ${command.joinToString(" ")}", e)
        }

        if (!finished) {
            destroyProcessTree(process)
            joinQuietly(stdoutThread, 2000)
            joinQuietly(stderrThread, 2000)
            throw AiVcsException(
                AiVcsErrorCode.VCS_COMMAND_FAILED,
                "VCS 命令执行超时(${timeoutSeconds}s): ${command.joinToString(" ")}"
            )
        }

        joinQuietly(stdoutThread, 5000)
        joinQuietly(stderrThread, 5000)

        val stdout = String(stdoutBytes.get(), StandardCharsets.UTF_8)
        val stderr = String(stderrBytes.get(), StandardCharsets.UTF_8)
        return CommandOutput(
            exitCode = process.exitValue(),
            stdout = stdout,
            stderr = stderr
        )
    }

    private fun destroyProcessTree(process: Process) {
        runCatching {
            process.descendants().forEach { child ->
                runCatching { child.destroyForcibly() }
            }
        }
        runCatching { process.destroyForcibly() }
    }

    private fun joinQuietly(thread: Thread, millis: Long) {
        runCatching { thread.join(millis) }
    }
}
