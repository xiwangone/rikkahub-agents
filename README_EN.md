<div align="center">

<img src="docs/icon.png" width="96" height="96" alt="Yao (RikkaHub Agents)" style="border-radius: 24px" />

# Yao (RikkaHub Agents)

**🤖 On-device Agent tool** — 260+ built-in tools enabled on demand. Automate your phone in one sentence.

Turn your Android phone into an Agent runtime: apps, notifications, files, media, SSH, browser, schedules, and workflows — all driven by chat.
Bring your own LLM provider (OpenAI-compatible or on-device): **conversations and data only travel between your chosen provider and your device**.

[![Release](https://img.shields.io/github/v/release/xiwangone/rikkahub-agents?color=2ea44f&label=Latest%20Release&logo=github)](https://github.com/xiwangone/rikkahub-agents/releases/latest)
[![Build](https://github.com/xiwangone/rikkahub-agents/actions/workflows/01-build.yml/badge.svg)](https://github.com/xiwangone/rikkahub-agents/actions/workflows/01-build.yml)
[![Stars](https://img.shields.io/github/stars/xiwangone/rikkahub-agents?color=cb3837&label=Stars&logo=github)](https://github.com/xiwangone/rikkahub-agents)
[![Downloads](https://img.shields.io/github/downloads/xiwangone/rikkahub-agents/total?color=blue&label=Downloads&logo=download)](https://github.com/xiwangone/rikkahub-agents/releases)
[![License](https://img.shields.io/github/license/xiwangone/rikkahub-agents?color=ff69b4&label=License)](LICENSE)
[![Last Commit](https://img.shields.io/github/last-commit/xiwangone/rikkahub-agents?color=yellow&label=Last%20Commit&logo=github)](https://github.com/xiwangone/rikkahub-agents/commits/master)

[**简体中文**](README.md) | **English**

[![📥 Download APK](https://img.shields.io/badge/📥-Download%20APK-2ea44f?style=for-the-badge&logo=android&logoColor=white)](https://github.com/xiwangone/rikkahub-agents/releases/latest)

> **⚠️ Note: All 260+ built-in tools default to OFF — enable only what you need to avoid consuming extra context and quota.**

</div>

---

## 📱 Screenshots

<table>
  <tr>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/chat.png" width="200" alt="Chat & Repo Audit" /><br /><sub><b>Chat & Repo Audit</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/chat-approval.png" width="200" alt="Approval Flow" /><br /><sub><b>Approval Flow</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/chat-multistep.png" width="200" alt="Multi-Step & Diff" /><br /><sub><b>Multi-Step & Diff</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/ssh-remote.png" width="200" alt="SSH Remote Exec" /><br /><sub><b>SSH Remote Exec</b></sub></td>
  </tr>
</table>

---

## ✨ Key Capabilities

| Area | Highlights |
|---|---|
| 📱 **On-Device Execution** | Tap, swipe, type, screenshot, launch apps, read notifications, brightness/volume, sensors, contacts/SMS, wallpaper, NFC, ZIP archives |
| 🗂️ **Files & Workspace Sandbox** | Search, read, edit, and organize files; bind isolated workspaces per conversation or sub-agent (local container or remote host) |
| ⏰ **Workflows & Scheduled Jobs** | Natural-language rules with 19 triggers and 14 conditions; schedules survive reboots and battery saver |
| 🌐 **AI-Driven In-App Browser** | Dismisses cookie banners, fills forms, scrolls and reads pages while streaming step screenshots to chat |
| 🤖 **Parallel Sub-Agents** | Split long tasks into isolated parallel runs with custom model, workspace, and tool allow-list; reports results and token usage back |
| 🧩 **Skills & MCP** | Drop in Markdown / JS skills for instant abilities; connect MCP servers to expand the tool surface |
| 🔌 **SSH & Telegram Remote** | Run commands, transfer files, and tail logs in chat; chat and approve actions remotely via Telegram Bot |
| 🎨 **9 App Icon Presets** | Geometric (default), Deep Sea, Crystal, Chat, Star, Terminal, Yao, RikkaHub, and Classic — synced across notifications, loading states, and floating bubble; switchable in Settings or via `update_app_icon` |
| 🔐 **Three-Layer Security** | ① Per-assistant toggles (all OFF by default) ② Per-call approval for mutating actions ③ HARDLINE unconditional block on dangerous commands |

### 🌙 Dark Workbench & Guardrails

<table>
  <tr>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/ssh-hosts.png" width="200" alt="SSH Hosts" /><br /><sub><b>SSH Hosts</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/tools.png" width="200" alt="Tools & Budgets" /><br /><sub><b>Tools & Budgets</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/extensions.png" width="200" alt="Skills & Workspaces" /><br /><sub><b>Skills & Workspaces</b></sub></td>
    <td align="center" valign="top" width="25%"><img src="docs/screenshots/settings.png" width="200" alt="Settings Overview" /><br /><sub><b>Settings Overview</b></sub></td>
  </tr>
</table>

<details>
<summary><b>💬 One-Sentence Examples (click to expand)</b></summary>

- *"Export my phone's to-do list as a Markdown file into the workspace."*
- *"Take a screenshot every 2 hours for 4 hours — let's see what I did this afternoon."*
- *"When I get a delivery notification, auto-screenshot and save to gallery."*
- *"When I connect to my work WiFi, disable the personal Telegram Bot."*
- *"Store our company SSH key in the vault, then push code with my key."*
- *"Find all PDFs on my phone that mention 'invoice'."*

</details>

<details>
<summary><b>🎨 Preview All 9 Built-In App Icon Presets</b></summary>
<p align="center">
  <img src="docs/screenshots/app-icons-9.png" width="760" alt="Yao 9 App Icon Presets" />
</p>
</details>

---

## 🚀 Quick Start

1. **Download & Install**: Grab the latest Release APK from [**Releases**](https://github.com/xiwangone/rikkahub-agents/releases/latest) (every release ships all 3 architectures together: `arm64-v8a`, `x86_64`, and `universal`; pick `arm64-v8a` for most phones).
2. **Configure LLM**: Open **Settings → Providers → Add** and set up an OpenAI-compatible API or on-device LiteRT / llama.cpp model.
3. **Enable Tools on Demand**: Go to **Settings → Assistants → Local Tools** and toggle only what you need.
4. **Telegram Bot (Optional)**: Get a token from [@BotFather](https://t.me/BotFather) and configure it in Settings or via chat.

<details>
<summary><b>🛠️ Build from Source (Optional)</b></summary>

Prerequisites: **JDK 17+**, Android SDK (**API 37**), and Android NDK (**28.2.13676358**; `llama-cpp` builds C++ via CMake; the repo does not pin `ndkVersion`, so AGP 9.4's default NDK is used).

```bash
git clone https://github.com/xiwangone/rikkahub-agents.git
cd rikkahub-agents
git submodule update --init --recursive   # material3/material-color-utilities, llama-cpp/native/llama.cpp
./gradlew :app:assembleDebug              # output: app/build/outputs/apk/debug/
adb install app/build/outputs/apk/debug/app-debug.apk
```

</details>

---

## 🏗️ Architecture & Data Flow

```text
        ┌───────────────────────────────────────────────┐
        │            Your chosen LLM provider           │
        │  (OpenAI-compatible API / local LiteRT & GGUF)│
        └───────────────────────┬───────────────────────┘
                                │ chat / tool calls
        ┌───────────────────────▼───────────────────────┐
        │            Yao (RikkaHub Agents)              │
        │  Assistant / chat ──▶ tool assembly (lazy +   │
        │        ▲              cold tier)              │
        │        │ result              │ approval · HARDLINE
        │  Scheduled / workflows   Workspace sandbox    │
        │  Sub-agents (parallel)   MCP / Skills         │
        └───────────────────────┬───────────────────────┘
                                │
        ┌───────────────────────▼───────────────────────┐
        │              Android device capabilities      │
        │  apps · notifications · files · media · sensors · SSH
        └───────────────────────────────────────────────┘
```

- **On-demand tool injection**: Tools are sorted by name for a stable request prefix, with a "cold tier" sending minimal schemas for locked tools so 260+ tools never flood your context.
- **Unattended channel**: Scheduled jobs and sub-agents run on a dedicated channel with a narrowed tool surface, still bounded by HARDLINE.

<details>
<summary><b>📁 Modules & Tech Stack</b></summary>

| Module | Responsibility |
|---|---|
| `app` | App shell: UI, settings, conversations, **tool assembly**, and generation loop |
| `ai` | LLM abstraction: providers, message/stream protocol, tool-call protocol |
| `workspace` | **Workspace sandbox**: file I/O, mounts, background tasks, command execution |
| `agent-tools` | Tool infrastructure: registry, schema, on-demand injection, error envelope |
| `common` / `material3` / `highlight` | Shared utilities, theme & components, syntax highlighting |
| `document` / `search` / `speech` / `web` | Document parsing, web search, speech, built-in browser |
| `local-llm` / `llama-cpp` / `videogen` | On-device inference, llama.cpp bindings, video generation |
| `build-logic` / `locale-tui` / `trace-cli` / `web-ui` | Build plugins, localization, tracing, and Web UI |

| Layer | Technology / Version |
|---|---|
| Language | Kotlin 2.5.0 |
| UI | Jetpack Compose (Material 3, BOM 2026.12.00) |
| Architecture | MVVM (ViewModel + Repository + Room / DataStore) |
| Networking | OkHttp 5.5.1 · Ktor 3.6.3 |
| Images / DI / Coroutines | Coil 3.7.0 · Koin 4.2.2 · kotlinx.coroutines 1.11.0 |
| Build | Gradle 9.6.0 + AGP 9.4.1 + Version Catalog |
| Requirements | Android 8.0+ (API 26), Compile/Target SDK 37; ~64 MB `arm64-v8a` / ~67 MB `x86_64` / ~104 MB `universal` |
| Languages | English, 简体中文, 繁體中文, 日本語, 한국어, Русский, العربية (7 languages) |

</details>

---

## 🚨 Disclaimer & Credits

| Project | Link | Description |
|---|---|---|
| 🟡 **This Repo (AI-Maintained)** | https://github.com/xiwangone/rikkahub-agents | **AI-assisted source merging and continuous builds** |
| 🔵 **RikkaHub (Official)** | https://github.com/rikkahub/rikkahub | **Official project providing the core UI & framework foundation** |
| 🟢 **ExTV/rikkahub-agent (Original Fork)** | https://github.com/ExTV/rikkahub-agent | **Original fork this repo builds upon** |

> - ❌ **NOT an official / original release** — maintained and built with AI assistance.
> - 💡 For general issues, please check [official RikkaHub](https://github.com/rikkahub/rikkahub) or [ExTV/rikkahub-agent](https://github.com/ExTV/rikkahub-agent) first; open an issue here for changes specific to this repo.

---

## License

**GNU Affero General Public License v3.0 (AGPL-3.0)** — see [LICENSE](LICENSE) for the full text.
