<div align="center">

![MineFriend](docs/images/hero-banner.png)

# MineFriend

Minecraft `1.21.1` AI companion mod (NeoForge & Fabric) with an embedded MCP server, a 20 Hz sandboxed Rhino JavaScript runtime, and optional local 3D voice.

[![Minecraft 1.21.1](https://img.shields.io/badge/Minecraft-1.21.1-55aa55?style=flat-square)](https://www.minecraft.net/)
[![Loaders](https://img.shields.io/badge/Loaders-NeoForge%20%7C%20Fabric-e07a3b?style=flat-square)](https://github.com/Aki-shin/mine-friend/releases)
[![Java 21](https://img.shields.io/badge/Java-21-007396?style=flat-square)](https://adoptium.net/)
[![MCP](https://img.shields.io/badge/Protocol-MCP-0ea5e9?style=flat-square)](https://modelcontextprotocol.io/)
[![License: MIT](https://img.shields.io/badge/License-MIT-f59e0b?style=flat-square)](LICENSE)

[Releases](https://github.com/Aki-shin/mine-friend/releases/latest) · [How it works](#how-it-works) · [Features](#features) · [Influences](#influences) · [Comparison](#comparison) · [Quick start](#quick-start) · [Reference](#technical-reference)

</div>

---

## Overview

MineFriend embeds a server-side companion body, a sandboxed JavaScript engine, and a Model Context Protocol (MCP) server directly inside Minecraft. You connect an MCP client you already use (Antigravity, Claude Code, Codex, or any compatible host) instead of running external Python/Node.js bridges or paying for separate API keys.

New companions start in **`tabula_rasa`**: a blank 20 Hz kernel with no hardcoded vanilla recipes, block IDs, or scripted behaviors. They observe the world, inspect unknown blocks and mod recipes live, write their own reusable JavaScript skills, and keep persistent memory across sessions.

---

## How it works

![Tabula Rasa lifecycle](docs/images/tabula-rasa-journey.png)

1. **`01` Spawn blank** — starts in `tabula_rasa` with basic survival reflexes and no hardcoded game logic.
2. **`02` Inspect the world** — probes unfamiliar blocks, containers, entities, tags, capabilities, and recipes at runtime.
3. **`03` Write and reload skills** — authors Rhino JS modules, validates syntax with `dry_run`, and hot-reloads them without restarting the body.
4. **`04` Run at 20 Hz and communicate** — executes reusable skills inside the server tick and talks over chat or optional 3D proximity voice.

![Dual-system architecture](docs/images/architecture-overview.png)

- **`System 1` (inside Minecraft, 20 Hz):** Sandboxed Rhino JS runtime, task queue, survival reflexes, pragmatic world perception, persistent memory (`WM`, `STM`, `LTM`, spatial map), and optional Simple Voice Chat audio. Runs in Singleplayer, Open-to-LAN, and headless Dedicated Servers.
- **Embedded MCP server:** Exposes 10 tools over Streamable HTTP (`127.0.0.1:25580/mcp`) and a pure-JDK `stdio` bridge bundled in the same JAR. Sends incremental state diffs per cursor instead of repeating full world dumps.
- **`System 2` (your MCP host):** Runs as a single loop by default. On hosts that support parallel subagents, it can split into **Sensory** (fast voice/chat and social awareness), **Brain** (goals, memory, and orchestrating existing skills), and an **on-demand Coder** (called only when a new skill is needed or a script fails).

---

## Features

- **Tabula Rasa & mod-agnostic inspection:** No hardcoded vanilla scripts or mod-specific adapters. Works with modded blocks, containers, energy/fluid capabilities, trades, and `RecipeManager` entries through inspection and causal interaction probes.
- **Self-authored hot-reloadable skills:** Companions write modular JS files (`skills/`, `projects/`, `queries/`, `motor/`, `cognition/`, `mechanics/`), check them with `dry_run=true`, reload selectively, and roll back automatically on crash.
- **Pragmatic perception:** Direct close-range orientation (`<= 12m` blocks/fluids, `<= 8m` inspection) and pathfinding prevent getting stuck on trivial obstacles. Scans filter to exposed block faces (no buried-ore X-ray), and visual LOS governs events and friend action telemetry.
- **Persistent memory & optional drives:** Structured working/short-term/long-term memory plus a shared spatial map (`world_map.json`). The optional `living-mind` addon adds 1 Hz drives (`curiosity`, `boredom`, `autonomy`, `social_affinity`) and natural habituation.
- **Optional offline 3D voice:** Add Simple Voice Chat and the separate `minefriend-tts` addon to enable proximity voice input and local TTS output (Piper, Silero, or a loopback HTTP TTS server). Works text-only without it.
- **Self-contained JAR:** Pure Java 21, no Baritone, no Python/Node.js runtime, no `fabric-api` dependency on Fabric, and no external paid API requirements. Hard controls (`!mf pause`, `!mf resume`, `!mf leave`) are enforced directly by the mod.

---

## Influences

MineFriend draws on several existing projects and papers and combines them into a single native Minecraft mod:

- **[PIANO / Project Sid](https://arxiv.org/abs/2411.00114)** — compact cognitive bottleneck (`WM`, `STM`, `LTM`, spatial map) coordinating concurrent perception, drives, memory, and movement.
- **[Voyager](https://voyager.minedojo.org/)** — open-ended lifelong library of executable code skills written and reused by the agent.
- **Dual-Process Theory (`System 1` + `System 2`)** — separating fast 20 Hz embodied reflexes from slow deliberative reasoning.
- **[Generative Agents](https://arxiv.org/abs/2304.03442)** — persistent memory summarization, mood and relationship tracking, and autonomous initiative.
- **[Model Context Protocol (MCP)](https://modelcontextprotocol.io/)** — embedding the server directly in the game so existing MCP clients connect without glue code.

---

## Comparison

| | **MineFriend** | [Voyager](https://voyager.minedojo.org/) | [Mindcraft](https://github.com/mindcraft-bots/mindcraft) | Project Sid *(PIANO)* | [Baritone](https://github.com/cabaletta/baritone) |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **Integration** | Native `1.21.1` mod (NeoForge & Fabric) | Mineflayer + Python | Mineflayer + Node.js | Closed research stack | Client pathfinder |
| **Modpacks** | Live probing & recipe discovery | Vanilla-focused | Vanilla-focused | Vanilla-focused | Block pathing only |
| **Dependencies** | 1 JAR (Java 21) | Python + Node.js | Node.js | Custom infra | Client mod loader |
| **LLM / TTS setup** | Subscription MCP + optional local TTS | External API keys | API keys or local LLM | Research / cloud | No AI |
| **20 Hz body** | Sandboxed Rhino JS + reflexes | External loop | Async JS actions | Concurrent modules | Native pathing |
| **Skill library** | Hot-reload + `dry_run` + rollback | Yes | Optional / limited | Predefined modules | No |
| **Local 3D voice** | Optional (SVC + Piper/Silero) | No | External plugins | No | No |
| **License** | MIT | MIT | MIT | Closed source | LGPL-3.0 |

---

## Performance

Each companion ticks inside hard time budgets with round-robin fairness so dedicated servers stay at **20 TPS**.

```mermaid
xychart-beta
    title "Per-Tick Execution Budget vs. 20 TPS Ceiling (ms)"
    x-axis ["Typical JS Skill", "Vision/Scan Slice", "Steady-State Cap", "20 TPS Ceiling"]
    y-axis "Milliseconds (ms)" 0 --> 55
    bar [1, 3, 28, 50]
```

Running repetitive loops as self-contained JS macros and waking the planner on `queue_completed` (rather than every intermediate step) reduces LLM calls over long sessions:

```mermaid
xychart-beta
    title "LLM Wakeups in a 40-min Autonomous Session (Lower is Better)"
    x-axis ["Per-Step Micromanagement", "Macro JS + queue_completed"]
    y-axis "Brain Wakeups" 0 --> 160
    bar [140, 18]
```

---

## Quick start

1. **Install the JAR** from [Releases (`v3.6.1`)](https://github.com/Aki-shin/mine-friend/releases/latest):
   - NeoForge `1.21.1`: `minefriend-neoforge-1.21.1-3.6.1.jar`
   - Fabric `1.21.1`: `minefriend-fabric-1.21.1-3.6.1.jar` (no `fabric-api` required)
   - Optional 3D voice: [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) + `minefriend-tts-1.21.1-3.6.1.jar`

2. **Connect an MCP client** while Minecraft or the server is running:

   ```json
   {
     "mcpServers": {
       "mine-friend": {
         "url": "http://127.0.0.1:25580/mcp"
       }
     }
   }
   ```

   Claude Code:
   ```bash
   claude mcp add --transport http mine-friend http://127.0.0.1:25580/mcp
   ```

3. **Spawn a companion:**
   Call `manage_connection(action="join_world", companion_name="Nova", brain_profile="tabula_rasa", slim_arms=true)`.
   Optional packs via `manage_scripts(action="install_pack", pack="...")`: `living-mind` (1 Hz curiosity/boredom/autonomy drives) or `vanilla-survival` (starter vanilla scripts).

---

## Technical reference

<details>
<summary><strong>All 10 MCP tools</strong></summary>

Every tool supports optional `companion` and `auth_token` parameters for multi-companion servers:

| Tool | Purpose |
| :--- | :--- |
| `wait_for_event` | Non-destructive blocking loop with per-cursor `diff_cursor`, `event_types` filter, incremental `state_diff`, `voice_utterance` (`wav_path` + `AudioContent`), `queue_completed`, target-routed `internal_signal`, `friend_built{bbox}`, and `server_message`. |
| `get_world_snapshot` | Presence, vitals, inventory, active JS branch, `nearby_companions`, `overhead_status`, `world_map_summary`, voice readiness, and 32 m look raycast. |
| `query_world` | Strictly read-only on-demand spatial queries (`queries/*.js` or `inline_js`, `25–150 ms` hard budget) with zero body interruption. |
| `design_skin` | Generate or hot-swap custom `64x64` skins live in-game (PNG IHDR validation and shape bounds). |
| `activate_behavior` | Switch behaviors/skills/projects, manage the 20 Hz task queue (`enqueue`/`replace_queue`/`clear_queue`), hot-update `params`, or pause/resume. |
| `manage_scripts` | Read, write (with `dry_run=true` validation), delete, and selectively hot-reload JS modules, plus Skill Packs (`living-mind`, `vanilla-survival`, `reset_tabula_rasa`). |
| `send_chat_and_gesture` | 3D proximity voice (`voice_text`), chat (`text`, `/`-commands disabled by default), peer companion messages, non-interrupting `gesture`s, and `voice_transcript`. |
| `inspect_modded_content` | Inspect blocks/NBT/Capabilities (`per_side_tanks`), run causal probes (`probe_block_interaction`, `probe_entity_interaction`), inspect/click open GUIs (`merchant_offers`, `Slot.mayPlace`, `componentsJson`), and search `RecipeManager`. |
| `manage_memory` | Read/update PIANO state (`WM`, `mood`/`relationship`, `STM`, `LTM`, `diary.md`, ranked `self_goals`), emit target-routed signals (`sensory` \| `brain` \| `coder` \| `all`), and manage `world_map` zones/POIs. |
| `manage_connection` | Auth, companion listing, overhead status, `join_world` / `respawn_companion` / `leave_world`, `auto_rejoin_on_server_start`, standalone connect, and SVC/TTS config. |

</details>

<details>
<summary><strong>Perception, sandbox & safety details</strong></summary>

- **Pragmatic perception:** Close-range orientation (`<= 12m` `getBlockId`/`getFluidAt`, `<= 8m` `inspectBlock`), `NavComputeApi`, and direct `friend.pos`/`distance`/`bearing`/`is_alive` work without false `"occluded"` blind spots. Block scans apply exposed-face filtering (`hasExposedFaceLoaded` / neighbor-only `isBlockExposed`) to avoid buried-ore X-ray, while visual LOS protects event anti-spam and friend action telemetry (`friend.visible`).
- **Rhino sandbox hardening:** `ClassShutter` allowlist, interpreted mode `-1` (predictable hot-reload without classloader leaks), and `MEMORY_GUARD_JS` bounds on `String.repeat`, `padStart`/`padEnd`, `Array.join`, `Array`/`new Array`, `Array.from`, and sparse `Array.fill`.
- **Safe hot-reload:** `dry_run=true` syntax validation, live runtime preservation on compile errors, and 10-second automatic rollback.
- **Transport & identity security:** Loopback-only default bind, Bearer token auth (auto-read by `McpStdioBridge` on loopback), canonical `Origin` & duplicate-`Host` rejection (`403`), session-bound companion isolation, hard `!mf pause/resume/leave` controls, `allow_slash_commands: false` default, and PNG IHDR validation (`64x64`/`64x32`).
- **Persistence & voice:** `AtomicFileStore` (`.tmp` + `ATOMIC_MOVE` + `.bak`), bounded `autoRespawnAfterSec` circuit breaker, and `LocationalAudioChannel` 3D voice at the death spot.
- **Automated tests:** 64 unit tests (`56` in `:common:test` + `8` in `:tts:test`).

</details>

<details>
<summary><strong>Stdio bridge, local Piper TTS & building from source</strong></summary>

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
├── docs/images/    # README images
└── .agents/skills/ # Companion personality & 3-role loop skill (SKILL.md)
```

</details>

---

<div align="center">

MIT License — see [LICENSE](LICENSE).

</div>
