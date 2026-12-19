<div align="center">

![MineFriend — An AI friend that lives in your Minecraft 1.21.1 world](docs/images/hero-banner.png)

# MineFriend

**An AI friend that actually lives in your Minecraft `1.21.1` world.**
It spawns knowing nothing, learns your modpack by exploring and writing its own skills, and talks with you in 3D proximity voice — powered by your existing AI subscription with **\$0 in API bills**.

[![Minecraft 1.21.1](https://img.shields.io/badge/Minecraft-1.21.1-55aa55?style=flat-square)](https://www.minecraft.net/)
[![Loaders](https://img.shields.io/badge/Loaders-NeoForge%20%7C%20Fabric-e07a3b?style=flat-square)](https://github.com/Aki-shin/mine-friend/releases)
[![Java 21](https://img.shields.io/badge/Java-21-007396?style=flat-square)](https://adoptium.net/)
[![MCP](https://img.shields.io/badge/Protocol-MCP-0ea5e9?style=flat-square)](https://modelcontextprotocol.io/)
[![Zero Paid APIs](https://img.shields.io/badge/API%20Cost-%240%20Extra-8b5cf6?style=flat-square)](#why-try-minefriend)
[![License: MIT](https://img.shields.io/badge/License-MIT-f59e0b?style=flat-square)](LICENSE)

[**Download v3.6.1**](https://github.com/Aki-shin/mine-friend/releases/latest) · [**Quick Start**](#-quick-start-in-2-minutes) · [**How It Works**](#-how-it-works) · [**Comparison**](#-how-it-compares) · [**Benchmarks**](#-built-for-real-servers) · [**Tech Reference**](#-technical-reference)

</div>

---

## Why Try MineFriend?

Most Minecraft AI bots are either rigid vanilla scripts that break the moment you add mods, or slow API-key wrappers that talk like customer support. MineFriend is built to feel different:

- **Starts Blank. Learns Any Modpack.** — Spawns *Tabula Rasa* with zero hardcoded recipes or mod assumptions. It probes unfamiliar blocks, containers, and machines live, then writes, tests, and hot-reloads its own reusable JavaScript skills.
- **A Living Friend, Not a Chatbot.** — No *"How can I help you today?"*. Persistent memory, mood, independent drives (`curiosity`, `boredom`, `autonomy`), opinions, and natural habituation let personality emerge over time.
- **One JAR. Zero Paid APIs.** — No Python, no Node.js, no Baritone, no OpenAI or ElevenLabs bills. Drop one JAR into `mods/`, connect **Antigravity**, **Claude Code**, or **Codex**, and optionally add **100% offline 3D voice** via Simple Voice Chat + Piper.
- **Real-Time 20 Hz Body.** — Survival reflexes and movement run inside the game tick (`< 1 ms`), while your AI thinks asynchronously without ever freezing the server.

---

## From Blank Slate to Living Companion

![Tabula Rasa Evolution](docs/images/tabula-rasa-journey.png)

**`01` Arrive Blank** · **`02` Probe the Unknown** · **`03` Write Own Skills** · **`04` Live & Talk Together**

---

## Standing on the Shoulders of Giants

MineFriend isn't another prompt wrapper — it synthesizes five proven ideas from AI research and modern agent tooling into a single drop-in Minecraft mod:

| Inspired By | What MineFriend Takes From It |
| :--- | :--- |
| **[PIANO / Project Sid](https://arxiv.org/abs/2411.00114)** | A compact cognitive bottleneck (`WM / STM / LTM` + spatial map) instead of bloated monolithic prompts. |
| **[Voyager](https://voyager.minedojo.org/)** | An open-ended, self-authored library of executable skills learned directly from play. |
| **Dual-Process Mind** | Fast 20 Hz embodied reflexes (`System 1`) cleanly decoupled from slow deliberative reasoning (`System 2`). |
| **[Generative Agents](https://arxiv.org/abs/2304.03442)** | Memory consolidation, mood, relationship state, and genuine subjectivity instead of robotic servitude. |
| **[Model Context Protocol](https://modelcontextprotocol.io/)** | Embedded directly inside Minecraft so subscription coding agents plug in with zero middleware. |

---

## How It Compares

| | **MineFriend** | [Voyager](https://voyager.minedojo.org/) | [Mindcraft](https://github.com/mindcraft-bots/mindcraft) | Project Sid *(PIANO)* | [Baritone](https://github.com/cabaletta/baritone) |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **Integration** | Native `1.21.1` mod (NeoForge & Fabric) | Mineflayer + Python | Mineflayer + Node.js | Closed research stack | Client pathfinder |
| **Modpacks** | **Live probing & recipe discovery** | Vanilla-focused | Vanilla-focused | Vanilla-focused | Block pathing only |
| **Dependencies** | **1 JAR (Java 21)** | Python + Node.js | Node.js | Custom infra | Client loader |
| **API Cost** | **\$0 extra (subscription MCP)** | Paid API keys | Paid API keys / local | Research / cloud | Free (no AI) |
| **20 Hz Body** | **Sandboxed JS + reflexes** | Slow external loop | Async JS actions | Concurrent modules | Native pathing |
| **Self-Written Skills** | **Hot-reload + dry-run + rollback** | Yes | Optional / limited | Predefined modules | No |
| **Local 3D Voice** | **Yes (SVC + Piper/Silero)** | No | External plugins | No | No |
| **License** | **MIT** | MIT | MIT | Closed source | LGPL-3.0 |

---

## How It Works

![MineFriend Architecture](docs/images/architecture-overview.png)

- **20 Hz Body (`System 1`):** Sandboxed JavaScript reflexes, task queues, pragmatic perception, and local 3D audio run right inside Minecraft — works in Singleplayer, LAN, and headless Dedicated Servers.
- **Embedded MCP Server:** Exposes 10 tools over Streamable HTTP (plus a bundled pure-JDK `stdio` bridge), sending compact incremental state diffs instead of dumping raw world dumps every turn.
- **Single-Loop or 3-Role Mind (`System 2`):**
  - **Default:** Run one simple MCP loop — easiest setup, zero duplicate overhead.
  - **Optional 3-Role Split:** **Sensory** (fast model for live voice & social vibe) + **Brain** (goals, memory & orchestrating existing skills) + **on-demand Coder** (summoned *only* to write or repair a skill — zero idle quota).

---

## Quick Start in 2 Minutes

**1. Drop the JAR into `mods/`** — grab it from [**Releases (`v3.6.1`)**](https://github.com/Aki-shin/mine-friend/releases/latest):
- **NeoForge `1.21.1`:** `minefriend-neoforge-1.21.1-3.6.1.jar`
- **Fabric `1.21.1`:** `minefriend-fabric-1.21.1-3.6.1.jar` *(no `fabric-api` needed)*
- **Optional 3D Voice:** add [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) + `minefriend-tts-1.21.1-3.6.1.jar`

**2. Connect your MCP client** once Minecraft or your server is running:

```json
{
  "mcpServers": {
    "mine-friend": {
      "url": "http://127.0.0.1:25580/mcp"
    }
  }
}
```

Or in **Claude Code**:
```bash
claude mcp add --transport http mine-friend http://127.0.0.1:25580/mcp
```

**3. Spawn your friend:**
Call `manage_connection(action="join_world", companion_name="Nova", brain_profile="tabula_rasa", slim_arms=true)`.
Want built-in curiosity & boredom drives right away? Run `manage_scripts(action="install_pack", pack="living-mind")`.

---

## Built for Real Servers

Every companion runs inside hard per-tick time budgets with round-robin fairness so servers stay locked at **20 TPS**.

```mermaid
xychart-beta
    title "Per-Tick Execution Budget vs. 20 TPS Ceiling (ms)"
    x-axis ["Typical JS Skill", "Vision/Scan Slice", "Steady-State Cap", "20 TPS Ceiling"]
    y-axis "Milliseconds (ms)" 0 --> 55
    bar [1, 3, 28, 50]
```

And because repetitive loops run as self-contained JS macros and wake the planner only when a batch finishes (`queue_completed`), your AI subscription stays lean during long sessions:

```mermaid
xychart-beta
    title "LLM Wakeups in a 40-min Autonomous Session (Lower is Better)"
    x-axis ["Per-Step Micromanagement", "Macro JS + queue_completed"]
    y-axis "Brain Wakeups" 0 --> 160
    bar [140, 18]
```

---

## Technical Reference

<details>
<summary><strong>All 10 MCP Tools</strong></summary>

Every tool supports optional `companion` and `auth_token` parameters for multi-companion servers:

| Tool | Purpose |
| :--- | :--- |
| `wait_for_event` | Non-destructive blocking loop with per-cursor `diff_cursor`, `event_types` filter, incremental `state_diff`, `voice_utterance` (`wav_path` + `AudioContent`), `queue_completed`, target-routed `internal_signal`, `friend_built{bbox}`, and `server_message`. |
| `get_world_snapshot` | Full status: presence, vitals, inventory, active JS branch, `nearby_companions`, `overhead_status`, `world_map_summary`, voice readiness, and 32 m look raycast. |
| `query_world` | Strictly **read-only** on-demand spatial queries (`queries/*.js` or `inline_js`, `25–150 ms` hard budget) with zero body interruption. |
| `design_skin` | Generate or hot-swap custom `64x64` skins live in-game (PNG IHDR validation & shape bounds). |
| `activate_behavior` | Switch behaviors/skills/projects, manage the 20 Hz task queue (`enqueue`/`replace_queue`/`clear_queue`), hot-update `params`, or pause/resume. |
| `manage_scripts` | Read, write (with `dry_run=true` validation), delete, and selectively hot-reload JS modules, plus Skill Packs (`living-mind`, `vanilla-survival`, `reset_tabula_rasa`). |
| `send_chat_and_gesture` | 3D proximity voice (`voice_text`), chat (`text`, `/`-commands disabled by default), peer companion messages, non-interrupting `gesture`s, and `voice_transcript`. |
| `inspect_modded_content` | Inspect blocks/NBT/Capabilities (`per_side_tanks`), run causal probes (`probe_block_interaction`, `probe_entity_interaction`), inspect/click open GUIs (`merchant_offers`, `Slot.mayPlace`, `componentsJson`), and search `RecipeManager`. |
| `manage_memory` | Read/update PIANO state (`WM`, `mood`/`relationship`, `STM`, `LTM`, `diary.md`, ranked `self_goals`), emit target-routed signals (`sensory` \| `brain` \| `coder` \| `all`), and manage `world_map` zones/POIs. |
| `manage_connection` | Auth, companion listing, overhead status, `join_world` / `respawn_companion` / `leave_world`, `auto_rejoin_on_server_start`, standalone connect, and SVC/TTS config. |

</details>

<details>
<summary><strong>Pragmatic Perception & Security Guardrails</strong></summary>

- **Pragmatic Perception:** Close-range orientation (`<= 12m` `getBlockId`/`getFluidAt`, `<= 8m` `inspectBlock`), `NavComputeApi`, and direct `friend.pos`/`distance`/`bearing`/`is_alive` work without false `"occluded"` blind spots. Block scans apply exposed-face filtering (`hasExposedFaceLoaded` / neighbor-only `isBlockExposed`) to avoid buried-ore X-ray, while visual LOS protects event anti-spam and friend action telemetry (`friend.visible`).
- **Rhino Sandbox Hardening:** `ClassShutter` allowlist, interpreted mode `-1` (predictable hot-reload without classloader leaks), and `MEMORY_GUARD_JS` bounds on `String.repeat`, `padStart`/`padEnd`, `Array.join`, `Array`/`new Array`, `Array.from`, and sparse `Array.fill`.
- **Safe Hot-Reload:** `dry_run=true` syntax validation, live runtime preservation on compile errors, and 10-second automatic rollback.
- **Transport & Identity Security:** Loopback-only default bind, Bearer token auth (auto-read by `McpStdioBridge` on loopback), canonical `Origin` & duplicate-`Host` rejection (`403`), session-bound companion isolation, hard `!mf pause/resume/leave` controls, `allow_slash_commands: false` default, and PNG IHDR validation (`64x64`/`64x32`).
- **Crash-Safe Persistence & Voice:** `AtomicFileStore` (`.tmp` + `ATOMIC_MOVE` + `.bak`), bounded `autoRespawnAfterSec` circuit breaker, and `LocationalAudioChannel` 3D voice at the death spot.
- **Automated Tests:** **64 unit tests** (`56` in `:common:test` + `8` in `:tts:test`).

</details>

<details>
<summary><strong>Stdio Bridge, Local Piper TTS Config & Building from Source</strong></summary>

**Pure-JDK `stdio` bridge** (bundled inside the same JAR, auto-reads loopback Bearer token):

```json
{
  "mcpServers": {
    "mine-friend": {
      "command": "<path-to-java-21>",
      "args": ["-Dfile.encoding=UTF-8", "-jar", "<path-to-minefriend-jar>"]
    }
  }
}
```

**Local offline Piper TTS** (`mine-friend/tts/config.json` or `companions/<nick>/tts/config.json`):

```json
{
  "provider": "command",
  "command": ["<path-to-piper>", "--model", "<path-to-voice.onnx>", "--output-raw"],
  "voice": "en_US-lessac-medium",
  "commandOutputFormat": "pcm16_22050",
  "interruptOnNewSpeech": false
}
```

**Building from source (Java 21):**

```bash
# Linux / macOS
./gradlew build

# Windows (PowerShell — auto-detects PolyMC portable JDK 21 or JAVA_HOME)
powershell -ExecutionPolicy Bypass -File .\build-mod.ps1 build
```

**Repository layout:**

```text
mine-friend/
├── common/         # Shared core: MCP server, Rhino 20 Hz engine, EventBus, perception, SVC plugin, tests
├── fabric/         # Fabric 1.21.1 loader entrypoint (zero fabric-api dependency)
├── neoforge/       # NeoForge 1.21.1 loader entrypoint & dedicated server hooks
├── tts/            # Optional universal offline 3D TTS addon + tests
├── libs/           # Bundled shaded Rhino runtime
├── docs/images/    # README visual assets
└── .agents/skills/ # Companion personality & 3-role loop skill (SKILL.md)
```

</details>

---

<div align="center">

Released under the [MIT License](LICENSE).

</div>
