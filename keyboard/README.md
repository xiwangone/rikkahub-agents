# Yao Keyboard 配套键盘

配套输入法 APK，与主 App 同仓、同发行版附带发布。键盘本体是
[FlorisBoard](https://github.com/florisboard/florisboard)（Apache-2.0），
本目录只保存补丁集、构建脚本与说明，键盘源码（约 125 MB）不进本仓：
构建时 clone 钉版提交、按序打补丁、签名出包。

## 身份

| 项 | 值 |
|---|---|
| 包名 | `wo.yao.keyboard`（debug/beta/release 一致，benchmark 除外） |
| 应用名 | Yao Keyboard |
| 权限名 | `wo.yao.keyboard.permission.AGENT_KEYBOARD_API` |
| Bind action | `wo.yao.keyboard.api.action.BIND` |
| AIDL 包 | `dev.patrickgold.florisboard.api`（保持不变，接口描述符稳定） |
| 图标 | Yao prism 预设 drawable 派生（`ic_launcher_yao_prism_*`） |
| FlorisBoard 钉版 | `859b00ce3c904d5a28690bb7e9da6f2f666ece96` |

## 兼容表（包名探测 ≠ 都能用）

主 App 侧可以探测多个包名，但**只有同签名的配套版能真正绑定**；
另外两款键盘没有本配套版的 API 面，只能明示不兼容，不能误导为三款都可用。

| 键盘 | 包名 | 权限名 / Bind action | 能否被主 App 驱动 |
|---|---|---|---|
| Yao Keyboard（本配套版） | `wo.yao.keyboard` | `wo.yao.keyboard.permission.AGENT_KEYBOARD_API` / `wo.yao.keyboard.api.action.BIND` | 能（同签名 + 白名单） |
| FlorisBoard 官方版 | `dev.patrickgold.florisboard`（debug `.debug`、beta `.beta` 后缀） | 无（钉版清单里没有该权限与 action，已核实） | 不能：没有 agent API 服务 |
| ExTV agent-keyboard | `dev.patrickgold.florisboard`（与官方版同包名，不能共存安装；debug/beta 同样带后缀） | `dev.patrickgold.florisboard.permission.AGENT_KEYBOARD_API` / `dev.patrickgold.florisboard.api.action.BIND` | 不能：签名不同且权限/action 不同，signature 权限拿不到 |

反过来，**本配套键盘**接受哪些 App 调用，见下节白名单。注意白名单只是
授权门：调用方仍须以本配套版的包名与 bind action 发起绑定，旧客户端
写死的旧包名/action 不会被自动转发。

## 调用方白名单（键盘侧）

服务本身**不设** `android:permission` signature 门——signature 权限只会
发给与键盘同签名的 App，会把另外两款配套 App 挡在门外。准入改在
`connect()` 内校验调用方签名证书 SHA-256 指纹
（`CallerWhitelist.kt`，补丁 0004）：

| 调用方 | 包名 | 指纹 | 状态 |
|---|---|---|---|
| Yao（本仓主 App） | `excp.rikkahub.agents` | 同签名直通，无需填指纹 | 可用 |
| RikkaHub 官方版（GitHub/官网渠道） | `me.rerere.rikkahub` | `2ab3ecd515c24a19eb6c317dd99c0b94ac15f5822228ab9cf520a8ab444ea3f1` | 可用（来源见下） |
| RikkaHub 官方版（Google Play 渠道） | `me.rerere.rikkahub` | `de897c7531358225151976d2d36d865d5d002d96a1199da11ced9665df2a7687` | 可用（来源见下，待 Play 真机样本复核） |
| ExTV rikkahub-agent | `excp.rikkahub` | `ddc45ef75e32854bdc3577452c91f06a5b447cbd707ef3f15974648958ee4be5` | 可用（来源见下） |

- ExTV 指纹来源：agent-keyboard 仓 co-signing 提交 `9905cbca` 的提交说明
  记录其主 App 与键盘共用该证书；已用发行 APK 实读复核——ExTV
  rikkahub-agent 最新发行版 `v2.5.1-agent.1`（2026-09-24）的
  `rikkahub-agent-v2.5.1-agent.1-arm64-release.apk`（55,536,802 字节，
  sha256 `96745381cb9bd09559515ad207c657f8a43f693f4b5a5fce9d044b9616c87a28`，
  包名 `excp.rikkahub`、versionName 2.5.1）经
  `apksigner verify --print-certs` 读出证书 SHA-256 与上表逐字一致。
  轮换时用当前 release APK 同法复核。
- RikkaHub 两渠道证书不同（Play App Signing 与 GitHub 渠道不是同一张
  证书），白名单同包名两条、任一匹配即放行。GitHub 渠道指纹由官方
  GitHub Releases 的 3.4.1 与 3.3.1 两个 APK 用
  `apksigner verify --print-certs` 读出、两版一致；Play 渠道指纹由
  3.4.1 的 Play split 包 base APK 同法读出（样本经第三方镜像取得，
  包内含 Play 许可与安装来源组件，其 SHA-1 与镜像页标注一致），
  有 Play 真机安装样本时应再复核一遍。
- 保护强度不降的理由：bind 本身不发任何能力，所有方法都要求
  `connect()` 发放的会话 token；token 只发给指纹校验通过的调用方
  （包名与指纹双匹配，或同签名）。校验用系统 PackageManager 返回的
  签名证书，调用方无法伪造。拒绝时返回 null 并记录原因（状态页可见、
  `getLastError()` 可查），不静默。原有 token、限速、密码字段拒绝
  三层保持不变。token 与连接方 uid 绑定（补丁 0007）：每次调用比对
  `Binder.getCallingUid()`，别的 App 拿泄漏的 token 重放会被拒；同 uid
  新 connect 撤销其旧 token，只留最新一次握手可用。

## AI 友好（键盘侧）

- **错误原因码**：布尔/null 返回保持兼容；失败后调用
  `getLastError()`（免 token，拒绝的调用方也能查）得到
  `CODE|retryable=0|detail|at=<epoch-ms>`。原因码稳定、按码分支：
  `WHITELIST_REJECTED`、`INVALID_TOKEN`（重连换 token）、
  `SENSITIVE_FIELD`（密码/敏感字段拒绝，不可重试；输入、删除、清空、
  读取、任意 keycode 的 pressKey、光标移动与选区都整键拒绝，不只拦
  退格/回车）、
  `RATE_LIMITED`（`retryable=1`，等待后重试）、`NO_EDITOR`
  （无焦点字段/键盘未选中）、`INVALID_ARGUMENT`、`OPERATION_FAILED`、
  `SETTINGS_INVALID`（设置文档非法，未写入）、
  `SETTINGS_VERSION_UNSUPPORTED`（设置文档版本不支持，未写入）。
  不包含任何字段文本。
- **发现**：`getApiInfo()` 返回 `apiVersion=<n>|package=<pkg>|action=<bind action>`；
  `getApiVersion()` 返回协议版本（当前 2；旧 v1 客户端的兼容由主 App
  侧版本门处理，AIDL 方法只追加不改序，transaction code 不变）。
  主 App 侧 AIDL 与键盘侧逐字同序（`getLastError`/`getApiInfo` 在
  `selectRange` 之后、三个 v2 方法之前）；握手读到 v2 时主 App 先调
  `getApiInfo()` 核对自述版本/包名/action 与绑定目标一致才 connect，
  核对不过拒绝握手、不调用 v2 方法，防方法表错位时调用落到别的
  方法上假成功。v1 旧键盘不调 `getApiInfo()`，基础工具保持可用。
- **设置导出/导入与主题（API v2，补丁 0006）**：
  `exportSettings(token)` 返回版本化 JSON（`format=yao-keyboard-settings`、
  `version=1`，非空且不超过 512000 字符；超限时省略最大条目并在
  `omitted` 里点名，不截断 JSON）。导出的是白名单内的用户设置
  （125 项），不含开发开关、安装/版本记账、表情使用历史、设备窗口
  几何、启动器图标状态与剪贴板内容。`importSettings(token, json)`
  接受导出原文：整份文档先校验（格式、版本、键名、类型、枚举值、
  自定义值）再写入，非法 JSON/版本不符/未知键返回 false、什么都不
  写、原因码记 `getLastError()`；写入中途失败尽力回滚旧值。
  `setThemeMode(token, mode)`：0 跟随系统、1 浅色、2 深色，持久化
  并经既有主题偏好流同时切换键盘昼/夜主题与设置页主题。
  三个方法都要求 token，且**键盘未设为当前输入法时也可 bind 调用**
  （API 服务独立于 IME 服务绑定，冷启动时等偏好加载完再执行），
  备份导出与主题下发不依赖键盘被选中。
- **连接测试页**：桌面入口「Agent connection / 智能体连接」显示配套
  App 绑定状态、API 版本、键盘是否选中、最近调用（方法与时间）、
  最近错误码、最近拒绝原因。文案七语言（英/简/繁/日/韩/俄/阿）。
- **繁体中文**：键盘本体只有简体资源；构建时
  `scripts/gen-zh-hant.py` 由简体生成 `values-b+zh+Hant` 全量资源
  （OpenCC s2twp 口径，内嵌词表可离线复现）。
- **韩/阿/日补译**：钉版三语只有部分覆盖（以 `values/strings.xml`
  的 1032 条 string+plurals 计：韩 543、阿 851、日 958）。构建时
  `scripts/gen-locale-fill.py` 用内嵌译表补齐缺失条目（韩 489、阿
  181、日 74）到 1032/1032 键覆盖；钉版已译条目不覆盖。脚本先全量
  校验（键存在、占位符与英文逐条一致）再写入，对不上直接报错退出，
  可离线复现。

## 补丁集（按序应用）

| 补丁 | 内容 | 来源 |
|---|---|---|
| `0001-agent-keyboard-api.patch` | AIDL API 服务端（connect/输入/读取/光标、token、限速、密码字段拒绝） | ExTV agent-keyboard 提交 `0905d138` 提炼，权限名/action 改为本配套版命名 |
| `0002-identity-icon-signing.patch` | 包名、应用名、图标、local.properties 签名读取 | ExTV 提交 `9905cbca` 签名部分提炼 + 本仓身份 |
| `0003-connection-status-screen.patch` | 连接测试页 + 七语言文案 | 本仓新增 |
| `0004-caller-certificate-whitelist.patch` | 调用方证书指纹白名单，服务去掉 signature 门 | 本仓新增 |
| `0005-error-codes.patch` | 错误原因码、`getLastError`/`getApiInfo` | 本仓新增 |
| `0006-settings-theme-api.patch` | 设置导出/导入、主题模式（API v2，AIDL 末尾追加） | 本仓新增 |
| `0007-sensitive-field-and-token-uid.patch` | pressKey/光标/选区敏感字段整键拒绝；会话 token 绑调用方 uid、同 uid 新连接撤销旧 token | 本仓新增 |
| `0008-launcher-entry-settings.patch` | 桌面图标只进键盘设置页（摘掉连接状态页的 LAUNCHER 入口）；状态页加「打开键盘设置」按钮，改从主 App 键盘区进入 | 本仓新增 |
| `0009-connection-status-visibility.patch` | 连接状态页正文可见性：按昼夜模式显式配背景与文字色并加间距，修白底白字 | 本仓新增 |
| `0010-main-thread-call-timeout.patch` | API 主线程调用有界等待：超时区分执行前（可取消）与执行后（结果未知），以 RemoteException 返回调用方 | 本仓新增 |
| `0011-spell-checker-status.patch` | 区分系统关闭、未选择和服务不可用，提供系统设置入口；仅在选中本键盘的拼写检查服务时启用语言设置 | 本仓新增 |
| `0012-brand-theme.patch` | 品牌/UI 同步：app_name 全语言 Yao Keyboard、六套主题晶菱换肤、accent 靛蓝、图标晶菱 | 本仓新增 |
| `0013-number-row-seed.patch` | 中文系统语言的数字行一次性播种（海外零影响） | 本仓新增 |
| `0014-pinyin-import.patch` | 拼音 TSV 词库导入 + 全拼/T9 查词引擎骨架（未接九宫格布局与候选栏） | 本仓新增 |
| `0015-pinyin-t9-layout.patch` | zh-CN-t9 九宫格布局与候选栏、zh-CN-pinyin 全拼子类型；词库复用 user-pack.tsv，候选数 8→30 | 本仓新增 |
| `0016-keyboard-identity-links.patch` | 修正源码、更新记录、反馈和崩溃报告的链接，提供离线隐私说明，向导滚动换行 | 本仓新增 |

## 入口与共存

- 设置向导和「关于」均可离线查看键盘的隐私说明（英、简中、繁中、日、韩、俄、阿），
  了解配套应用对当前输入框的访问、剪贴板历史、系统备份和崩溃日志。
- 发行版的源码链接指向对应标签下的 `keyboard/`，更新记录指向该版本的
  Release。调试版分别打开 `master` 下的 `keyboard/` 和发行列表。
  日志中的 `FlorisBoard base` 是构建所用的钉版提交。

- 桌面图标（`SettingsLauncherAlias` → `FlorisAppActivity`）是唯一
  LAUNCHER 入口，点开就是键盘设置页。连接状态页
  （`ApiStatusActivity`）保留但不占桌面图标：从主 App 助手本地工具
  的键盘区「打开连接状态页」进入，页内有「打开键盘设置」按钮跳回
  设置页。
- 系统同一时间只有一个默认输入法：配套键盘与主用输入法轮流使用，
  不是同时生效。长按空格或点地球键快速切换；智能体操作时切到
  Yao 键盘，用完切回主用输入法。主 App 键盘区常驻「切换输入法」
  按钮（就绪时显示，未就绪时引导按钮本身就是切换入口）与共存说明。
- 前台/后台使用模式（主 App 键盘区 Switch，默认后台）：
  - 后台模式：键盘只启用、不设为默认输入法，主用输入法继续打字，
    后台调用不抢前台。连接握手、状态、设置导出/导入、主题下发
    可用；文本输入类（typeText、pressKey、deleteChars、clearField、
    getCurrentText、getSelectedText、getEditorInfo、光标/选区）依赖
    当前输入连接，非当前输入法时明确报 `NO_EDITOR` /
    `keyboard_not_active` 不可用，不静默、不假成功。
  - 前台模式：键盘设为默认输入法，正常打字且智能体可直接输入。
  - 系统不允许应用代设默认输入法，切换模式时弹出系统切换面板由
    用户选定；状态行按模式明示（后台已启用报「后台模式」就绪，
    不催设为默认）。
- 中文九宫格：FlorisBoard 本体没有拼音九宫格的原生音码算法；
  完整中文扩展包带 T9 笔画输入，但该包是 GPL 独立许可、未随本
  配套版内置。拼音九宫格暂不支持，不另写音码引擎；需要时
  用全键盘拼音，或切回主用输入法打字、智能体操作时再切回来。

## 构建

本地：

```bash
keyboard/scripts/build-keyboard.sh debug    # 无签名凭据用 debug key
KEYBOARD_VERSION_NAME=3.0.13 keyboard/scripts/build-keyboard.sh release
# release 需要下方四个签名环境变量，且必须给 KEYBOARD_VERSION_NAME
# （发行版 tag）：APK 的 versionName 与 tag 完全一致，主 App 按
# 已装 versionName 与 tag 比较才不会恒报有新版。debug 默认
# versionName 基底 0.0.0，带 -debug+<hash> 后缀，可辨识且可解析。
# 缺 tag 的 release 构建明确报错，不产出报钉版版本号的包。
```

CI：`.github/workflows/04-keyboard.yml`，`keyboard/**` 变更自动跑
debug 构建；手动 dispatch 选 release 必须填 `release_tag`（同时作为键盘 versionName），并把
`Yao-Keyboard-<tag>-release.apk` 上传到同名 Release，与主 App 同一
发行版附带（先用 02-release.yml 发主 App，再附带键盘）。

### 签名 secrets（复用现有，无需新增）

与 `.github/workflows/02-release.yml` 同一组 repository secrets，
值由维护者自己填写，构建脚本只引用名字、不打印值：

| Secret | 用途 |
|---|---|
| `KEYSTORE_BASE64` | keystore 文件 base64 |
| `KEYSTORE_PASSWORD` | keystore 密码 |
| `KEY_ALIAS` | 密钥别名 |
| `KEY_PASSWORD` | 密钥密码 |

release 模式缺任何一个都会明确报错退出，不产出未签名或 debug 签名的
release 包。键盘与主 App 必须同签名，白名单的同签名直通才成立。

## 维护方式

1. 升级 FlorisBoard：改 `scripts/build-keyboard.sh` 的
   `FLORISBOARD_PIN` 到新提交，逐个 `git apply` 补丁集解决冲突，
   重新导出补丁；同时用 OpenCC s2twp 从新简体资源重生成
   `gen-zh-hant.py` 内嵌词表。
2. 改 API：直接改补丁对应文件后重新导出，保持 AIDL 方法只追加不改序
   （transaction code 兼容），版本变化时递增 `API_VERSION`。
3. 白名单轮换：见上节，改 `CallerWhitelist.kt` 并在条目旁注明指纹来源。

## 来源与许可

- FlorisBoard：Apache-2.0，版权归 FlorisBoard Contributors，许可全文
  见构建 clone 内的 `LICENSE`；本目录补丁保留原文件头版权与许可声明。
- agent API 服务端与签名读取方式源自 ExTV/agent-keyboard
  （FlorisBoard 的 Apache-2.0 派生仓），提交 `0905d138`、`9905cbca`，
  在此致谢。
- 图标 drawable 源自本仓 Yao prism 预设。
