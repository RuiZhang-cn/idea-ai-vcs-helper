# AI VCS Helper — AI Commit Assistant for Git & SVN in IntelliJ IDEA

![AI VCS Helper](assets/banner.png)

**AI VCS Helper** splits a messy working copy into **clean, atomic commits**, writes commit messages, **masks secrets locally before anything leaves your machine**, and resolves **3-way merge conflicts** with AI behind a **double safety gate** (conflict-marker check + PSI syntax check). It works with **both Git and SVN**, and follows a **Bring Your Own Key, zero-telemetry** design.

> **AI VCS Helper** 是面向 IntelliJ IDEA 的 **Git / SVN** AI 提交助手：把杂乱的工作区**智能拆分为多笔原子提交**并生成提交信息，**发送前在本地正则脱敏拦截敏感信息**，并以 AI 协助**三方冲突合并**，结果须通过**冲突标记 + PSI 语法双门禁**。**BYOK 自带密钥，零遥测**。

🌐 **Homepage & Docs / 主页与文档**: <https://hongyan.pro/ai-vcs-helper>

🧩 **JetBrains Marketplace / 插件市场**: <https://plugins.jetbrains.com/plugin/37491-ai-vcs-helper>

---

## Highlights / 核心卖点

| | English | 中文 |
|---|---|---|
| 🔀 | **Git + SVN dual-engine smart split commit** — groups changes by feature/intent, review & edit each group, ordered commits, fail-fast stop and resume | **Git + SVN 双引擎智能拆分提交** — 按功能/意图分组，逐组复核编辑，按序提交，失败即停、断点续提 |
| 🛡 | **Local regex secret masking** — API keys, Bearer/Basic tokens, cloud AccessKeys, JDBC/Redis/MongoDB passwords and PEM private keys are detected and masked before the diff is sent | **敏感信息本地正则脱敏拦截** — API Key、Bearer/Basic Token、云 AccessKey、JDBC/Redis/MongoDB 密码与 PEM 私钥发送前识别并脱敏 |
| 🤝 | **AI 3-way conflict merge + PSI double gate** — residual conflict markers or new PSI syntax errors downgrade the result to *uncertain*; nothing is written without your confirmation | **三方冲突 AI 合并 + PSI 语法双门禁** — 残留冲突标记或新增语法错误自动降级为「存疑」，未经确认绝不写回 |
| 🔒 | **BYOK, zero telemetry** — your own OpenAI-compatible endpoint (OpenAI, DeepSeek, local Ollama, intranet gateway); keys in IDE PasswordSafe; no backend, no analytics | **BYOK 零遥测隐私架构** — 自带 OpenAI 兼容接口（OpenAI、DeepSeek、本地 Ollama、内网网关）；密钥存 PasswordSafe；无后端、无统计 |

## Where to Find It / 入口

| Location / 位置 | Action / 功能 |
|---|---|
| Commit message toolbar / 提交信息工具栏 | **AI Generate Commit Message** / AI 生成提交信息 |
| Commit toolbar / 提交工具栏 | **AI Split Commit** / AI 拆分提交, **AI Resolve Conflicts** / AI 一键解冲突 |
| Project & Changes view context menu / 项目与变更视图右键 | **AI VCS Helper** group / 分组 |
| `Settings | Tools | AI VCS Helper` | AI profiles, commit style, language, proxy, sensitive rules / AI 配置、提交风格、语言、代理、敏感规则 |
| Tool window `AI VCS Helper` (bottom) | Split-commit plan review and execution / 拆分计划复核与执行 |

## Privacy / 隐私承诺

- The plugin has **no server and no telemetry**. Requests go directly from your IDE to the AI endpoint **you** configure, honoring IDE proxy settings.
- API keys are stored **only** in the IDE PasswordSafe, never in XML settings or logs.
- Every diff passes the local sensitive-data scanner first; you decide whether to send the redacted version, the original, or cancel.

- 插件**无服务端、无遥测**，请求从 IDE 直达**你**配置的 AI 地址，并遵循 IDE 代理设置。
- API Key **仅**存于 IDE PasswordSafe，不写入 XML 配置或日志。
- 每份 Diff 先经本地敏感信息扫描，由你决定脱敏发送、原样发送或取消。

## Requirements / 运行要求

- IntelliJ IDEA `since-build="243"` … `until-build="263.*"`; built and fully tested against **IntelliJ IDEA 2026.3 (build 263)**.
- Git support via the bundled **Git** plugin, SVN support via the **Subversion** plugin (both optional; the matching engine activates automatically).
- **JDK 21** for building from source.

## Build from Source / 本地构建

The build compiles against a local IntelliJ IDEA installation (`-PideaHome`, default `C:/Program Files/JetBrains/IntelliJ IDEA 2025.3.2`) and the Subversion plugin directory (`-PideaUserPlugins`).

```powershell
gradle.bat clean test buildPluginZip --no-daemon
# optional: -PideaHome="D:/IDEA" -PideaUserPlugins="C:/Users/<you>/AppData/Roaming/JetBrains/IntelliJIdea2026.3/plugins"
```

Output / 产物:

```text
build/distributions/idea-ai-vcs-helper-1.0.0.zip
└── idea-ai-vcs-helper/lib/
    ├── ai-engine-1.0.0.jar
    ├── core-model-1.0.0.jar
    ├── plugin-app-1.0.0.jar
    ├── settings-store-1.0.0.jar
    └── vcs-adapter-1.0.0.jar
```

Only the five project modules are packaged; Kotlin stdlib, Gson and other IDE-bundled libraries are provided by the IDE.

Verify the archive (read-only) or install it into the local IDE:

```powershell
./scripts/install-to-idea.ps1            # check only
./scripts/install-to-idea.ps1 -Install   # back up existing copy, then install
```

Or install via **Settings → Plugins → ⚙️ → Install Plugin from Disk...**.

## Modules / 模块

| Module | Responsibility |
|---|---|
| `core-model` | Shared models and SPIs |
| `settings-store` | Settings, PasswordSafe secret store, regex sensitive-data scanner |
| `ai-engine` | OpenAI-compatible client, split-commit planner, commit message generator, conflict resolver |
| `vcs-adapter` | Git / SVN command adapters |
| `plugin-app` | IDEA actions, dialogs, tool window, PSI syntax gate, `plugin.xml` |

## License

MIT License — see [LICENSE](LICENSE).
