# stale-tests

Unit tests quarantined on 2026-09-10 because the test source set did NOT compile
(722 errors), which blocked `:app:testDebugUnitTest` entirely. They came from an
abandoned upstream merge (2.4.10 / 2.5.0, i.e. the ExTV/rikkahub-agent fork) and
referenced feature code the local tree did not have.

Nothing here is compiled or executed. When a feature is ported, move its test back
with `git mv` into `app/src/test/java/...`, make it compile against the real local
API, and keep `:app:compileDebugUnitTestKotlin` green.

## 已回收（2026-11-13，fix/stale-tests 分支）

| 测试 | 处理 |
|---|---|
| WorkspaceTreeTest | 原样回收（tree()/maxListEntries 已在） |
| DoctorReportTest | DoctorReport.format 需要 Context，改走 Robolectric |
| CronJobSchedulerTest / CronJobWorkerHistoryRetentionTest / CronJobWorkerRunLlmTimeoutTest / ScheduleJobToolValidationTest | 移植 terminalJobUpdate、historyRetentionFor/MAX_HISTORY_RETENTION、finishRunLlm；max_runs 上限 1000 |
| TermuxDefaultsTest / TermuxRuntimeWiringTest | 移植 clampMaxToolSteps 与校验通过状态持久化 |
| AudioFocusHolderTest | 移植 AudioFocusHolder |
| ConversationRepositoryChatModelIdTest | 移植 encode/decodeChatModelId |
| SkillWebviewCardMetaTest / SkillWebviewCardIframeTest | 移植 hasSkillWebviewMeta、shouldWrapInIframe、buildIframeWrapperHtml（以 data: URL 打开） |
| BrowserTypeScriptTest / HistoryNavResolutionTest | 移植 buildTypeScript、resolveHistoryNav |
| SettingLocalLlmCapabilitiesTest | 移植 deriveLocalModelCapabilities、enableAfterFirstDownload、registerInstalledModel |
| WorkspaceToolsTest | 按本地 pathOutsideWritableRoots + WorkspaceLayout 改写 |
| PreferenceStoreMigrationHelpersTest | 只缺 JsonNull 导入 |
| WorkspaceDetailVMTest 的导出计划用例 | 拆到 WorkspaceFolderExportPlanTest（planWorkspaceFolderExport 本地已有） |

## 仍留在这里的（2026-12-23 复核）

| 测试 | 原因 |
|---|---|
| data/datastore/PreferencesStoreTest.kt（剩 4 例） | 依赖 AutoCompactionThresholdMode / getContextCompactionTargetTokens 等自动压缩阈值体系，本地仍无此符号。本地已有 autoCompressMode，照搬会造成两套并存的自动压缩配置，需要先做设计取舍。其余 2 例（subAgents 缺键解码、reasoningLevel max 解码）已回收到 SettingsDecodeTest。 |
| service/ChatServiceTest.kt（剩 12 例） | 2 例依赖 AutoCompactionThresholdMode（同上）；findToolCallPart / replaceToolCallPart / isStalledTurn 本地仍不存在。其余 6 例已回收：backgroundTextGenerationParams 适配现签名（多 conversationId）进 BackgroundGenerationParamsTest，外部搜索策略 5 例适配现签名（Boolean 入参）进 SearchToolPolicyTest。 |
| ui/pages/extensions/workspace/WorkspaceDetailVMTest.kt（4 例） | 只剩 flattenWorkspaceTree 用例；本地文件页仍没有可展开的树形视图、本地无此符号，等该 UI 落地后再回收。 |

browser/BrowserAiActionTest.kt 已于 2026-12-23 回收：本地 trail 是字符串列表
（appendAction / recentActionsFlow，上限 20），与隔离版的 begin/complete 结构化
模型不同形，按现 API 改写为 BrowserAiActionTrailTest（最新在前、空白忽略、上限
淘汰），隔离文件已删除。

## 备注

* ImportedDatabaseReconcilerTest 中真正开库的 3 个用例依赖 Robolectric native SQLite，
  该运行时没有 Linux aarch64 构建，在 arm64 Linux 上会被 `assumeFalse` 跳过；CI（x86_64）照常执行。
