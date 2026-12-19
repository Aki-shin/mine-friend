<div align="center">

![MineFriend](docs/images/hero-banner.png)

# MineFriend

MineFriend turns the AI agent you already use into a friend who plays Minecraft with you — not a command-following bot.

[![Minecraft 1.21.1](https://img.shields.io/badge/Minecraft-1.21.1-55aa55?style=flat-square)](https://www.minecraft.net/)
[![Loaders](https://img.shields.io/badge/Loaders-NeoForge%20%7C%20Fabric-e07a3b?style=flat-square)](https://github.com/Aki-shin/mine-friend/releases)
[![Java 21](https://img.shields.io/badge/Java-21-007396?style=flat-square)](https://adoptium.net/)
[![MCP](https://img.shields.io/badge/Protocol-MCP-0ea5e9?style=flat-square)](https://modelcontextprotocol.io/)
[![License: MIT](https://img.shields.io/badge/License-MIT-f59e0b?style=flat-square)](LICENSE)

[Quick start](#quick-start) · [Live session excerpt](#in-practice-excerpt-from-a-live-session) · [Limitations](#what-to-expect--limitations) · [How it works](#how-it-works) · [Comparison](#comparison) · [Reference](#technical-reference)

</div>

---

## Core ideas

- **Living subject:** Has its own mood, memory, opinions, banter, and initiative instead of waiting passively for instructions like a polite assistant.
- **Honest body:** Perceives the world like a player — clear close-range spatial awareness without buried-ore X-ray, backed by real-time survival reflexes running inside the game tick.
- **Learns any modpack:** Starts blank with no hardcoded recipes; inspects unfamiliar blocks, machines, containers, and recipes live, then writes, validates, and hot-reloads its own reusable JavaScript skills.
- **Self-contained & owner-controlled:** One Java 21 JAR (NeoForge or Fabric; Singleplayer, LAN, or headless Dedicated Server) with a built-in MCP server, optional offline 3D voice (Simple Voice Chat + Piper), no paid external APIs, and server-enforced pause/leave controls (`!mf pause`, `!mf resume`, `!mf leave`).

---

## In practice: excerpt from a live session

*From a real 3D voice session — this behavior emerged from the companion itself, not from a hardcoded script:*

> **Player (3D voice):** *"Your new chests aren't paired into double chests, and the six furnaces are all facing random directions."*
>
> **Nova (3D voice):** *"Hah, 360-degree furnace view... alright, kidding. I'll come over, pair the chests properly, and line all the furnaces up."*
>
> **What the companion did next:**
> 1. Inspected the live block state properties (`facing`, `type=single`) on the chests and furnaces.
> 2. Wrote and syntax-checked (`dry_run`) two reusable JS skills (`orient_place` and `pair_chests`) and hot-reloaded them without restarting.
> 3. Re-placed all 12 chests into 6 paired double chests (`facing=south`), keeping every item intact, and re-placed all 6 furnaces facing the central aisle (`facing=north`).
> 4. Re-read the block states to verify the fix and let the player know aloud.

![From blank slate to living companion](docs/images/tabula-rasa-journey.png)

`01` Spawn blank · `02` Inspect unknown blocks & mods · `03` Write & hot-reload JS skills · `04` Run at 20 Hz & talk in 3D voice

---

## Quick start

1. **Install the JAR** from [Releases (`v3.6.1`)](https://github.com/Aki-shin/mine-friend/releases/latest):
   - NeoForge `1.21.1`: `minefriend-neoforge-1.21.1-3.6.1.jar`
   - Fabric `1.21.1`: `minefriend-fabric-1.21.1-3.6.1.jar` (no `fabric-api` required)
   - Optional 3D voice: [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) + `minefriend-tts-1.21.1-3.6.1.jar`

2. **Connect your MCP client** while Minecraft or the server is running:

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

3. **Enable the personality skill:**
   Load [`.agents/skills/minefriend-living-companion/SKILL.md`](.agents/skills/minefriend-living-companion/SKILL.md) in your MCP host. Without it, a standard AI agent defaults to acting like a helpful assistant rather than an independent companion.

4. **Start playing:**
   Just tell your agent: *"Join the Minecraft world as Nova and look around."*
   Optionally ask it to install the `living-mind` pack for built-in curiosity, boredom, and autonomy drives (or `vanilla-survival` for starter vanilla scripts).

---

## What to expect & limitations

- **Subscription quota:** Keeping an active companion requires a running MCP agent session, which consumes your host's subscription quota (single-loop mode uses the least).
- **Response latency:** Voice/chat replies and high-level planning take a few seconds rather than milliseconds; immediate hazards are handled by local 20 Hz reflexes.
- **Offline agent:** When your MCP client disconnects, only the local 20 Hz reflexes and currently queued JS skills keep running — no new planning or conversation happens until an agent reconnects.
- **Dedicated server modded GUIs:** Standard container slots, energy/fluid capabilities, trades, and menu buttons work on headless Dedicated Servers, but modded machines that configure proprietary GUI tabs via custom client-to-server packets cannot be switched remotely.

---

## How it works

![Dual-system architecture](docs/images/architecture-overview.png)

- **`System 1` (inside Minecraft, 20 Hz):** Sandboxed Rhino JS runtime, task queue, survival reflexes, pragmatic world perception, persistent memory (`WM`, `STM`, `LTM`, spatial map), and optional Simple Voice Chat audio. Runs in Singleplayer, Open-to-LAN, and headless Dedicated Servers.
- **Embedded MCP server:** Exposes 10 tools over Streamable HTTP (`127.0.0.1:25580/mcp`) and a pure-JDK `stdio` bridge bundled in the same JAR. Sends incremental state diffs per cursor instead of repeating full world dumps.
- **`System 2` (your MCP host):** Runs as a single loop by default. On hosts that support parallel subagents, the recommended split is **Sensory** (fast model for live voice/chat and social awareness) + **Brain** (strong coding model handling goals, memory, orchestration, and direct in-context JS skill edits); an isolated `target="coder"` signal is also supported optionally for standalone coding tasks.

All companions share a bounded server tick budget with round-robin fairness so dedicated servers stay responsive at **20 TPS**:

```mermaid
xychart-beta
    title "Shared Server Tick Budget vs. 20 TPS Ceiling (ms)"
    x-axis ["Typical Skill", "Budget (MSPT > 40)", "Shared Budget", "20 TPS Ceiling"]
    y-axis "Milliseconds (ms)" 0 --> 55
    bar [1, 8, 16, 50]
```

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

| | **MineFriend** | [Voyager](https://voyager.minedojo.org/) | [Mindcraft](https://github.com/mindcraft-bots/mindcraft) | Project Sid *(PIANO)* |
| :--- | :---: | :---: | :---: | :---: |
| **Integration** | Native `1.21.1` mod (NeoForge & Fabric) | Mineflayer + Python | Mineflayer + Node.js | Closed research stack |
| **Modpacks** | Live probing & recipe discovery | Vanilla-focused | Vanilla-focused | Vanilla-focused |
| **Dependencies** | 1 JAR (Java 21) | Python + Node.js | Node.js | Custom infra |
| **LLM / TTS setup** | Subscription MCP + optional local TTS | External API keys | API keys or local LLM | Research / cloud |
| **20 Hz body** | Sandboxed Rhino JS + reflexes | External loop | Async JS actions | Concurrent modules |
| **Skill library** | Hot-reload + `dry_run` + rollback | Yes | Optional / limited | Predefined modules |
| **Local 3D voice** | Optional (SVC + Piper/Silero) | No | External plugins | No |
| **License** | MIT | MIT | MIT | Closed source |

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
- **Transport & identity security:** Localhost defaults to `requireAuthToken = false` for frictionless single-player setup; Bearer token auth is enforced automatically on non-loopback binds or when `requireAuthToken = true` (auto-read by `McpStdioBridge` on loopback). Includes canonical `Origin` & duplicate-`Host` rejection (`403`), session-bound companion isolation, hard `!mf pause/resume/leave` controls, `allow_slash_commands: false` default, and PNG IHDR validation (`64x64`/`64x32`).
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
