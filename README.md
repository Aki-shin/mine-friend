<div align="center">

![MineFriend — Autonomous Tabula Rasa AI Companion for Minecraft 1.21.1](docs/images/hero-banner.png)

# MineFriend

**A self-contained, *Tabula Rasa* AI companion mod for Minecraft `1.21.1` (NeoForge & Fabric) with a dual-system brain (`System 1` + `System 2`), an embedded MCP server, and local 3D voice — zero paid external APIs.**

[![Minecraft 1.21.1](https://img.shields.io/badge/Minecraft-1.21.1-55aa55?style=flat-square)](https://www.minecraft.net/)
[![Loaders](https://img.shields.io/badge/Loaders-NeoForge%20%7C%20Fabric-e07a3b?style=flat-square)](https://github.com/Aki-shin/mine-friend/releases)
[![Java 21](https://img.shields.io/badge/Java-21-007396?style=flat-square)](https://adoptium.net/)
[![MCP](https://img.shields.io/badge/Protocol-MCP%20Streamable%20HTTP%20%26%20Stdio-0ea5e9?style=flat-square)](https://modelcontextprotocol.io/)
[![Zero Paid APIs](https://img.shields.io/badge/Paid%20APIs-None%20(Subscription%20MCP%20%2B%20Local%20TTS)-8b5cf6?style=flat-square)](#subscription-mcp-first-zero-paid-external-apis)
[![License: MIT](https://img.shields.io/badge/License-MIT-f59e0b?style=flat-square)](LICENSE)

[**Download Release**](https://github.com/Aki-shin/mine-friend/releases/latest) · [**Architecture**](#-system-architecture) · [**Performance**](#-performance-tick-budget--quota-efficiency) · [**MCP Tools**](#-the-10-mcp-tools) · [**Quick Start**](#-quick-start)

</div>

---

## Why MineFriend Exists

Most Minecraft "AI bots" fall into one of two traps:

- **Hardcoded automation scripts** that know vanilla blocks by ID, break the moment you install a modpack, and have zero personality.
- **Chatty LLM wrappers** running over external Python/Node bridges that burn paid API tokens on every tick, lag behind real-time hazards, and behave like servile customer-support assistants (*"How can I help you today?"*).

**MineFriend** takes a fundamentally different engineering approach. The mod embeds a **20 Hz sandboxed Rhino JS body (`System 1`)** and a **native Model Context Protocol (MCP) server** directly inside Minecraft. Your existing subscription AI host (**Antigravity**, **Claude Code**, **Codex**, or any MCP client) acts as the high-level mind (**`System 2`**) — writing, validating, and hot-reloading the companion's own JavaScript skills in real time.

### Founding Ideas

#### 1. Living Subject, Not a Servile Assistant
A friend is not a macro tool waiting for slash commands. Paired with the optional **`living-mind`** addon and the companion skill profile ([`.agents/skills/minefriend-living-companion/SKILL.md`](.agents/skills/minefriend-living-companion/SKILL.md)), MineFriend gives companions:
- **Independent drives** (`curiosity`, `boredom`, `autonomy`, `social_affinity`), bounded `mood`, and `relationship` state in `WM`.
- **Their own voice & opinions** — disagreeing, teasing, reacting to genuine novelty, and **habituating** instead of fixating on repeated quirks.
- **Co-sleep & social awareness** — calling you over via 3D voice when night won't skip in multiplayer, narrating real work milestones, and commenting aloud instead of silently walking away.
- **Strict pause obedience** — `!mf pause` / `!mf resume` / `!mf leave` are enforced at the Java engine boundary, never overridable by LLM prompts.

#### 2. *Tabula Rasa* & Anti-Hardcode (Mod-Agnostic by Design)
Every new companion boots in **`tabula_rasa`**: a clean 20 Hz kernel (`behaviors/kernel.js`, `behaviors/body_reflexes.js`, `cognition/pipeline.js`) with **zero hardcoded vanilla recipes, block IDs, or mob logic**.
- **Discover unknown mods live:** Inspect `BlockState`, NBT, cross-platform energy/fluid `Capabilities` (`per_side_tanks`), `merchant_offers`, `#tags`, `componentsJson`, and live `RecipeManager` entries (including modded `raw_recipe_json`).
- **Causal interaction probing:** `probe_block_interaction` and `probe_entity_interaction` test real clicks (`main`/`off`, `sneak`, `after_ticks` `0..40`) and return SHA-256 NBT deltas, `capabilities_diff`, container changes, and `sounds_heard`.
- **Self-authored skills with `dry_run`:** Companions write their own Rhino JS modules under `skills/`, `projects/`, `queries/`, `motor/`, `cognition/`, and `mechanics/`, syntax-validate via `manage_scripts(dry_run=true)`, and selectively hot-reload with **zero body reset** and **10-second automatic rollback** on crash.

#### 3. Subscription MCP-First, Zero Paid External APIs
No OpenAI API keys. No ElevenLabs billing. No Python daemons. No Node.js bridges. No Baritone dependency.
- **Single self-contained JAR** works in Singleplayer, Open-to-LAN, and **headless Dedicated Servers**.
- **Built for subscription MCP hosts** (Antigravity, Claude Code, Codex, and compatible clients) via direct **Streamable HTTP** (`http://127.0.0.1:25580/mcp`) or a **pure-JDK virtual-thread `stdio` bridge** bundled inside the exact same JAR.
- **100% local offline 3D voice** via the optional [`minefriend-tts`](tts/) addon + **Simple Voice Chat** (e.g., local **Piper** or **Silero** CLI, or loopback HTTP TTS), including **3D positional voice at the death spot** while awaiting respawn.

#### 4. Pragmatic Perception
Pure "blindfolded human simulation" wastes enormous LLM quota on bots getting stuck behind a single dirt block, while naive X-ray scanning ruins survival immersion. MineFriend enforces a deliberate, engineered balance:
- **Direct close-range orientation (`<= 12m` `getBlockId`/`getFluidAt`, `<= 8m` `inspectBlock`), `NavComputeApi`, and direct `friend.pos`/`distance`/`bearing`/`is_alive`** work without false `"occluded"` blind spots.
- **Exposed-face filtering (`hasExposedFaceLoaded` / neighbor-only `isBlockExposed`)** on `scanBlocks`, `scanSurfaceBlocks` (`yStart = min - 8` under tall canopies), `scanBlockEntities`, and `scanDistinctBlocks` — no seeing buried ores or sealed dungeon chests through solid walls.
- **Strict visual LOS** protects event anti-spam (`hostile_noticed`, `novel_block_seen`, `item_received`, `friend_state_changed`, `friend_built`) and gates friend action telemetry (`friend.visible`: health, held items, flying, `looking_at_me`).

---

## Advantages at a Glance

| Capability | **MineFriend `v3.6.1`** | Scripted Bots (Baritone / Mineflayer) | API-Key LLM Wrappers |
| :--- | :---: | :---: | :---: |
| **Modpack Compatibility** | Mod-agnostic probes, NBT/Capabilities, live `RecipeManager` | Hardcoded vanilla assumptions | Mostly vanilla scripts |
| **Runtime Dependencies** | **1 JAR** (pure Java 21; Fabric needs no `fabric-api`) | Extra runtimes / client hooks | Python / Node.js + external daemons |
| **Ongoing API Cost** | **\$0 extra** (subscription MCP host + local Piper TTS) | \$0 | Per-token LLM + cloud TTS bills |
| **20 Hz Real-Time Reflexes** | **Yes** (`<1 ms` JS tick, hard-capped, sandboxed) | Pathfinding only | High-latency HTTP round-trips |
| **Self-Modifying Skills** | **Yes** (`dry_run`, selective hot-reload, 10s rollback) | Manual coding | Limited / fragile eval |
| **3D Proximity Voice (SVC)** | **Yes** (local Piper/Silero + death-location voice) | No | Usually paid cloud TTS |
| **Multi-Companion Support** | **Yes** (isolated workspaces, round-robin tick budget) | Usually single-bot | Usually single-bot |
| **Personality & Initiative** | **Yes** (`living-mind` drives, mood, opinions, co-sleep) | None | Usually assistant-toned |

---

## System Architecture

![MineFriend Dual-System Architecture](docs/images/architecture-overview.png)

### Component Topology (`System 1` + `System 2`)

```mermaid
flowchart LR
    subgraph SYS2["System 2 — External Subscription MCP Host"]
        HOST["Antigravity / Claude Code / Codex\n(Single Loop or Sensory + Brain Split)"]
    end

    subgraph TRANSPORT["Embedded Transport (Zero Extra Runtimes)"]
        HTTP["Streamable HTTP\n127.0.0.1:25580/mcp\nBearer Auth & Origin Guard"]
        STDIO["McpStdioBridge\nPure JDK 21 Virtual Threads"]
    end

    subgraph CORE["Embedded MCP Server & Event Core"]
        TOOLS["10 MCP Tools\n(McpToolSchemaRegistry)"]
        BUS["EventBusQueue\n256-slot buffer · target-aware cursors\npriority eviction · critical TTL"]
        DIFF["StateDiffTracker\nIncremental delta + motion proprioception"]
    end

    subgraph SYS1["System 1 — 20 Hz Server-Side Body"]
        RHINO["JsBrainEngine (Rhino ES6)\nClassShutter · MEMORY_GUARD_JS\ndry_run · 10s auto-rollback"]
        QUEUE["JsTaskQueue\n20 Hz task chains · queue_completed"]
        REFLEX["body_reflexes.js + living-mind\n1 Hz cognition & survival reflexes"]
        WORLD["BotVisionScanner + NavComputeApi\nModdedInspectorService + Capabilities"]
        MEM["PIANO AgentState + WorldMapService\nAtomicFileStore (.tmp + .bak)"]
        VOICE["Simple Voice Chat Plugin\n+ Optional minefriend-tts (Piper/Silero)"]
    end

    HOST <--> HTTP
    HOST <--> STDIO
    STDIO <--> HTTP
    HTTP <--> TOOLS
    TOOLS <--> BUS
    TOOLS <--> DIFF
    TOOLS <--> RHINO
    TOOLS <--> WORLD
    TOOLS <--> MEM
    RHINO <--> QUEUE
    RHINO <--> REFLEX
    QUEUE --> BUS
    WORLD --> BUS
    VOICE <--> BUS
    REFLEX --> VOICE
```

### Dual-Loop Reactive Flow (Optional `Sensory` + `Brain` Split)

For MCP hosts that support parallel subagents, MineFriend's non-destructive cursor system and **target-aware `internal_signal` routing** (`target="sensory" | "brain" | "all"`) prevent self-wakeup loops and keep conversation snappy while heavy JS engineering happens in parallel:

```mermaid
sequenceDiagram
    actor Player as Player (3D Voice)
    participant SVC as Simple Voice Chat / TTS
    participant Bus as EventBusQueue
    participant Sensory as Sensory Loop (fast model)
    participant Brain as Brain Loop (coding model)
    participant Body as 20 Hz Rhino Body

    Player->>SVC: Speaks near companion
    SVC->>Bus: voice_utterance (wav_path + AudioContent)
    Bus->>Sensory: wakes cursor="sensory"
    Sensory->>SVC: Quick 3D Piper reply (voice-only, zero chat spam)
    Sensory->>Bus: emit_signal(target="brain", kind="task_request")
    Bus->>Brain: wakes cursor="brain" (isolated from sensory signals)
    Brain->>Body: manage_scripts(dry_run=true -> write macro JS skill)
    Brain->>Body: activate_behavior(enqueue / switch_module)
    Note over Body: Runs autonomously at 20 Hz (<1 ms/tick)<br/>Zero intermediate LLM wakeups
    Body->>Bus: queue_completed (only when remaining == 0)
    Bus->>Brain: wakes cursor="brain"
    Brain->>Bus: emit_signal(target="sensory", kind="brain_update")
    Bus->>Sensory: wakes cursor="sensory"
    Sensory->>SVC: Narrates milestone aloud in character
```

> **Note:** A **single reactive loop** (default `diff_cursor`) is fully supported and recommended for hosts without subagents — it handles speech, events, mood, and scripting sequentially with zero duplicate quota overhead.

### *Tabula Rasa* Evolution in Action

![Tabula Rasa Evolution Storyboard](docs/images/tabula-rasa-journey.png)

1. **`01` — Boot Clean:** Spawns on a fresh world with `tabula_rasa` (no hardcoded recipes or vanilla scripts) and starts observing its surroundings.
2. **`02` — Probe & Learn:** Inspects unfamiliar blocks, containers, tags, capabilities, and modded machines with `inspect_modded_content` causal probes.
3. **`03` — Author & Validate:** Writes reusable Rhino JS modules (`skills/*.js`, `projects/*.js`), checks them with `dry_run=true`, and hot-reloads them live.
4. **`04` — Thrive Together:** Chains autonomous macro skills (clearing forests, leveling terrain, planting groves, lighting bases, managing chests, co-sleeping) while talking naturally over 3D proximity voice.

---

## Performance, Tick Budget & Quota Efficiency

### 20 Hz Server Tick Latency Budget

Every companion runs inside strict per-tick and cold-start execution budgets with round-robin fairness (`ServerCompanionManager`), keeping dedicated servers locked at **20 TPS**:

```mermaid
xychart-beta
    title "Per-Tick Execution Budget vs. 20 TPS Ceiling (ms)"
    x-axis ["Typical JS Skill", "Vision/Scan Slice", "Steady-State Cap", "20 TPS Ceiling"]
    y-axis "Milliseconds (ms)" 0 --> 55
    bar [1, 3, 28, 50]
```

* Cold-start JS compilation gets a single `150 ms` allowance on tick 1, then drops immediately to the `28 ms` steady-state hard limit (`QueryTimeoutError` pops runaway tasks cleanly instead of wedging the server).
* Real-world island macros (`level_island.js`, `clear_treetops.js`, `plant_grove.js`) routinely sustain **`0.02–0.4 ms/tick`** using time-sliced scans (`<= 4 ms` guard).

### LLM Wakeup Efficiency: Macro Skills + `queue_completed`

By pushing repetitive regional loops (`scan → nav → act → pickup → repeat`) into self-contained JS skills and subscribing `Brain` to `queue_completed` rather than intermediate `task_completed` events, LLM wakeups drop dramatically during long autonomous sessions:

```mermaid
xychart-beta
    title "LLM Wakeups in a 40-min Autonomous Island Session (Lower is Better)"
    x-axis ["Per-Step Micromanagement", "Macro JS + queue_completed"]
    y-axis "Brain Wakeups" 0 --> 160
    bar [140, 18]
```

Combined with per-cursor incremental `state_diff` deduplication (omitting unchanged `skill_names`, `active_params`, and zero motion), subscription quota stays lean even during multi-hour sessions.

### Reliability & Security Guardrails
- **Rhino Sandbox Hardening:** `ClassShutter` allowlist, interpreted mode `-1` (predictable hot-reload with zero classloader leaks), and `MEMORY_GUARD_JS` bounds on `String.repeat`, `padStart`/`padEnd`, `Array.join`, `Array`/`new Array`, `Array.from`, and sparse `Array.fill`.
- **Safe Hot-Reload:** `dry_run=true` syntax checks without touching disk, live runtime preservation on compile errors, and 10-second automatic rollback for broken JS edits.
- **Transport & Identity Security:** Loopback-only default bind, Bearer token auth (`Authorization: Bearer` + auto-read in `McpStdioBridge` on loopback), canonical `Origin` & duplicate-`Host` rejection (`403`), session-bound companion isolation, hard `allow_slash_commands: false` default, and PNG IHDR validation (`64x64` / `64x32`) on `design_skin`.
- **Crash-Safe Persistence:** `AtomicFileStore` (`.tmp` + `ATOMIC_MOVE` + `.bak`) for memory, configs, and `world_map.json`; bounded `autoRespawnAfterSec` with `auto_respawn_halted` circuit breaker and `LocationalAudioChannel` 3D voice at the death position.
- **Test Suite:** **64 automated unit tests** (`56` in `:common:test` covering Rhino sandbox, memory guards, event routing, `queue_completed`, `StateDiffTracker`, pathfinding, security policies + `8` in `:tts:test` covering WAV safety, Russian numeral normalization, URL/redirect guards, and overlay config merging).

---

## The 10 MCP Tools

Every tool accepts optional `companion` and `auth_token` parameters for multi-companion servers:

| Tool | Purpose |
| :--- | :--- |
| `wait_for_event` | Primary non-destructive blocking loop with per-cursor `diff_cursor`, `event_types` filter, `state_diff` (incl. `motion` proprioception), `voice_utterance` (`wav_path` + `AudioContent`), `queue_completed`, `internal_signal` (target-routed), `friend_built{bbox}`, `server_message`, and compact `cognitive_bottleneck` |
| `get_world_snapshot` | Full status: presence, vitals, inventory, active JS branch, `nearby_companions`, `overhead_status`, `world_map_summary`, voice readiness, and 32 m look raycast |
| `query_world` | Strictly **read-only** on-demand spatial queries (`queries/*.js` or `inline_js`, `25–150 ms` hard budget) with access to `sensors`, `nav`, `recipes`, and read-only `map`/`peers`/`wm` — zero body interruption |
| `design_skin` | Generate or hot-swap custom `64x64` Minecraft skins live in-game (PNG IHDR validation & shape bounds) |
| `activate_behavior` | Switch `behaviors/kernel`, `skills/*.js`, or `projects/*.js`, manage the 20 Hz task queue (`enqueue`/`replace_queue`/`clear_queue`), hot-update `params` (`set_params`), or pause/resume |
| `manage_scripts` | Read, write (with `dry_run=true` validation), delete, and selectively hot-reload `skills/`, `queries/`, `projects/`, `motor/`, `cognition/`, `mechanics/`, `behaviors/`, plus Skill Packs (`list_packs`, `install_pack`, `reset_tabula_rasa` — `vanilla-survival`, `living-mind`) |
| `send_chat_and_gesture` | Speak aloud in 3D voice (`voice_text`), send chat (`text`, `/`-commands disabled by default), message peer companions (`to` + `payload`), perform non-interrupting `gesture`s, and record `voice_transcript` |
| `inspect_modded_content` | Inspect blocks/NBT/Capabilities (`per_side_tanks`), run causal probes (`probe_block_interaction`, `probe_entity_interaction` with `sneak`, `after_ticks`, `capabilities_diff`, `sounds_heard`), inspect/click open GUIs (`merchant_offers`, `Slot.mayPlace`, `componentsJson`), and search `RecipeManager` (3-tier exact-match bucketing) |
| `manage_memory` | Read/update PIANO AgentState (`WM`, `mood`/`relationship`, `STM`, `LTM`, `diary.md`, ranked/deferred `self_goals`), emit target-routed cross-loop signals (`emit_signal`), and manage `world_map` zones/POIs (incl. `shared` team layer) |
| `manage_connection` | Authenticate, list companions, set custom overhead status, `join_world` / `respawn_companion` / `leave_world`, toggle `auto_rejoin_on_server_start`, connect standalone client, and configure SVC/TTS |

---

## Quick Start

### 1. Install the Mod JARs
Download the latest release artifacts from [**Releases (`v3.6.1`)**](https://github.com/Aki-shin/mine-friend/releases/latest):
- **NeoForge `1.21.1`:** `minefriend-neoforge-1.21.1-3.6.1.jar` (Singleplayer, LAN, or headless Dedicated Server)
- **Fabric `1.21.1`:** `minefriend-fabric-1.21.1-3.6.1.jar` (no `fabric-api` required)
- **Optional 3D Voice:** install [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) + `minefriend-tts-1.21.1-3.6.1.jar` (universal for NeoForge & Fabric)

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
- **`living-mind`** — mod-agnostic 1 Hz drives (`curiosity`, `boredom`, `autonomy`, `social_affinity`), `curiosity_spark`, and `boredom_impulse`.
- **`vanilla-survival`** — optional starter library of vanilla skills if you don't want to start from pure `tabula_rasa`.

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
└── .agents/skills/ # Companion personality & dual-loop skill definition (SKILL.md)
```

---

## License

Released under the [MIT License](LICENSE).
