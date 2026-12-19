<div align="center">

![MineFriend — Autonomous Tabula Rasa AI Companion for Minecraft 1.21.1](docs/images/hero-banner.png)

# MineFriend

**A self-contained, *Tabula Rasa* AI companion mod for Minecraft `1.21.1` (NeoForge & Fabric) synthesizing PIANO, Voyager, Dual-Process cognition, and Generative Agents behind an embedded MCP server — zero paid external APIs.**

[![Minecraft 1.21.1](https://img.shields.io/badge/Minecraft-1.21.1-55aa55?style=flat-square)](https://www.minecraft.net/)
[![Loaders](https://img.shields.io/badge/Loaders-NeoForge%20%7C%20Fabric-e07a3b?style=flat-square)](https://github.com/Aki-shin/mine-friend/releases)
[![Java 21](https://img.shields.io/badge/Java-21-007396?style=flat-square)](https://adoptium.net/)
[![MCP](https://img.shields.io/badge/Protocol-MCP%20Streamable%20HTTP%20%26%20Stdio-0ea5e9?style=flat-square)](https://modelcontextprotocol.io/)
[![Zero Paid APIs](https://img.shields.io/badge/Paid%20APIs-None%20(Subscription%20MCP%20%2B%20Local%20TTS)-8b5cf6?style=flat-square)](#core-design-pillars)
[![License: MIT](https://img.shields.io/badge/License-MIT-f59e0b?style=flat-square)](LICENSE)

[**Download Release**](https://github.com/Aki-shin/mine-friend/releases/latest) · [**Inspirations**](#-what-minefriend-synthesizes) · [**Comparison**](#-comparison-with-existing-solutions) · [**Architecture**](#-architecture-overview) · [**MCP Tools**](#-the-10-mcp-tools) · [**Quick Start**](#-quick-start)

</div>

---

## What MineFriend Synthesizes

Most Minecraft AI projects either hardcode vanilla automation scripts that break on modpacks, or bolt fragile Python/Node LLM wrappers onto external protocol bots that burn paid API tokens and behave like servile assistants.

**MineFriend** takes a synthesis approach — distilling five proven ideas from AI research and modern agent engineering into **one self-contained Minecraft mod**:

| Inspiration | What MineFriend Takes From It |
| :--- | :--- |
| **[PIANO / Project Sid](https://arxiv.org/abs/2411.00114)** *(Altera.AL)* | **Cognitive Bottleneck** (`WM`, `STM`, `LTM`, spatial `world_map`) coordinating concurrent perception, drives, social state, and motor control without monolithic prompt bloat. |
| **[Voyager](https://voyager.minedojo.org/)** *(NVIDIA / MineDojo)* | **Lifelong Executable Skill Library** — starting *Tabula Rasa* and authoring, validating, and reusing code modules instead of shipping hardcoded game logic. |
| **Dual-Process Theory** *(`System 1` + `System 2`)* | **Decoupled Timescales** — continuous 20 Hz embodied reflexes and task queues (`System 1`, sandboxed Rhino JS) separated cleanly from deliberative reasoning and engineering (`System 2`, external MCP host). |
| **[Generative Agents](https://arxiv.org/abs/2304.03442)** *(Stanford)* | **Persistent Memory & Subjectivity** — memory consolidation (`STM → LTM`), bounded mood and relationship state, and an opinionated **living subject** rather than a command-driven assistant. |
| **[Model Context Protocol (MCP)](https://modelcontextprotocol.io/) + Local Voice** | **Zero-Middleware Runtime** — embedding the MCP server directly inside Minecraft so subscription agent hosts (**Antigravity**, **Claude Code**, **Codex**) and optional **offline 3D TTS** replace API keys, Python/Node daemons, and protocol bots. |

---

## Core Design Pillars

### 1. *Tabula Rasa* & Anti-Hardcode (Mod-Agnostic by Design)
Every new companion spawns in **`tabula_rasa`**: a clean 20 Hz kernel (`behaviors/kernel.js`, `behaviors/body_reflexes.js`, `cognition/pipeline.js`) with **zero hardcoded vanilla recipes, block IDs, or mob routines**.
* **Live World Inspection:** Reads `BlockState`, NBT, cross-platform energy/fluid `Capabilities` (`per_side_tanks`), `merchant_offers`, `#tags`, `componentsJson`, and live `RecipeManager` entries (including modded `raw_recipe_json`).
* **Causal Interaction Probes:** `probe_block_interaction` and `probe_entity_interaction` test real clicks (`main`/`off`, `sneak`, `after_ticks` `0..40`) and return SHA-256 NBT deltas, `capabilities_diff`, container changes, and `sounds_heard`.
* **Self-Authored Skill Runtime:** Companions write their own Rhino JS modules under `skills/`, `projects/`, `queries/`, `motor/`, `cognition/`, and `mechanics/`, syntax-check via `manage_scripts(dry_run=true)`, and selectively hot-reload with **zero body reset** and **10-second automatic rollback**.

### 2. Living Subject, Not a Servile Assistant
The mod supplies the body, senses, memory, and transport — **not** scripted social behavior. Paired with the optional **`living-mind`** addon (`curiosity`, `boredom`, `autonomy`, `social_affinity`) and [`.agents/skills/minefriend-living-companion/SKILL.md`](.agents/skills/minefriend-living-companion/SKILL.md), personality, opinions, banter, and everyday habits **emerge dynamically** from the companion's own memory and interaction history.
* **Natural Habituation:** Raw telemetry stays factual without hardcoded fixation on specific player actions; repeated patterns settle naturally into the background.
* **Hard Engine Boundaries:** `!mf pause`, `!mf resume`, and `!mf leave` are enforced in Java and can never be overridden by prompts.

### 3. Pragmatic Perception
Strict "blindfolded simulation" wastes LLM quota getting stuck on minor terrain ledges, while full X-ray scanning breaks survival immersion. MineFriend balances both:
* **Close-range orientation (`<= 12m` `getBlockId`/`getFluidAt`, `<= 8m` `inspectBlock`), `NavComputeApi`, and direct `friend.pos`/`distance`/`bearing`/`is_alive`** work directly without false `"occluded"` blind spots.
* **Exposed-face filtering (`hasExposedFaceLoaded` / neighbor-only `isBlockExposed`)** on `scanBlocks`, `scanSurfaceBlocks`, `scanBlockEntities`, and `scanDistinctBlocks` prevents seeing buried ores or sealed chests through solid walls.
* **Visual LOS** guards event anti-spam (`hostile_noticed`, `novel_block_seen`, `item_received`, `friend_state_changed`, `friend_built`) and friend action telemetry (`friend.visible`).

### 4. Zero Paid External APIs
* **One self-contained JAR** for Singleplayer, Open-to-LAN, and **headless Dedicated Servers** (NeoForge & Fabric, no `fabric-api` needed).
* **Subscription MCP-first:** Direct Streamable HTTP (`127.0.0.1:25580/mcp`) or a **pure-JDK virtual-thread `stdio` bridge** bundled inside the exact same JAR.
* **Optional 100% local offline 3D voice** via the [`minefriend-tts`](tts/) addon + **Simple Voice Chat** (local Piper/Silero CLI or loopback HTTP TTS), including positional 3D voice at the death spot while awaiting respawn.

---

## Comparison with Existing Solutions

| Dimension | **MineFriend `v3.6.1`** | [Voyager](https://voyager.minedojo.org/) | [Mindcraft](https://github.com/mindcraft-bots/mindcraft) | Project Sid *(PIANO)* | [Baritone](https://github.com/cabaletta/baritone) |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **Integration** | Native `1.21.1` server mod (NeoForge & Fabric) | Mineflayer protocol bot + Python | Mineflayer protocol bot + Node.js | Closed research stack | Client-side Java pathfinder |
| **Modpack Support** | **Live NBT / Capabilities / RecipeManager probes** | Vanilla-focused | Vanilla-focused | Vanilla-focused | Block-level pathing only |
| **Runtime Dependencies** | **1 JAR** (pure Java 21) | Python + Node.js + MC server | Node.js + MC server | Custom infra | Client mod loader |
| **API Cost Model** | **Subscription MCP + local TTS (`\$0` extra)** | Paid LLM API keys | Paid LLM API keys (or local LLM) | Research / cloud APIs | Free (no LLM) |
| **20 Hz Real-Time Body** | **Sandboxed Rhino JS + reflexes** | High-latency JS/Python loop | Async JS actions | Concurrent modules | Native tick pathing |
| **Self-Authored Skills** | **Hot-reload + `dry_run` + 10s rollback** | Yes (code library) | Limited / optional coding | Predefined modules | No |
| **Local 3D Voice (SVC)** | **Yes (Piper/Silero + death spot)** | No | No / external plugins | No | No |
| **Multi-Companion** | **Yes (isolated workspaces, round-robin)** | Single agent | Yes (multi-bot config) | Massive (closed) | Single player |
| **Personality & Memory** | **PIANO `WM`/`STM`/`LTM` + `living-mind`** | Task-focused | Prompt-based persona | Strong (closed) | None |
| **Open Source** | **MIT** | MIT | MIT | Closed source | LGPL-3.0 |

---

## Architecture Overview

![MineFriend Dual-System Architecture](docs/images/architecture-overview.png)

### Three-Layer Architecture

| Layer | Key Components | Responsibility |
| :--- | :--- | :--- |
| **`System 2` — MCP Host** | Antigravity, Claude Code, Codex, or any MCP client | Single loop by default, or an optional 3-role split: **Sensory** (voice/chat), **Brain** (goals/memory/orchestration), and on-demand **Coder** (JS skill engineering). |
| **Transport & Event Core** | `EmbeddedMcpServer` (Streamable HTTP `:25580/mcp`), `McpStdioBridge` (pure-JDK virtual threads), `EventBusQueue`, `StateDiffTracker` | Auth & origin guards, 10 strict-schema MCP tools, 256-slot event ring buffer with priority eviction, non-destructive per-cursor `state_diff`, and target-routed `internal_signal` (`sensory` \| `brain` \| `coder` \| `all`). |
| **`System 1` — 20 Hz Body** | `JsBrainEngine` (Rhino ES6), `JsTaskQueue`, `BotVisionScanner`, `NavComputeApi`, `ModdedInspectorService`, `AgentStateService`, `WorldMapService`, SVC Plugin + optional `minefriend-tts` | `<1 ms/tick` execution, autonomous reflexes (`body_reflexes.js`), 1 Hz drives (`living-mind`), spatial queries (`query_world`), crash-safe persistence (`AtomicFileStore`), and 3D proximity audio. |

### Single-Loop vs. Optional 3-Role Split (`Sensory` + `Brain` + on-demand `Coder`)

* **Single Loop (default):** One MCP loop using the default cursor handles voice, chat, events, memory, and JS engineering sequentially — simplest setup and zero duplicate overhead.
* **Optional 3-Role Split (for hosts with parallel subagents):**
  * **`Sensory` (`diff_cursor="sensory"`):** Lightweight, fast model handling voice/chat, `behavior_notice`, `internal_signal`, and social awareness with rapid 3D voice replies.
  * **`Brain` (`diff_cursor="brain"`):** Planner & memory coordinator handling `internal_signal`, `queue_completed` (only when a task batch finishes, avoiding noisy intermediate wakeups), `task_failed`, `task_stalled`, and existing skill orchestration without filling its context with raw JS code.
  * **`Coder` (on-demand, `diff_cursor="coder"` or invoked subagent):** Strong coding model summoned **only** when a new JS skill is needed or an existing script fails (`missing_skill`, `script_error`, `task_failed`). It validates via `dry_run=true`, hot-reloads the module, notifies `brain`, and sleeps again — keeping planner context clean while consuming zero idle quota.
  * **Strict Signal Routing:** `EventBusQueue` filters `internal_signal` by `data.target` (`sensory` | `brain` | `coder` | `all`), preventing any role from waking itself with its own outgoing messages.

### *Tabula Rasa* Evolution

![Tabula Rasa Evolution Storyboard](docs/images/tabula-rasa-journey.png)

1. **`01` — Boot Clean:** Spawns in a fresh world with `tabula_rasa` (no hardcoded recipes or vanilla routines) and begins observing.
2. **`02` — Probe & Discover:** Inspects unfamiliar blocks, containers, tags, capabilities, and modded machines with `inspect_modded_content` causal probes.
3. **`03` — Author & Validate:** Writes reusable Rhino JS modules, checks them with `dry_run=true`, and hot-reloads them live.
4. **`04` — Emergent Autonomy:** Composes its own reusable skills, maintains persistent memory, and interacts naturally over 3D proximity voice.

---

## Performance & Quota Efficiency

### 20 Hz Server Tick Execution Budget

Every companion runs inside strict per-tick and cold-start execution budgets with round-robin fairness (`ServerCompanionManager`), keeping dedicated servers locked at **20 TPS**:

```mermaid
xychart-beta
    title "Per-Tick Execution Budget vs. 20 TPS Ceiling (ms)"
    x-axis ["Typical JS Skill", "Vision/Scan Slice", "Steady-State Cap", "20 TPS Ceiling"]
    y-axis "Milliseconds (ms)" 0 --> 55
    bar [1, 3, 28, 50]
```

* Cold-start JS compilation gets a single `150 ms` allowance on tick 1, then drops immediately to the `28 ms` steady-state hard limit (`QueryTimeoutError` pops runaway tasks cleanly instead of wedging the server).
* Time-sliced spatial scans keep sustained macro skills well under `1 ms/tick`.

### LLM Wakeup Efficiency: Macro Skills + `queue_completed`

Pushing repetitive spatial loops into self-contained JS skills and subscribing `Brain` to `queue_completed` instead of every intermediate `task_completed` cuts LLM wakeups dramatically during long autonomous sessions:

```mermaid
xychart-beta
    title "LLM Wakeups in a 40-min Autonomous Session (Lower is Better)"
    x-axis ["Per-Step Micromanagement", "Macro JS + queue_completed"]
    y-axis "Brain Wakeups" 0 --> 160
    bar [140, 18]
```

Combined with per-cursor incremental `state_diff` deduplication (omitting unchanged `skill_names`, `active_params`, and zero motion), subscription quota stays lean even during multi-hour sessions.

### Reliability & Security Guardrails
* **Rhino Sandbox Hardening:** `ClassShutter` allowlist, interpreted mode `-1` (predictable hot-reload with zero classloader leaks), and `MEMORY_GUARD_JS` bounds on `String.repeat`, `padStart`/`padEnd`, `Array.join`, `Array`/`new Array`, `Array.from`, and sparse `Array.fill`.
* **Safe Hot-Reload:** `dry_run=true` syntax validation without touching disk, live runtime preservation on compile errors, and 10-second automatic rollback for broken JS edits.
* **Transport & Identity Security:** Loopback-only default bind, Bearer token auth (`Authorization: Bearer` + auto-read in `McpStdioBridge` on loopback), canonical `Origin` & duplicate-`Host` rejection (`403`), session-bound companion isolation, `allow_slash_commands: false` default, and PNG IHDR validation (`64x64` / `64x32`) on `design_skin`.
* **Crash-Safe Persistence:** `AtomicFileStore` (`.tmp` + `ATOMIC_MOVE` + `.bak`) for memory, configs, and `world_map.json`; bounded `autoRespawnAfterSec` with `auto_respawn_halted` circuit breaker and `LocationalAudioChannel` 3D voice at the death spot.
* **Test Suite:** **64 automated unit tests** (`56` in `:common:test` + `8` in `:tts:test`).

---

## The 10 MCP Tools

Every tool accepts optional `companion` and `auth_token` parameters for multi-companion servers:

| Tool | Purpose |
| :--- | :--- |
| `wait_for_event` | Primary non-destructive blocking loop with per-cursor `diff_cursor`, `event_types` filter, `state_diff` (incl. `motion` proprioception), `voice_utterance` (`wav_path` + `AudioContent`), `queue_completed`, target-routed `internal_signal`, `friend_built{bbox}`, `server_message`, and compact `cognitive_bottleneck` |
| `get_world_snapshot` | Full status: presence, vitals, inventory, active JS branch, `nearby_companions`, `overhead_status`, `world_map_summary`, voice readiness, and 32 m look raycast |
| `query_world` | Strictly **read-only** on-demand spatial queries (`queries/*.js` or `inline_js`, `25–150 ms` hard budget) with access to `sensors`, `nav`, `recipes`, and read-only `map`/`peers`/`wm` — zero body interruption |
| `design_skin` | Generate or hot-swap custom `64x64` Minecraft skins live in-game (PNG IHDR validation & shape bounds) |
| `activate_behavior` | Switch `behaviors/kernel`, `skills/*.js`, or `projects/*.js`, manage the 20 Hz task queue (`enqueue`/`replace_queue`/`clear_queue`), hot-update `params` (`set_params`), or pause/resume |
| `manage_scripts` | Read, write (with `dry_run=true` validation), delete, and selectively hot-reload `skills/`, `queries/`, `projects/`, `motor/`, `cognition/`, `mechanics/`, `behaviors/`, plus Skill Packs (`list_packs`, `install_pack`, `reset_tabula_rasa`) |
| `send_chat_and_gesture` | Speak aloud in 3D voice (`voice_text`), send chat (`text`, `/`-commands disabled by default), message peer companions (`to` + `payload`), perform non-interrupting `gesture`s, and record `voice_transcript` |
| `inspect_modded_content` | Inspect blocks/NBT/Capabilities (`per_side_tanks`), run causal probes (`probe_block_interaction`, `probe_entity_interaction` with `sneak`, `after_ticks`, `capabilities_diff`, `sounds_heard`), inspect/click open GUIs (`merchant_offers`, `Slot.mayPlace`, `componentsJson`), and search `RecipeManager` |
| `manage_memory` | Read/update PIANO AgentState (`WM`, `mood`/`relationship`, `STM`, `LTM`, `diary.md`, ranked/deferred `self_goals`), emit target-routed cross-loop signals (`emit_signal`), and manage `world_map` zones/POIs (incl. `shared` team layer) |
| `manage_connection` | Authenticate, list companions, set custom overhead status, `join_world` / `respawn_companion` / `leave_world`, toggle `auto_rejoin_on_server_start`, connect standalone client, and configure SVC/TTS |

---

## Quick Start

### 1. Install the Mod JARs
Download the latest release artifacts from [**Releases (`v3.6.1`)**](https://github.com/Aki-shin/mine-friend/releases/latest):
* **NeoForge `1.21.1`:** `minefriend-neoforge-1.21.1-3.6.1.jar` (Singleplayer, LAN, or headless Dedicated Server)
* **Fabric `1.21.1`:** `minefriend-fabric-1.21.1-3.6.1.jar` (no `fabric-api` required)
* **Optional 3D Voice:** install [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) + `minefriend-tts-1.21.1-3.6.1.jar` (universal for NeoForge & Fabric)

### 2. Connect Your MCP Client

#### Option A: Direct Streamable HTTP (Recommended)
Once the game or server is running, MineFriend serves MCP at `http://127.0.0.1:25580/mcp`:

```json
{
  "mcpServers": {
    "mine-friend": {
      "url": "http://127.0.0.1:25580/mcp"
    }
  }
}
```

**Claude Code:**
```bash
claude mcp add --transport http mine-friend http://127.0.0.1:25580/mcp
```

#### Option B: Pure-JDK `stdio` Bridge (Bundled in the Same JAR)
For MCP clients that require `stdio` transport (auto-reads loopback Bearer token, handles offline discovery before Minecraft launches, and auto-reinitializes on `404`):

```json
{
  "mcpServers": {
    "mine-friend": {
      "command": "<path-to-java-21>",
      "args": [
        "-Dfile.encoding=UTF-8",
        "-jar",
        "<path-to-minefriend-jar>"
      ]
    }
  }
}
```

### 3. Optional: Local Offline Piper TTS
Create `mine-friend/tts/config.json` (or per-companion `mine-friend/companions/<nick>/tts/config.json`):

```json
{
  "provider": "command",
  "command": ["<path-to-piper>", "--model", "<path-to-voice.onnx>", "--output-raw"],
  "voice": "en_US-lessac-medium",
  "commandOutputFormat": "pcm16_22050",
  "interruptOnNewSpeech": false
}
```

### 4. Spawn Your Companion & Optional Skill Packs
Call `manage_connection(action="join_world", companion_name="Nova", brain_profile="tabula_rasa", slim_arms=true)`.
Optionally install curated packs via `manage_scripts(action="install_pack", pack="...")`:
* **`living-mind`** — mod-agnostic 1 Hz drives (`curiosity`, `boredom`, `autonomy`, `social_affinity`), `curiosity_spark`, and `boredom_impulse`.
* **`vanilla-survival`** — optional starter library of vanilla skills if you don't want to start from pure `tabula_rasa`.

### 5. Building from Source (Java 21)
```bash
# Linux / macOS
./gradlew build

# Windows (PowerShell — auto-detects PolyMC portable JDK 21 or JAVA_HOME)
powershell -ExecutionPolicy Bypass -File .\build-mod.ps1 build
```

Built JARs appear in `dist/` after all **64 unit tests** (`:common:test` + `:tts:test`) pass.

---

## Project Structure

```text
mine-friend/
├── common/         # Shared core: MCP server, Rhino 20 Hz engine, EventBus, perception, SVC plugin, tests
├── fabric/         # Fabric 1.21.1 loader entrypoint (zero fabric-api dependency)
├── neoforge/       # NeoForge 1.21.1 loader entrypoint & dedicated server hooks
├── tts/            # Optional universal offline 3D TTS addon (command / loopback HTTP) + tests
├── libs/           # Bundled shaded Rhino runtime
├── docs/images/    # README visual assets
└── .agents/skills/ # Companion personality & loop skill definition (SKILL.md)
```

---

## License

Released under the [MIT License](LICENSE).
