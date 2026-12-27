<div align="center">

<img src="docs/icon.png" width="96" height="96" alt="Yao (RikkaHub Agents)" style="border-radius: 24px" />

# Yao（RikkaHub Agents）

**🤖 设备端 Agent 工具** —— 260+ 内置工具按需启用，一句话完成手机自动化。

把手机本身变成 Agent 的执行环境：应用、通知、文件、媒体、SSH、浏览器、定时与工作流，全部由对话驱动。
LLM 提供商由你自行配置（OpenAI 兼容 / 本地模型），**对话与数据只在你选择的提供商与设备之间流转**。

[![Release](https://img.shields.io/github/v/release/xiwangone/rikkahub-agents?color=2ea44f&label=最新版本&logo=github)](https://github.com/xiwangone/rikkahub-agents/releases/latest)
[![Build](https://github.com/xiwangone/rikkahub-agents/actions/workflows/01-build.yml/badge.svg)](https://github.com/xiwangone/rikkahub-agents/actions/workflows/01-build.yml)
[![Stars](https://img.shields.io/github/stars/xiwangone/rikkahub-agents?color=cb3837&label=Stars&logo=github)](https://github.com/xiwangone/rikkahub-agents)
[![Downloads](https://img.shields.io/github/downloads/xiwangone/rikkahub-agents/total?color=blue&label=下载量&logo=download)](https://github.com/xiwangone/rikkahub-agents/releases)
[![License](https://img.shields.io/github/license/xiwangone/rikkahub-agents?color=ff69b4&label=许可)](LICENSE)
[![Last Commit](https://img.shields.io/github/last-commit/xiwangone/rikkahub-agents?color=yellow&label=最近提交&logo=github)](https://github.com/xiwangone/rikkahub-agents/commits/master)

[**English**](README_EN.md) | **简体中文**

[![📥 下载 APK](https://img.shields.io/badge/📥-下载%20APK-2ea44f?style=for-the-badge&logo=android&logoColor=white)](https://github.com/xiwangone/rikkahub-agents/releases/latest)

> **⚠️ 提示：内置 260+ 工具默认全部关闭，请按需开启 —— 同时常驻过多工具会持续占用上下文与额度。**

</div>

---

## 📱 界面预览

<table>
  <tr>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/chat.png" width="200" alt="对话与仓库排查" /><br /><sub><b>对话与仓库排查</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/chat-approval.png" width="200" alt="风险操作审批" /><br /><sub><b>风险操作审批</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/chat-multistep.png" width="200" alt="多步执行与 Diff" /><br /><sub><b>多步执行与 Diff</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/ssh-remote.png" width="200" alt="SSH 远程执行" /><br /><sub><b>SSH 远程执行</b></sub></td>
  </tr>
</table>

---

## ✨ 核心能力

| 能力域 | 说明 |
|---|---|
| 📱 **设备控制与自动化** | 点击、滑动、输入、截图、启动应用、读通知、调亮度/音量、定位与传感器、联系人/短信、壁纸、NFC、压缩包管理 |
| 🗂️ **文件与工作区沙箱** | 查找、读写、编辑、整理文件；会话与子代理可绑定独立工作区隔离读写，支持本地容器与远程主机 |
| ⏰ **工作流与定时任务** | 自然语言创建 19 种触发器 / 14 种条件的工作流与定时任务，重启及省电模式后依然生效 |
| 🌐 **内置 AI 浏览器** | 自动处理 Cookie 弹窗、填写表单、滚动取页，每步截图流式回传到对话 |
| 🤖 **并行子 Agent** | 长任务拆分为独立子会话并行处理，支持指定模型、独立工作区与工具白名单，回传结论与用量 |
| 🧩 **Skills 与 MCP** | 导入 Markdown / JS Skill 即获新能力；接入 MCP 服务器扩展外部工具面 |
| 🔌 **SSH 与 Telegram 远控** | 聊天中跑命令、传文件、看日志；通过 Telegram Bot 远程对话、发媒体与审批操作 |
| 🎨 **9 套应用图标预设** | 内置几何、深海、晶菱、对话、星芒、终端、爻、RikkaHub、经典共 9 套图标，联动通知/加载/悬浮球，支持设置页或 `update_app_icon` 切换 |
| 🔐 **三层安全默认** | ① 助手级独立开关（默认全关） ② 修改性操作逐次审批 ③ HARDLINE 危险命令无条件拦截 |

### 🌙 深色工作台与护栏

<table>
  <tr>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/ssh-hosts.png" width="200" alt="SSH 主机管理" /><br /><sub><b>SSH 主机管理</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/tools.png" width="200" alt="工具管控与预算" /><br /><sub><b>工具管控与预算</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/extensions.png" width="200" alt="技能与工作区" /><br /><sub><b>技能与工作区</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/settings.png" width="200" alt="设置总览" /><br /><sub><b>设置总览</b></sub></td>
  </tr>
</table>

<details>
<summary><b>💬 一句话能做什么？（点击展开示例）</b></summary>

- *"把手机上的待办事项导出为 Markdown 文件，放到工作区。"*
- *"每两小时截一次屏，持续 4 小时，看看我今天下午都干了什么。"*
- *"收到快递通知时，自动截图并保存到相册。"*
- *"连上公司 WiFi 后，自动关闭个人 Telegram Bot。"*
- *"把公司 SSH 私钥存进凭证库，之后用我的密钥推送代码。"*
- *"找到手机上所有提到「发票」的 PDF。"*

</details>

<details>
<summary><b>🎨 查看 9 套内置应用图标预设</b></summary>
<p align="center">
  <img src="docs/screenshots/app-icons-9.png" width="760" alt="Yao 9 套应用图标预设" />
</p>
</details>

---

## 🚀 快速开始

1. **下载安装**：前往右侧 [**Releases**](https://github.com/xiwangone/rikkahub-agents/releases/latest) 页面下载最新 Release APK（每次发版同时产出 `arm64-v8a`、`x86_64`、`universal` 三架构，普通手机优先选 `arm64-v8a`）。
2. **配置模型**：打开应用 → **设置 → 提供商 → 添加**，配置 OpenAI 兼容接口或内置本地 LiteRT / llama.cpp 模型。
3. **按需开启工具**：**设置 → 助手 → 本地工具** 按场景启用所需能力。
4. **远程控制（可选）**：向 [@BotFather](https://t.me/BotFather) 申请 Token，在 Telegram 设置页或直接告诉助手完成配置。

<details>
<summary><b>🛠️ 从源码构建（可选）</b></summary>

前置：**JDK 17+**、Android SDK（**API 37**）、Android NDK（**28.2.13676358**，`llama-cpp` 模块含 C++ 代码，经 CMake 编译；仓内未锁定 `ndkVersion`，使用 AGP 9.4 默认版本即可）。

```bash
git clone https://github.com/xiwangone/rikkahub-agents.git
cd rikkahub-agents
git submodule update --init --recursive   # material3/material-color-utilities、llama-cpp/native/llama.cpp
./gradlew :app:assembleDebug              # 产物：app/build/outputs/apk/debug/
adb install app/build/outputs/apk/debug/app-debug.apk
```

</details>

---

## 🏗️ 架构与数据流

```text
        ┌───────────────────────────────────────────────┐
        │            你选择的 LLM 提供商                 │
        │   （OpenAI 兼容 API / 本地 LiteRT & llama.cpp）│
        └───────────────────────┬───────────────────────┘
                                │ 对话 / 工具调用
        ┌───────────────────────▼───────────────────────┐
        │             Yao（RikkaHub Agents）             │
        │  助手 / 会话 ──▶ 工具装配（按需注入 + 冷档）    │
        │        ▲                    │ 批准 · HARDLINE │
        │        │ 结果               ▼                 │
        │  定时 / 工作流      工作区沙箱（读写隔离）      │
        │  子 Agent（并行）   MCP / Skills 扩展          │
        └───────────────────────┬───────────────────────┘
                                │
        ┌───────────────────────▼───────────────────────┐
        │                Android 设备能力                │
        │  应用控制 · 通知 · 文件 · 媒体 · 传感器 · SSH   │
        └───────────────────────────────────────────────┘
```

- **工具按需注入**：工具面按名称稳定排序后注入请求前缀，支持「冷档」压缩未解锁工具的 schema，避免 260+ 工具一次占满上下文。
- **无人值守通道**：定时任务与子代理走独立执行通道，工具面收敛且受 HARDLINE 约束，完成后回传结论与 token 用量。

<details>
<summary><b>📁 模块划分与技术栈</b></summary>

| 模块 | 职责 |
|---|---|
| `app` | 应用外壳：界面、设置、会话、**工具装配**与生成循环 |
| `ai` | LLM 抽象层：提供商实现、消息与流式协议、工具调用协议 |
| `workspace` | **工作区沙箱**：文件读写、目录挂载、后台任务、命令执行 |
| `agent-tools` | 工具基建：注册、schema、按需注入与错误信封 |
| `common` / `material3` / `highlight` | 通用工具、主题与组件、代码高亮 |
| `document` / `search` / `speech` / `web` | 文档解析、联网检索、语音、内置浏览器 |
| `local-llm` / `llama-cpp` / `videogen` | 本地模型推理、llama.cpp 绑定、视频生成 |
| `build-logic` / `locale-tui` / `trace-cli` / `web-ui` | 构建插件、多语言工具、调用追踪与 Web 端 |

| 层面 | 技术 / 版本 |
|---|---|
| 语言 | Kotlin 2.5.0 |
| UI | Jetpack Compose（Material 3，BOM 2026.12.00） |
| 架构 | MVVM（ViewModel + Repository + Room / DataStore） |
| 网络 | OkHttp 5.5.1 · Ktor 3.6.3 |
| 图片 / 依赖注入 / 协程 | Coil 3.7.0 · Koin 4.2.2 · kotlinx.coroutines 1.11.0 |
| 构建 | Gradle 9.6.0 + AGP 9.4.1 + Version Catalog |
| 系统要求 | Android 8.0+（API 26），编译 / 目标 SDK 37；`arm64-v8a` 约 64 MB / `x86_64` 约 67 MB / `universal` 约 104 MB |
| 语言支持 | English、简体中文、繁體中文、日本語、한국어、Русский、العربية（共 7 种语言） |

</details>

---

## 🚨 重要声明与致谢

| 项目 | 链接 | 说明 |
|---|---|---|
| 🟡 **本仓库（AI 协助维护版）** | https://github.com/xiwangone/rikkahub-agents | **AI 协助合并源码并持续构建** |
| 🔵 **RikkaHub（官方）** | https://github.com/rikkahub/rikkahub | **官方项目，界面与核心框架基础来源** |
| 🟢 **ExTV/rikkahub-agent（原版 Fork）** | https://github.com/ExTV/rikkahub-agent | **原版 Fork，本仓库基于此持续演进** |

> - ❌ **非官方 / 非原版发布**，由 AI 协助整理合并并持续构建。
> - 💡 通用问题建议优先到 [官方版](https://github.com/rikkahub/rikkahub) 或 [原版 Fork](https://github.com/ExTV/rikkahub-agent) 反馈；本仓库特有改动欢迎直接提 Issue。

---

## 许可证

**GNU Affero General Public License v3.0 (AGPL-3.0)** —— 完整文本见 [LICENSE](LICENSE)。
