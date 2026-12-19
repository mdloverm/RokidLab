# RokidLab

[简体中文](./README.md) | [English](./README.en.md)

RokidLab is a companion **Android app for Rokid AR glasses**. At its core is **Leqi, an AI Agent** that controls the glasses, calls phone capabilities, and generates glasses-side smart apps through conversation — plus an app store, two-way screen mirroring, file manager, ADB toolkit and Bluetooth gamepad.

## Core: Leqi AI Agent

Leqi works as an agent — understanding intent, planning steps, calling tools, and speaking results through the glasses.

- **Multi-provider chat** — OpenAI-compatible protocol; 14 built-in presets (DeepSeek, Kimi, Qwen, GLM, Volcengine, SiliconFlow, OpenAI, Anthropic, Gemini, xAI, OpenRouter, WorkBuddy, Trae, custom) + local Ollama
- **Memory** — multi-turn session memory with rolling summarization; long-term memory (SQLite, value-scoring eviction, hybrid lexical+vector retrieval)
- **Knowledge base RAG** — import txt docs, BM25 lexical recall + optional vector recall (enable with an embedding model in settings), cited answers
- **Photo Q&A** — glasses capture → on-device OCR (PP-OCRv4, first run downloads ~15MB model, then offline) → RAG → AI voice answer
- **148 tools / 18 domains** — glasses control, timers, phone capabilities (calls, calendar, alarms), shell execution (proot Ubuntu), screen operations (accessibility), web search, weather, music, MCP, subagents
- **Multi-role orchestration** — a group is one independent agent config (persona, dedicated model, exclusion-based narrowing of tools/MCP/skills), with data isolated between groups; a group with a persona or dedicated model becomes a dispatchable "role". Pick the dedicated model from already-configured providers in a dropdown — the API key stays in AndroidKeyStore and is never written into the group config; blank means follow the global model. `dispatch_role_task` (read-only research) and `dispatch_write_role_task` (local actions like writing files / setting timers) let the main agent delegate to a named role through the same subagent pipeline (slots / step budget / approval gate / progress reporting); they are separate tools — the write variant is registered as a local side effect, runs on the serial lane, and never retries. The role persona is prepended to systemPrompt, but tool boundaries, step budgets, external-side-effect rejection and fail-closed approval always come after, so no role can opt out. Narrowing is taken from the **target role's group**, not the caller's session.
- **Safety gates** — 3-tier risk classification, `ApprovalGate` with 13 guards, dual confirm channels (glasses/phone), head-gesture approval
- **Proactive companion** — 5 scenarios, 7 proactive capabilities, adaptive frequency based on response rate
- **AIUI agent generation** — say "make a pomodoro timer" → AI generates a complete glasses app (.aix), no code needed; built-in skill docs ensure compliant output; read-before-edit for precise modifications; Lab tool bridge lets pages call phone tools. Project source lives in one place — the Lab shared folder `aiui_projects/<project>/` (= `/mnt/lab/aiui_projects/` in the container) — so the file manager, AI file tools and container scripts all edit the same copy; reinstall to apply changes.

## Other Features

- **App Store (RokidBrew)** — browse, install and update glasses apps; multi-source (Gitee / GitHub)
- **Two-way screen mirroring** — glasses view on phone (scrcpy H.264); phone screen on glasses (MediaProjection + Socket)
- **File manager** — wireless file transfer via ADB sync protocol; APK install to glasses
- **ADB toolkit** — Wi-Fi direct connection (no adb.exe): app management, shell, system info, timers, input simulation
- **Bluetooth gamepad** — phone as HID keyboard/mouse/gamepad; 14 customizable keys; smart reconnection
- **Glasses side (RokidLink)** — embedded companion app, built and shipped inside the phone APK

## Tech Stack

Kotlin · Jetpack Compose (Material 3) · CXR-L SDK · ADB over TCP (custom) · Bluetooth HID · RFCOMM + Wi-Fi dual-route · OpenAI-compatible client · ToolRegistry · ApprovalGate · SQLite memory · BM25+vector RAG · PP-OCRv4/ONNX · proot Ubuntu · MCP client · MediaProjection · OkHttp 4.12

## Download

| Channel | Link |
|---------|------|
| GitHub Releases | <https://github.com/mdloverm/RokidLab/releases> |
| Gitee Releases (fast in China) | <https://gitee.com/dlover1314/RokidLab/releases> |

Grab `RokidLab-v*-release.apk` — the glasses-side app (RokidLink) is bundled inside.

## Build

Requirements: JDK 17, Gradle 8.7 wrapper (AGP 8.5.0, Kotlin 2.0.21, compileSdk 34).

```bash
./gradlew :phone-app:assembleDebug        # phone app
./gradlew :RokidLink:assembleDebug        # glasses service
./gradlew :phone-app:testDebugUnitTest    # unit tests
```

Release builds run signing gates + unit tests automatically. CI handles both debug and release.

## Documentation

- [CHANGELOG.md](./CHANGELOG.md) — version history
- [DEV_GUIDE.md](./DEV_GUIDE.md) — developer guide (Chinese)
- [UI-DESIGN.md](./UI-DESIGN.md) — UI design reference (Chinese)

## Sponsors

- Afdian: <https://ifdian.net/a/rokidlab>

## License

MIT

## Author

**DLOVER**
