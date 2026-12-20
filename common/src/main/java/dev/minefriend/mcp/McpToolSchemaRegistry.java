package dev.minefriend.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * Defines all 10 consolidated MCP tool schemas and serializes {@code tools/list}
 * cleanly for both runtime discovery and the bundled {@code minefriend-tools-schema.json}.
 */
final class McpToolSchemaRegistry {

    private McpToolSchemaRegistry() {}

    static String serializeToolsListCompact() {
        return McpAuthAndSessionGuard.GSON.toJson(buildToolsListObject());
    }

    static JsonObject buildToolsListObject() {
        JsonArray tools = new JsonArray();

        // 1. wait_for_event
        JsonObject waitProps = new JsonObject();
        addCompanionScopeProps(waitProps);
        waitProps.add("timeout_sec", prop("integer", "Seconds to wait for voice, chat, death, or alerts (clamped by server-only mcpMaxWaitSec, default 55s; returns effective_timeout_sec when clamped)."));
        waitProps.add("diff_cursor", prop("string", "Optional cursor ID for computing incremental `state_diff` since the previous wakeup (e.g. 'sensory', 'brain', or 'default')."));
        waitProps.add("include_full_snapshot", prop("boolean", "Include full `world_snapshot` and verbose `learned_skills` catalog instead of compact diff-centric summary (default false)."));
        waitProps.add("include_audio", prop("boolean", "Include inline base64 audio blocks for recent `voice_utterance` events (capped at 2 per response; default true)."));
        waitProps.add("resync", prop("boolean", "Reset dedup baselines/hashes/pressure counters for `diff_cursor` (increments `cursor_epoch`), drain pending matching events immediately (non-blocking unless within 5s cooldown), and emit full compact `cognitive_bottleneck` + `world_summary` (with `scene` and `inventory_totals`). Always pass `resync=true` on the first call after start, rotation, or host compaction."));
        JsonObject eventTypesProp = prop("array", "Optional filter of event types (voice_utterance, voice_transcript, chat_message, server_message, peer_speech, peer_message, internal_signal, peripheral_sight, friend_state_changed, friend_action, friend_built, friend_died, fluid_contact, hostile_noticed, item_received, novel_block_seen, internal_pulse, curiosity_spark, boredom_impulse, self_goal_ready, memory_consolidation_suggested, core_file_diverged, task_completed, queue_completed, task_failed, task_stalled, queue_dropped, auto_respawned, auto_respawn_halted, autonomous_impulse, missing_skill, goal_completed, goal_failed, companion_died, action_stalled, uncollected_drops, field_stations_left, peer_sleeping, friend_activity_changed, ltm_place_entered, behavior_notice, damage_taken, script_error, brain_paused, brain_resumed, game_mode_changed, world_joined, world_left).");
        JsonObject strItem = new JsonObject();
        strItem.addProperty("type", "string");
        eventTypesProp.add("items", strItem);
        waitProps.add("event_types", eventTypesProp);
        tools.add(toolDef(
                "wait_for_event",
                "Primary reactive loop (blocking long-poll). Returns fresh events (`events` array with voice `wav_path` + `AudioContent`), compact `state_diff` for `diff_cursor`, incremental `cognitive_bottleneck` (deduped per cursor with `resync=true` / `cursor_epoch`), concise `world_summary` or `status_summary`, and optional `context_pressure` rotation hint.",
                waitProps,
                List.of()
        ));

        // 2. get_world_snapshot
        JsonObject snapProps = new JsonObject();
        addCompanionScopeProps(snapProps);
        snapProps.add("entity_radius", prop("integer", "Scan radius for mobs/players/drops (default 24)."));
        snapProps.add("block_radius", prop("integer", "Scan radius for containers/ores/machines (default 10)."));
        JsonObject sectionsProp = prop("array", "Optional subset of snapshot sections to include (default compact set: core, scene, entities, blocks, bottleneck, skills_index, voice, map; omits verbose learned_skills and available_*).");
        sectionsProp.add("items", enumProp("string", "Snapshot section name.",
                List.of("core", "scene", "entities", "blocks", "bottleneck", "skills_index", "learned_skills", "queries", "voice", "map", "brain_full", "activity_full", "all")));
        snapProps.add("sections", sectionsProp);
        snapProps.add("diff_cursor", prop("string", "Optional cursor ID to seed dedup baseline/hashes strictly for the emitted sections, return `cursor_epoch`, and charge snapshot bytes toward `context_pressure`."));
        snapProps.add("resync", prop("boolean", "When `diff_cursor` is set, clear cursor dedup & pressure state before seeding (default false)."));
        tools.add(toolDef(
                "get_world_snapshot",
                "Get compact-by-default status of presence, inventory, active 20Hz JS behavior, `scene`, nearby mobs/notable blocks, `skills_index` (incl. `queries/*` & custom `cognition/*`), voice status, and cognitive bottleneck. Use `sections` to opt into verbose `learned_skills`, `queries`, `brain_full`, `activity_full`, or `all`.",
                snapProps,
                List.of()
        ));

        // 3. query_world
        JsonObject queryProps = new JsonObject();
        addCompanionScopeProps(queryProps);
        queryProps.add("action", enumProp("string", "Spatial query operation.",
                List.of("run_module", "run_inline", "list")));
        queryProps.add("module", prop("string", "Query module path under `queries/` for action='run_module' (e.g. 'queries/find_build_site', 'queries/audit_base', 'queries/find_resources')."));
        queryProps.add("inline_js", prop("string", "One-shot read-only JavaScript query body or `module.exports = function(ctx, params) { ... }` for action='run_inline'."));
        queryProps.add("params", freeObjectProp("Optional parameters object passed as `params` to the query function."));
        queryProps.add("timeout_ms", prop("integer", "Hard execution budget in milliseconds (25-150, default 100)."));
        tools.add(toolDef(
                "query_world",
                "Execute on-demand strictly read-only spatial queries (`queries/*.js` or `inline_js`) with access to `sensors`, `nav`, `recipes`, `knowledge`, and read-only `map`/`wm` (zero body interruption, hard timeout budget), or `list` available queries.",
                queryProps,
                List.of("action")
        ));

        // 4. design_skin
        JsonObject skinProps = new JsonObject();
        addCompanionScopeProps(skinProps);
        skinProps.add("action", enumProp("string", "Skin creation mode.",
                List.of("compose", "from_png_base64")));
        skinProps.add("companion_name", prop("string", "Target companion name whose skin is being created/updated."));
        skinProps.add("slim_arms", prop("boolean", "True for 3px slim arms (Alex model), false for 4px classic arms."));
        skinProps.add("skin_color", prop("string", "Hex skin tone (e.g. '#F1C29B')."));
        skinProps.add("hair_color", prop("string", "Hex hair color (e.g. '#2C1E18')."));
        skinProps.add("hair_style", enumProp("string", "Hair & 3D outer head layer style.",
                List.of("short_messy", "long", "hoodie_up", "bandana", "crown")));
        skinProps.add("eye_color", prop("string", "Hex eye/visor color (e.g. '#2ECC71')."));
        skinProps.add("eye_style", enumProp("string", "Eye pixel art style.",
                List.of("normal", "anime_big", "visor")));
        skinProps.add("top_color", prop("string", "Hex shirt/tunic base color."));
        skinProps.add("accent_color", prop("string", "Hex jacket/scarf/hood/bandana color."));
        skinProps.add("jacket_style", enumProp("string", "3D outer torso/sleeve layer style.",
                List.of("open_jacket", "hoodie", "scarf", "none")));
        skinProps.add("pants_color", prop("string", "Hex pants color."));
        skinProps.add("boots_color", prop("string", "Hex boots color."));
        JsonObject rectProps = new JsonObject();
        rectProps.add("x", prop("integer", "UV X coordinate (0-63)."));
        rectProps.add("y", prop("integer", "UV Y coordinate (0-63)."));
        rectProps.add("w", prop("integer", "Rectangle width."));
        rectProps.add("h", prop("integer", "Rectangle height."));
        rectProps.add("color", prop("string", "Hex fill color '#RRGGBB'."));
        JsonObject rectsProp = prop("array", "Optional custom UV rectangles `[{x, y, w, h, color:'#RRGGBB'}]` on the 64x64 texture.");
        rectsProp.add("items", objectItem(rectProps, List.of("x", "y", "w", "h", "color")));
        skinProps.add("rects", rectsProp);

        JsonObject pxProps = new JsonObject();
        pxProps.add("x", prop("integer", "UV X coordinate (0-63)."));
        pxProps.add("y", prop("integer", "UV Y coordinate (0-63)."));
        pxProps.add("color", prop("string", "Hex pixel color '#RRGGBB'."));
        JsonObject pixelsProp = prop("array", "Optional custom UV pixels `[{x, y, color:'#RRGGBB'}]` on the 64x64 texture.");
        pixelsProp.add("items", objectItem(pxProps, List.of("x", "y", "color")));
        skinProps.add("pixels", pixelsProp);
        skinProps.add("png_base64", prop("string", "Base64-encoded 64x64 PNG when action='from_png_base64'."));
        tools.add(toolDef(
                "design_skin",
                "Create or hot-swap a custom 64x64 Minecraft skin for a companion identity (updates live in-game without restarting or leaving!).",
                skinProps,
                List.of("action", "companion_name")
        ));

        // 5. activate_behavior
        JsonObject behProps = new JsonObject();
        addCompanionScopeProps(behProps);
        behProps.add("action", enumProp("string", "Behavior & Zero-Stall Queue control action.",
                List.of("status", "switch_module", "set_params", "enqueue", "replace_queue", "clear_queue", "run_inline", "pause", "resume")));
        behProps.add("module", prop("string", "JS module path for switch_module or enqueue (e.g. 'behaviors/kernel', 'skills/<skill>', 'projects/<plan>', 'behaviors/universal_agent')."));
        behProps.add("params", freeObjectProp("Optional runtime parameters passed to the behavior/task `tick(ctx, params)` and stored in `WM.intention.params` (supports optional `stallTimeoutSec` 5-300 to override the 20s/35s `action_stalled` watchdog for slow/container work). Use action='set_params' to swap goals instantly without recompiling JS."));
        behProps.add("priority", enumProp("string", "Priority label for action='enqueue' ('high', 'normal', or 'low').",
                List.of("high", "normal", "low")));
        behProps.add("source", enumProp("string", "Origin attribution for action='enqueue', 'switch_module', or 'set_params' ('self', 'friend', or 'system').",
                List.of("self", "friend", "system")));
        behProps.add("interruptible", prop("boolean", "For action='enqueue': whether reactive interrupts may preempt this task (default true)."));
        behProps.add("front", prop("boolean", "For action='enqueue': insert at head of the queue ahead of remaining tasks (default false)."));
        JsonObject taskItemProps = new JsonObject();
        taskItemProps.add("module", prop("string", "JS module path to execute."));
        taskItemProps.add("params", freeObjectProp("Optional parameters passed to task `tick(ctx, params)` (supports optional `stallTimeoutSec` 5-300 to override the 20s/35s `action_stalled` watchdog)."));
        taskItemProps.add("label", prop("string", "Optional task label stored in WM.intention."));
        taskItemProps.add("priority", prop("string", "Optional priority label ('high', 'normal', or 'low')."));
        taskItemProps.add("source", enumProp("string", "Optional task origin ('self', 'friend', or 'system').",
                List.of("self", "friend", "system")));
        taskItemProps.add("interruptible", prop("boolean", "Whether reactive interrupts may preempt this task."));
        JsonObject tasksProp = prop("array", "Ordered array of task objects ({module, params?, label?, priority?, source?, interruptible?}) for action='replace_queue'.");
        tasksProp.add("items", objectItem(taskItemProps, List.of("module")));
        behProps.add("tasks", tasksProp);
        behProps.add("inline_js", prop("string", "CommonJS code exporting a reactive behavior tree for action='run_inline'."));
        behProps.add("intention_id", prop("string", "Optional PIANO intention id synced atomically with WM."));
        behProps.add("goal_text", prop("string", "Optional natural-language goal stored in WM.intention (or label for queued task)."));
        behProps.add("expected_delta", freeObjectProp("Optional Action Awareness monitor config, e.g. {type:'item_gain', item:'_log', target:16, timeoutSec:22}."));
        behProps.add("promise", prop("string", "Optional commitment stored in WM.promises."));
        behProps.add("status_label", prop("string", "Optional custom overhead Display.TextDisplay label shown above companion's head."));
        behProps.add("status_ttl_sec", prop("integer", "Optional TTL in seconds for `status_label` (5-300, default 30)."));
        tools.add(toolDef(
                "activate_behavior",
                "Switch the 20Hz reactive JS behavior tree (`behaviors/kernel`, `skills/*.js`, `projects/*.js`), manage Zero-Stall task queues (`enqueue`, `replace_queue`, `clear_queue`), hot-swap `params`/`goal` without recompiling (`set_params`), run inline JS, or pause/resume. Mutation actions return compact queue/status JSON (use action='status' or manage_scripts(action='list') for full available_* lists).",
                behProps,
                List.of("action")
        ));

        // 6. manage_scripts
        JsonObject scrProps = new JsonObject();
        addCompanionScopeProps(scrProps);
        scrProps.add("action", enumProp("string", "Script library & Skill Pack operation.",
                List.of("list", "read", "write", "revert", "delete", "reload", "sync_core", "read_dts", "list_packs", "install_pack", "export_pack", "reset_tabula_rasa")));
        scrProps.add("module", prop("string", "Relative module path starting with 'skills/', 'queries/', 'projects/', 'motor/', 'cognition/', 'mechanics/', or 'behaviors/'."));
        scrProps.add("code", prop("string", "JavaScript source code when action='write' (validates & selectively hot-reloads non-disruptively without interrupting running modules or dropping queue state)."));
        scrProps.add("dry_run", prop("boolean", "For action='write': validate syntax/sandbox constraints only without writing to disk, creating backups, or reloading (default false)."));
        scrProps.add("summary", prop("string", "Optional 1-line summary for action='write' (stored as `// @skill:` or `// @query:` header)."));
        scrProps.add("params", prop("string", "Parameter signature hint for action='write' (stored as `// @params:` header; required for runnable `skills/*` and `projects/*` unless annotated `// @library`)."));
        scrProps.add("tier", prop("string", "Optional freeform tier label for action='write' (<=24 chars, stored as `// @tier:` header, e.g. 'primitive', 'composite', 'oneshot', 'library')."));
        scrProps.add("provides", prop("string", "Optional comma-separated capabilities for action='write' (stored as `// @provides:` header)."));
        scrProps.add("limits", prop("string", "Optional known limitations or notes for action='write' (stored as `// @limits:` header)."));
        scrProps.add("status_label", prop("string", "Optional custom label shown on companion's overhead indicator while writing/reloading script."));
        scrProps.add("pack", prop("string", "Skill Pack ID for action='install_pack' or 'export_pack' (e.g. 'vanilla-survival', 'living-mind' addon, or custom pack id under mine-friend/skill_packs/<id>/)."));
        scrProps.add("overwrite_custom", prop("boolean", "For action='install_pack': overwrite locally modified scripts instead of preserving them (default false)."));
        JsonObject modsProp = prop("array", "Optional explicit list of module paths to include in action='export_pack' (auto-selects custom/modified non-core modules when omitted).");
        modsProp.add("items", strItem);
        scrProps.add("modules", modsProp);
        scrProps.add("description", prop("string", "Pack description for action='export_pack'."));
        scrProps.add("version", prop("string", "Semantic pack version for action='export_pack' (default '1.0.0')."));
        scrProps.add("kind", enumProp("string", "Exported pack kind for action='export_pack' (default 'addon').", List.of("addon", "profile")));
        scrProps.add("overwrite", prop("boolean", "For action='export_pack': overwrite an existing external pack folder (default false)."));
        JsonObject kKeysProp = prop("array", "Optional explicit mod_knowledge entry IDs to bundle into action='export_pack'.");
        kKeysProp.add("items", strItem.deepCopy());
        scrProps.add("knowledge_keys", kKeysProp);
        scrProps.add("knowledge_namespace", prop("string", "Optional mod namespace prefix (e.g. 'mekanism') whose mod_knowledge entries are bundled into action='export_pack'."));
        scrProps.add("admin_token", prop("string", "Server admin token required for action='export_pack' when network auth is enforced."));
        scrProps.add("keep_skills", prop("boolean", "For action='reset_tabula_rasa': keep companion-authored files in `skills/` while stripping pack modules back to clean Tabula Rasa (default true)."));
        tools.add(toolDef(
                "manage_scripts",
                "Inspect, write, selectively hot-reload, delete scripts (`skills/*.js`, `queries/*.js`, `projects/*.js`, `motor/`, `cognition/`, `mechanics/`, `behaviors/`), read the Rhino ES6 API contract via `action='read_dts'` (`api/minefriend.d.ts` + syntax rules), or list/install/export Skill Packs (`list_packs`, `install_pack`, `export_pack`, `reset_tabula_rasa`).",
                scrProps,
                List.of("action")
        ));

        // 7. send_chat_and_gesture
        JsonObject chatProps = new JsonObject();
        addCompanionScopeProps(chatProps);
        chatProps.add("text", prop("string", "Optional chat message or /command to send in Minecraft chat (or direct body text when `to` is set). Works even while awaiting respawn."));
        chatProps.add("to", prop("string", "Optional target companion nickname/key or 'all' for direct structured `peer_message` delivery without broadcasting to global Minecraft chat."));
        chatProps.add("payload", freeObjectProp("Optional structured coordination JSON payload attached to `peer_message` when `to` is specified."));
        chatProps.add("voice_text", prop("string", "Optional text to speak aloud as 3D spatial voice from companion's position (also delivers `peer_speech` transcripts to nearby bots)."));
        chatProps.add("gesture", enumProp("string", "Physical body-language animation toward friend (when alive).",
                List.of("none", "look_at_friend", "nod", "shake_head", "happy_sneak", "wave", "jump_joy", "toss_selected")));
        chatProps.add("heard_summary", prop("string", "Optional concise summary of incoming speech saved into STM as `voice_in`."));
        tools.add(toolDef(
                "send_chat_and_gesture",
                "Communicate via Minecraft chat (`text`), direct peer messaging (`to` + `payload`), 3D spatial voice + nearby peer transcripts (`voice_text`), physical gestures (`gesture`), and optionally record `heard_summary` into STM.",
                chatProps,
                List.of()
        ));

        // 8. inspect_modded_content
        JsonObject modProps = new JsonObject();
        addCompanionScopeProps(modProps);
        modProps.add("action", enumProp("string", "Modded inspection, causal interaction probe, item registry search, or GUI slot action.",
                List.of("inspect_friend_look_block", "inspect_bot_look_block", "inspect_coords", "probe_block_interaction",
                        "probe_entity_interaction", "inspect_open_container", "click_container_slot", "search_recipes", "list_recipe_types", "search_items")));
        modProps.add("x", prop("integer", "Block X for inspect_coords or probe_block_interaction."));
        modProps.add("y", prop("integer", "Block Y for inspect_coords or probe_block_interaction."));
        modProps.add("z", prop("integer", "Block Z for inspect_coords or probe_block_interaction."));
        modProps.add("face", enumProp("string", "Target block face for probe_block_interaction.",
                List.of("up", "down", "north", "south", "west", "east")));
        modProps.add("hand", enumProp("string", "Hand used for probe_block_interaction or probe_entity_interaction.",
                List.of("main", "off")));
        modProps.add("sneak", prop("boolean", "Hold sneak/Shift during probe_block_interaction or probe_entity_interaction (default false)."));
        modProps.add("entity_id", prop("integer", "Target entity ID for probe_entity_interaction."));
        modProps.add("after_ticks", prop("integer", "Delay in server ticks (0-40, default 0) before capturing Phase 2 causal diff in probe_*_interaction."));
        modProps.add("include_fluids", prop("boolean", "Treat raw fluids (including non-waterlogged modded fluids) as raycast targets in inspect_*_look_block (default false)."));
        modProps.add("slot", prop("integer", "Slot index for click_container_slot."));
        modProps.add("mouse_button", prop("integer", "Mouse button (0=left, 1=right) for click_container_slot."));
        modProps.add("click_mode", enumProp("string", "Click mode for click_container_slot.",
                List.of("pickup", "quick_move", "swap", "throw", "pickup_all", "clone", "quick_craft")));
        modProps.add("query", prop("string", "Item ID or name query for search_recipes or search_items across all installed mods."));
        modProps.add("mod_id", prop("string", "Optional mod namespace filter for search_items (e.g. 'minecraft', 'create', 'mekanism')."));
        modProps.add("tag", prop("string", "Optional item tag substring filter for search_items (e.g. 'logs', 'c:ores')."));
        modProps.add("mode", enumProp("string", "Recipe search match mode for search_recipes (default produces).",
                List.of("produces", "uses", "all")));
        modProps.add("recipe_type", prop("string", "Optional RecipeType filter substring for search_recipes."));
        modProps.add("max_results", prop("integer", "Max results for search_recipes (1-48) or search_items (1-50), default 20."));
        tools.add(toolDef(
                "inspect_modded_content",
                "Inspect vanilla or modded BlockState + BlockEntity NBT + capabilities topology + harvestability, probe block/entity interactions for causal diffs (with optional after_ticks delay & sound capture), inspect/click GUI slots with merchant offers & Slot.mayPlace hints, search all RecipeManager types, and search BuiltInRegistries.ITEM.",
                modProps,
                List.of("action")
        ));

        // 9. manage_memory
        JsonObject memProps = new JsonObject();
        addCompanionScopeProps(memProps);
        memProps.add("action", enumProp("string", "Memory / PIANO AgentState, shared mod knowledge, internal signaling, unified recall, or Spatial World Map operation.",
                List.of("read", "recall", "save_waypoint", "remove_waypoint", "add_fact", "append_diary", "set_persona",
                        "add_self_goal", "upsert_self_goal", "remove_self_goal", "set_self_goals", "remove_promise", "set_promises",
                        "set_intention", "patch_mood", "patch_relationship", "patch_drives", "patch_temperament", "store_ltm", "query_ltm", "summarize_stm", "emit_signal",
                        "read_map", "upsert_zone", "upsert_poi", "remove_map_entry",
                        "upsert_knowledge", "query_knowledge", "remove_knowledge")));
        memProps.add("name", prop("string", "Waypoint or LTM entry name (or fallback id for map/knowledge actions or player name for patch_relationship)."));
        memProps.add("player", prop("string", "Optional target player username for action='patch_relationship' (updates WM.relationships[player] and mirrors legacy WM.relationship if it matches primary friend)."));
        memProps.add("id", prop("string", "Zone, POI, goal, or mod_knowledge identifier (e.g. 'mekanism:crusher')."));
        memProps.add("kind", prop("string", "Zone/POI kind (e.g. 'base', 'farm', 'ore', 'cave', 'hazard'), signal kind for action='emit_signal' (default 'notice', <=48 chars), map category ('zone'|'container'|'poi') for action='remove_map_entry', free category for 'upsert_knowledge', OR kind/tag filter for 'query_knowledge'."));
        memProps.add("type", enumProp("string", "LTM record type for action='store_ltm'.",
                List.of("place", "rule_or_promise", "friend_preference", "adventure_memory")));
        memProps.add("dimension", prop("string", "Dimension ID (defaults to current dimension)."));
        memProps.add("x", prop("number", "Location X."));
        memProps.add("y", prop("number", "Location Y."));
        memProps.add("z", prop("number", "Location Z."));
        JsonObject intItem = new JsonObject();
        intItem.addProperty("type", "integer");
        JsonObject minProp = prop("array", "Zone minimum [x, y, z] corner for action='upsert_zone'.");
        minProp.add("items", intItem);
        memProps.add("min", minProp);
        JsonObject maxProp = prop("array", "Zone maximum [x, y, z] corner for action='upsert_zone'.");
        maxProp.add("items", intItem.deepCopy());
        memProps.add("max", maxProp);
        JsonObject entProp = prop("array", "Optional entrance [x, y, z] coordinates for action='upsert_zone'.");
        entProp.add("items", intItem.deepCopy());
        memProps.add("entrance", entProp);
        memProps.add("protected", prop("boolean", "Whether build/clear skills should protect this zone for action='upsert_zone' (default true)."));
        memProps.add("shared", prop("boolean", "Write/remove on shared team world_map.json visible to all bots (defaults to true for protected zones, false for POIs)."));
        memProps.add("depleted", prop("boolean", "Whether a POI is depleted for action='upsert_poi' (default false)."));
        memProps.add("meta", freeObjectProp("Optional metadata/patch object for action='upsert_poi', 'emit_signal', 'patch_mood', 'patch_relationship', 'patch_drives' (0..1 floats or null to delete), 'patch_temperament' (0.1..2.0 floats or null to delete), or fallback 'facts' for 'upsert_knowledge'."));
        memProps.add("summary", prop("string", "Short 1-line summary for action='upsert_knowledge' (<=256 chars)."));
        memProps.add("confidence", enumProp("string", "Confidence level for action='upsert_knowledge'.", List.of("verified", "observed", "hypothesis")));
        JsonObject caveatsProp = prop("array", "Optional list of caveats/pitfalls (<=8 items, <=160 chars) for action='upsert_knowledge'.");
        caveatsProp.add("items", strItem.deepCopy());
        memProps.add("caveats", caveatsProp);
        memProps.add("facts", freeObjectProp("Open bounded JSON object (depth<=4, <=24 keys/object, <=4KB/entry) merge-patched onto knowledge entry for action='upsert_knowledge'."));
        memProps.add("replace_facts", prop("boolean", "Replace facts instead of deep merge-patch for action='upsert_knowledge' (default false)."));
        memProps.add("radius", prop("number", "Spatial auto-recall radius (default 32) or fallback zone radius for action='upsert_zone'."));
        memProps.add("importance", prop("integer", "LTM importance weight 1-5 (default 3)."));
        JsonObject tagsProp = prop("array", "Optional keyword tags for action='store_ltm', 'upsert_knowledge' (<=8 tags), or goal/promise lists.");
        tagsProp.add("items", strItem);
        memProps.add("tags", tagsProp);
        memProps.add("query", prop("string", "Search query for action='recall', 'query_ltm', or 'query_knowledge' (supports multi-word tokenized matching incl. 2-char mod terms)."));
        JsonObject sourcesProp = prop("array", "Optional store filter for action='recall' (wm, stm, ltm, diary, world_map, mod_knowledge, skills, queries).");
        sourcesProp.add("items", strItem.deepCopy());
        memProps.add("sources", sourcesProp);
        memProps.add("limit", prop("integer", "Max results for recall (1-25, default 10), query_ltm (default 10), or query_knowledge (default 8, max 16)."));
        memProps.add("behavior", prop("string", "Target behavior module for action='set_intention'."));
        memProps.add("expected_delta", freeObjectProp("Expected outcome monitor spec for action='set_intention'."));
        memProps.add("promise", prop("string", "Optional promise to append to WM.promises for action='set_intention'."));
        memProps.add("keep_recent", prop("integer", "Number of recent STM episodes to keep un-summarized (default 8) for action='summarize_stm'."));
        memProps.add("priority", prop("string", "Goal notebook priority for upsert_self_goal: 'critical', 'high', 'normal', 'low', or string '1'-'100' (ranked notebook; no hidden executor)."));
        memProps.add("status", enumProp("string", "Goal notebook status for upsert_self_goal.",
                List.of("active", "queued", "deferred", "blocked", "done")));
        memProps.add("when", prop("string", "Optional trigger or defer delay emitting `self_goal_ready` wakeup (e.g. '+10m', '+30s', 'day', 'night', 'after_skill:motor/navigator')."));
        memProps.add("blocked_by", prop("string", "Optional blocker note or skill id for upsert_self_goal when status='blocked'."));
        memProps.add("target", enumProp("string", "Target loop for action='emit_signal'.",
                List.of("brain", "sensory", "coder", "all")));
        memProps.add("exclude_cursor", prop("string", "Optional cursor ID to exclude from receiving this `emit_signal` event (prevents self-echo when target='all')."));
        JsonObject goalItemProps = new JsonObject();
        goalItemProps.add("id", prop("string", "Goal identifier."));
        goalItemProps.add("title", prop("string", "Short goal description."));
        goalItemProps.add("priority", prop("string", "Goal priority ('critical', 'high', 'normal', 'low', or string '1'-'100')."));
        goalItemProps.add("status", prop("string", "Goal status ('active', 'queued', 'deferred', 'blocked', 'done')."));
        goalItemProps.add("when", prop("string", "Optional defer trigger ('+10m', 'day', 'night', 'after_skill:...')."));
        goalItemProps.add("blocked_by", prop("string", "Optional blocker note when status='blocked'."));
        JsonObject goalsProp = prop("array", "Structured goal objects ({id, title, priority?, status?, when?, blocked_by?}) for action='set_self_goals'.");
        goalsProp.add("items", objectItem(goalItemProps, List.of()));
        memProps.add("goals", goalsProp);
        memProps.add("text", prop("string", "Note, fact/goal, signal text, diary entry, LTM content, intention goal text, STM summary, or persona description."));
        tools.add(toolDef(
                "manage_memory",
                "Read and update PIANO cognitive state (`WM`, `STM`, `LTM`, `diary`), ranked/deferred `self_goals` notebook (emits `self_goal_ready` wakeups, no hidden executor), instance-shared `mod_knowledge` (`upsert_knowledge`, `query_knowledge`, `remove_knowledge`), and structured spatial `world_map` (`read_map`, `upsert_zone`, `upsert_poi`, `remove_map_entry`) for the target companion.",
                memProps,
                List.of("action")
        ));

        // 10. manage_connection
        JsonObject connProps = new JsonObject();
        addCompanionScopeProps(connProps);
        connProps.add("action", enumProp("string", "Identity auth, presence, overhead status, or configuration action.",
                List.of("status", "authenticate", "list_companions", "set_status",
                        "join_world", "respawn_companion", "leave_world", "connect", "disconnect", "configure", "clear_events")));
        connProps.add("companion_name", prop("string", "Chosen companion identity username (1-16 chars) for `authenticate` or `join_world`."));
        connProps.add("admin_token", prop("string", "Server admin token required to create new companions or call `connect` when auth is enforced on non-loopback binds."));
        connProps.add("brain_profile", prop("string", "Initial brain profile for a newly created companion on `authenticate` or `join_world` ('tabula_rasa' default zero-hardcode kernel, 'vanilla-survival' pre-built vanilla pack, or custom pack id; install 'living-mind' addon via manage_scripts for curiosity_spark/boredom_impulse)."));
        connProps.add("slim_arms", prop("boolean", "True for slim 3px arms, false for classic 4px arms (for join_world)."));
        connProps.add("mojang_skin_from", prop("string", "Optional licensed Minecraft username to copy signed skin textures from."));
        connProps.add("status_label", prop("string", "Custom overhead status text for action='set_status' (empty string clears override)."));
        connProps.add("status_ttl_sec", prop("integer", "TTL in seconds before custom `status_label` expires (5-300, default 30)."));
        connProps.add("show_overhead_status", prop("boolean", "Enable/disable floating Display.TextDisplay overhead status indicator."));
        connProps.add("auto_rejoin_on_server_start", prop("boolean", "Automatically rejoin this companion into the world when the server starts (default false)."));
        connProps.add("host", prop("string", "Server IP/host for standalone client action='connect'."));
        connProps.add("port", prop("integer", "Server/LAN port for standalone client action='connect' (default 25565)."));
        connProps.add("is_lan", prop("boolean", "True if joining an Open-to-LAN world."));
        connProps.add("friend_username", prop("string", "Target friend username to observe and follow."));
        connProps.add("voice_hear_distance", prop("number", "Max distance in blocks to hear players speaking via Simple Voice Chat (4-256, default 48)."));
        connProps.add("voice_silence_ms", prop("integer", "Silence duration in ms ending a voice utterance (250-4000, default 1200)."));
        connProps.add("mute_listen_while_speaking", prop("boolean", "Pause listening to incoming SVC packets while companion is speaking via TTS (default true)."));
        connProps.add("background_fps", prop("integer", "Background unfocused FPS limit for standalone client mode (1-60, default 2)."));
        tools.add(toolDef(
                "manage_connection",
                "Authenticate (`authenticate`) or list (`list_companions`) companions by nick+token, join (`join_world`), respawn (`respawn_companion`), leave (`leave_world`), set overhead status (`set_status`), connect standalone client (`connect`), or configure SVC/TTS.",
                connProps,
                List.of("action")
        ));

        JsonObject out = new JsonObject();
        out.add("tools", tools);
        return out;
    }

    private static void addCompanionScopeProps(JsonObject props) {
        props.add("companion", prop("string", "Target companion nickname/key (optional when session-bound via Mcp-Session-Id or single local companion)."));
        props.add("auth_token", prop("string", "Optional companion auth token (required when server is network-exposed or requireAuthToken=true, or when joining/controlling an existing companion across sessions with a token)."));
    }

    private static JsonObject toolDef(String name, String description, JsonObject properties, List<String> required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        JsonArray req = new JsonArray();
        for (String r : required) req.add(r);
        schema.add("required", req);

        JsonObject def = new JsonObject();
        def.addProperty("name", name);
        def.addProperty("description", description);
        def.add("inputSchema", schema);
        return def;
    }

    private static JsonObject prop(String type, String desc) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", desc);
        return p;
    }

    private static JsonObject freeObjectProp(String desc) {
        JsonObject p = prop("object", desc);
        p.addProperty("additionalProperties", true);
        return p;
    }

    private static JsonObject objectItem(JsonObject properties, List<String> required) {
        JsonObject item = new JsonObject();
        item.addProperty("type", "object");
        item.add("properties", properties);
        if (required != null && !required.isEmpty()) {
            JsonArray req = new JsonArray();
            for (String r : required) req.add(r);
            item.add("required", req);
        }
        return item;
    }

    private static JsonObject enumProp(String type, String desc, List<String> values) {
        JsonObject p = prop(type, desc);
        JsonArray arr = new JsonArray();
        for (String v : values) arr.add(v);
        p.add("enum", arr);
        return p;
    }
}
