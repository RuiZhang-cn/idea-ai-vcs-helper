package dev.local.aivcshelper.idea

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.serviceContainer.NonInjectable
import com.intellij.util.net.HttpConfigurable
import com.intellij.vcsUtil.VcsUtil
import dev.local.aivcshelper.ai.DefaultCommitMessageGenerator
import dev.local.aivcshelper.ai.DefaultConflictAiResolver
import dev.local.aivcshelper.ai.DefaultSplitCommitPlanner
import dev.local.aivcshelper.ai.DiffBudgetTrimmer
import dev.local.aivcshelper.ai.OpenAiCompatibleClient
import dev.local.aivcshelper.model.AiVcsErrorCode
import dev.local.aivcshelper.model.AiVcsException
import dev.local.aivcshelper.settings.DefaultSettingsRepository
import dev.local.aivcshelper.settings.RegexSensitiveDataScanner
import dev.local.aivcshelper.spi.AiGatewayClient
import dev.local.aivcshelper.spi.CancellationHandle
import dev.local.aivcshelper.spi.CommitMessageGenerator
import dev.local.aivcshelper.spi.ConflictAiResolver
import dev.local.aivcshelper.spi.IdeProxyResolver
import dev.local.aivcshelper.spi.IdeaVcsBridge
import dev.local.aivcshelper.spi.SensitiveDataScanner
import dev.local.aivcshelper.spi.SettingsRepository
import dev.local.aivcshelper.spi.SplitCommitPlanner
import dev.local.aivcshelper.spi.VcsService
import dev.local.aivcshelper.vcs.CompositeVcsService
import java.awt.Component
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.nio.file.Paths
import javax.swing.SwingUtilities

val IDEA_VCS_BRIDGE_EP: ExtensionPointName<IdeaVcsBridge> =
    ExtensionPointName.create("io.github.ruizhangcn.aivcshelper.ideaVcsBridge")

/**
 * Adapts IntelliJ IDEA's global [HttpConfigurable] proxy settings to [IdeProxyResolver].
 */
class IdeaHttpProxyResolver : IdeProxyResolver {
    override fun resolveProxyForUrl(targetUrl: String): Proxy? {
        val app = ApplicationManager.getApplication() ?: return null
        if (app.isDisposed) return null
        val httpConfigurable = runCatching { HttpConfigurable.getInstance() }.getOrNull() ?: return null
        val uri = runCatching { URI(targetUrl.trim()) }.getOrNull() ?: return null

        val selected = runCatching {
            httpConfigurable.onlyBySettingsSelector.select(uri)
        }.getOrNull().orEmpty()
        for (proxy in selected) {
            if (proxy != null && runCatching { HttpConfigurable.isRealProxy(proxy) }.getOrDefault(false)) {
                return proxy
            }
        }

        if (!httpConfigurable.USE_HTTP_PROXY) {
            return null
        }
        val isException = runCatching { httpConfigurable.isProxyException(uri) }.getOrDefault(false)
        if (isException) {
            return null
        }
        val host = httpConfigurable.PROXY_HOST?.trim().orEmpty()
        val port = httpConfigurable.PROXY_PORT
        if (host.isEmpty() || port !in 1..65535) {
            return null
        }
        val type = if (httpConfigurable.PROXY_TYPE_IS_SOCKS) Proxy.Type.SOCKS else Proxy.Type.HTTP
        return Proxy(type, InetSocketAddress(host, port))
    }
}

/**
 * Bridges IntelliJ [ProgressIndicator] cancellation to [CancellationHandle].
 */
class ProgressIndicatorCancellationHandle(
    private val indicator: ProgressIndicator?
) : CancellationHandle {
    override fun isCancelled(): Boolean = indicator?.isCanceled == true

    override fun checkCancelled() {
        val current = indicator ?: return
        if (current.isCanceled) {
            throw AiVcsException(AiVcsErrorCode.CANCELLED, "操作已被用户取消")
        }
        try {
            current.checkCanceled()
        } catch (e: ProcessCanceledException) {
            throw AiVcsException(AiVcsErrorCode.CANCELLED, "操作已被用户取消", e)
        }
    }
}

internal object IdeaProjectSupport {
    fun normalizePath(path: String): String =
        runCatching { Paths.get(path.trim()).toAbsolutePath().normalize().toString().replace('\\', '/') }
            .getOrDefault(path.trim().replace('\\', '/').trimEnd('/'))

    fun findOpenProjectForPath(projectBasePath: String, targetPath: String): Project? {
        val app = ApplicationManager.getApplication() ?: return null
        if (app.isDisposed) return null
        val projects = runCatching { ProjectManager.getInstance().openProjects }.getOrNull()?.filter { !it.isDisposed }
            .orEmpty()
        if (projects.isEmpty()) return null

        val normTarget = normalizePath(targetPath)
        val normBase = normalizePath(projectBasePath)

        val matched = projects
            .mapNotNull { proj ->
                val base = proj.basePath?.let { normalizePath(it) } ?: return@mapNotNull null
                val matchesTarget = normTarget == base || normTarget.startsWith("$base/")
                val matchesBase = normBase == base || normBase.startsWith("$base/")
                if (matchesTarget || matchesBase) base.length to proj else null
            }
            .maxByOrNull { it.first }
            ?.second

        return matched ?: projects.firstOrNull()
    }

    fun refreshVcsAfterMutation(project: Project?, rootPath: String) {
        if (project == null || project.isDisposed) return
        val app = ApplicationManager.getApplication() ?: return
        if (app.isDisposed) return

        val nioPath = runCatching { Paths.get(rootPath.trim()).toAbsolutePath().normalize() }.getOrNull()
        if (nioPath != null) {
            runCatching { VfsUtil.markDirtyAndRefresh(true, true, true, nioPath) }
        }

        runCatching {
            val dirtyManager = VcsDirtyScopeManager.getInstance(project)
            if (nioPath != null) {
                val rootFilePath = VcsUtil.getFilePath(nioPath.toFile(), true)
                dirtyManager.dirDirtyRecursively(rootFilePath)
            } else {
                dirtyManager.markEverythingDirty()
            }
        }.onFailure {
            runCatching { VcsDirtyScopeManager.getInstance(project).markEverythingDirty() }
        }
    }

    fun runWithWriteIntent(action: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app != null && !app.isDisposed) {
            WriteIntentReadAction.run(Runnable { action() })
        } else {
            action()
        }
    }

    fun saveAllDocumentsSafely() {
        val app = ApplicationManager.getApplication()
        if (app != null && !app.isDisposed) {
            runWithWriteIntent {
                FileDocumentManager.getInstance().saveAllDocuments()
            }
        }
    }

    fun invokeLaterOnEdt(modalityComponent: Component? = null, action: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app != null && !app.isDisposed) {
            val modality = if (modalityComponent != null) {
                ModalityState.stateForComponent(modalityComponent)
            } else {
                ModalityState.defaultModalityState()
            }
            app.invokeLater({ runWithWriteIntent(action) }, modality)
        } else if (SwingUtilities.isEventDispatchThread()) {
            action()
        } else {
            SwingUtilities.invokeLater(action)
        }
    }
}

/**
 * Application-level composition root wiring settings, AI engine, proxy resolver,
 * and dynamic VCS bridges declared in plugin.xml / plugin-git.xml / plugin-svn.xml.
 */
@Service(Service.Level.APP)
class AiVcsAppServices @NonInjectable constructor(
    val settingsRepository: SettingsRepository,
    val sensitiveDataScanner: SensitiveDataScanner,
    val ideProxyResolver: IdeProxyResolver,
    val aiGatewayClient: AiGatewayClient,
    val diffBudgetTrimmer: DiffBudgetTrimmer,
    val splitCommitPlanner: SplitCommitPlanner,
    val commitMessageGenerator: CommitMessageGenerator,
    val conflictAiResolver: ConflictAiResolver,
    val vcsService: VcsService
) {

    constructor() : this(
        settingsRepository = resolveSettingsRepository(),
        sensitiveDataScanner = RegexSensitiveDataScanner(),
        ideProxyResolver = IdeaHttpProxyResolver()
    )

    @NonInjectable
    private constructor(
        settingsRepository: SettingsRepository,
        sensitiveDataScanner: SensitiveDataScanner,
        ideProxyResolver: IdeProxyResolver
    ) : this(
        settingsRepository = settingsRepository,
        sensitiveDataScanner = sensitiveDataScanner,
        ideProxyResolver = ideProxyResolver,
        aiGatewayClient = OpenAiCompatibleClient(ideProxyResolver = ideProxyResolver),
        diffBudgetTrimmer = DiffBudgetTrimmer()
    )

    @NonInjectable
    private constructor(
        settingsRepository: SettingsRepository,
        sensitiveDataScanner: SensitiveDataScanner,
        ideProxyResolver: IdeProxyResolver,
        aiGatewayClient: AiGatewayClient,
        diffBudgetTrimmer: DiffBudgetTrimmer
    ) : this(
        settingsRepository = settingsRepository,
        sensitiveDataScanner = sensitiveDataScanner,
        ideProxyResolver = ideProxyResolver,
        aiGatewayClient = aiGatewayClient,
        diffBudgetTrimmer = diffBudgetTrimmer,
        splitCommitPlanner = DefaultSplitCommitPlanner(aiGatewayClient, diffBudgetTrimmer),
        commitMessageGenerator = DefaultCommitMessageGenerator(aiGatewayClient, diffBudgetTrimmer),
        conflictAiResolver = DefaultConflictAiResolver(aiGatewayClient),
        vcsService = CompositeVcsService(bridgesProvider = { loadRegisteredBridges() })
    )

    companion object {
        fun getInstance(): AiVcsAppServices {
            val app = ApplicationManager.getApplication()
            return if (app != null && !app.isDisposed) {
                app.getService(AiVcsAppServices::class.java) ?: AiVcsAppServices()
            } else {
                AiVcsAppServices()
            }
        }

        private fun resolveSettingsRepository(): SettingsRepository {
            val app = ApplicationManager.getApplication()
            return if (app != null && !app.isDisposed) {
                app.getService(SettingsRepository::class.java) ?: DefaultSettingsRepository()
            } else {
                DefaultSettingsRepository()
            }
        }

        internal fun loadRegisteredBridges(): List<IdeaVcsBridge> {
            val app = ApplicationManager.getApplication()
            if (app == null || app.isDisposed) {
                return emptyList()
            }
            return runCatching {
                IDEA_VCS_BRIDGE_EP.extensionsIfPointIsRegistered.filterNotNull()
            }.getOrDefault(emptyList())
        }
    }
}
