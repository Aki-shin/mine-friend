// @skill: Mod-agnostic 5s homeostatic stem for Option A PSI/SDT drives (passive time-drift weighted by temperament + objective body vitality + exploration/activity scratchpad).
// Semantic satisfaction appraisal is performed by the fast Limbic/Sensory LLM via manage_memory(action="patch_drives"), NOT by hardcoded JS formulas.

function clamp01(v) {
  if (typeof v !== "number" || !isFinite(v)) return 0;
  if (v < 0) return 0;
  if (v > 1) return 1;
  return Math.round(v * 1000) / 1000;
}

function clampWeight(v, def) {
  if (typeof v !== "number" || !isFinite(v)) return def;
  if (v < 0.1) return 0.1;
  if (v > 2.0) return 2.0;
  return v;
}

function isPassiveBranch(branch) {
  var b = String(branch || "idle");
  return b === "idle" || b === "kernel/idle" || b === "idle_companion" || b === "paused"
    || (b.length >= 5 && b.slice(-5) === "/idle")
    || (b.length >= 15 && b.slice(-15) === "/idle_companion");
}

function parseSectors(raw) {
  if (!raw || typeof raw !== "string") return [];
  var parts = raw.split(",");
  var out = [];
  for (var i = 0; i < parts.length; i++) {
    var s = String(parts[i] || "").trim();
    if (s) out.push(s);
  }
  return out;
}

module.exports = {
  tick: function(ctx) {
    if (!ctx || !ctx.state || !ctx.self) return "SUCCESS";
    var wm = ctx.wm || {};
    var scratch = wm.scratchpad || {};
    var gt = (ctx.sensors && typeof ctx.sensors.getGameTime === "function") ? Number(ctx.sensors.getGameTime()) : 0;
    var lastGt = Number(scratch.lm_drives_last_gt || 0);
    // Run ~every 5 seconds (100 ticks)
    if (gt > 0 && lastGt > 0 && gt >= lastGt && (gt - lastGt) < 100) {
      return "SUCCESS";
    }

    var drives = wm.drives || {};
    var temp = (typeof ctx.state.getTemperament === "function")
      ? (ctx.state.getTemperament() || {})
      : (wm.temperament || {});

    var wAutonomy = clampWeight(Number(temp.autonomy), 1.0);
    var wCompetence = clampWeight(Number(temp.competence), 1.0);
    var wRelatedness = clampWeight(Number(temp.relatedness), 1.0);
    var wExploration = clampWeight(Number(temp.exploration), 1.0);

    var migrated = Number(scratch.lm_psi_v2 || 0) === 1;
    var autonomy = (typeof drives.autonomy === "number" && isFinite(drives.autonomy)) ? drives.autonomy : 0.65;
    var competence = (typeof drives.competence === "number" && isFinite(drives.competence)) ? drives.competence : 0.60;
    var relatedness = (typeof drives.relatedness === "number" && isFinite(drives.relatedness)) ? drives.relatedness : 0.55;
    var exploration = (typeof drives.exploration === "number" && isFinite(drives.exploration)) ? drives.exploration : 0.55;

    var isCreative = !!ctx.self.creative || String(ctx.self.gameMode || "") === "creative";
    var hp = Number(ctx.self.health !== undefined ? ctx.self.health : 20);
    var maxHp = Math.max(1, Number(ctx.self.maxHealth !== undefined ? ctx.self.maxHealth : 20));
    var food = Number(ctx.self.food !== undefined ? ctx.self.food : 20);
    var air = Number(ctx.self.airSupply !== undefined ? ctx.self.airSupply : 300);
    var maxAir = Math.max(1, Number(ctx.self.maxAirSupply !== undefined ? ctx.self.maxAirSupply : 300));
    var vitality = isCreative
      ? 1.0
      : clamp01(Math.min(hp / maxHp, Math.max(0.15, food / 20), Math.max(0.1, air / maxAir)) * 0.7
          + ((hp / maxHp) * 0.5 + (food / 20) * 0.5) * 0.3);

    var queueEmpty = !ctx.queue || typeof ctx.queue.size !== "function" || ctx.queue.size() === 0;
    var isIdle = (!!ctx.self.passiveBranch || isPassiveBranch(ctx.self.activeBranch)) && queueEmpty;

    // Objective movement & exploration tracking (32x32 sector LRU, max 24 entries)
    var curDim = String(ctx.self.dimension || "");
    var curBiome = String(ctx.self.biome || "");
    var sx = Math.floor(Number(ctx.self.x || 0) / 32);
    var sz = Math.floor(Number(ctx.self.z || 0) / 32);
    var sectorKey = curDim + "|" + sx + "|" + sz;
    var sectors = parseSectors(scratch.lm_sectors);
    var enteredNewSector = false;
    var prevSectorIdx = sectors.indexOf(sectorKey);
    if (prevSectorIdx < 0) {
      enteredNewSector = sectors.length > 0;
      sectors.push(sectorKey);
      if (sectors.length > 24) sectors = sectors.slice(sectors.length - 24);
      ctx.state.setScratch("lm_sectors", sectors.join(","));
      if (enteredNewSector) {
        var recentMoves = Number(scratch.lm_new_sectors_recent || 0);
        ctx.state.setScratch("lm_new_sectors_recent", Math.min(99, recentMoves + 1));
      }
    } else if (prevSectorIdx < sectors.length - 1) {
      sectors.splice(prevSectorIdx, 1);
      sectors.push(sectorKey);
      ctx.state.setScratch("lm_sectors", sectors.join(","));
    }

    // Track active block progress to avoid false monotony during multi-minute builds
    var telemetry = (ctx.events && typeof ctx.events.getActionTelemetry === "function")
      ? (ctx.events.getActionTelemetry() || {})
      : {};
    var curWorkCount = Number(telemetry.blocksBroken || 0) + Number(telemetry.blocksPlaced || 0);
    var lastWorkCount = Number(scratch.lm_last_work_count || 0);
    var doingActiveWork = !isIdle || (curWorkCount > lastWorkCount);
    ctx.state.setScratch("lm_last_work_count", curWorkCount);
    if (doingActiveWork) {
      ctx.state.setScratch("lm_last_active_ms", Date.now());
    }

    // Track monotonic block discoveries
    var seenTotal = (typeof ctx.state.getSeenBlocksTotal === "function") ? Number(ctx.state.getSeenBlocksTotal()) : 0;
    var lastSeenTotal = Number(scratch.lm_last_seen_blocks_total || 0);
    if (seenTotal > lastSeenTotal) {
      ctx.state.setScratch("lm_last_seen_blocks_total", seenTotal);
      ctx.state.setScratch("lm_novel_delta_recent", Math.min(99, Number(scratch.lm_novel_delta_recent || 0) + (seenTotal - lastSeenTotal)));
    }

    // Pure passive homeostatic time-drift downward toward baseline floor (0.15).
    // No hardcoded semantic rewards here — the fast Limbic/Sensory LLM decides what satisfies each need!
    var floor = 0.15;
    var rateMult = isIdle ? 1.0 : 0.45;
    if (autonomy > floor) {
      autonomy = clamp01(Math.max(floor, autonomy - 0.005 * wAutonomy * rateMult));
    }
    if (competence > floor) {
      competence = clamp01(Math.max(floor, competence - 0.003 * wCompetence * rateMult));
    }
    if (relatedness > floor) {
      relatedness = clamp01(Math.max(floor, relatedness - 0.004 * wRelatedness * (isIdle ? 1.0 : 0.6)));
    }
    if (exploration > floor && !enteredNewSector && !doingActiveWork) {
      exploration = clamp01(Math.max(floor, exploration - 0.007 * wExploration * rateMult));
    }

    var patch = {
      autonomy: autonomy,
      competence: competence,
      relatedness: relatedness,
      exploration: exploration,
      vitality: vitality
    };
    if (!migrated) {
      // Remove legacy pre-PSI keys once
      patch.curiosity = null;
      patch.boredom = null;
      patch.social = null;
      patch.social_affinity = null;
      patch.caution = null;
      ctx.state.setScratch("lm_psi_v2", 1);
    }
    ctx.state.patchDrives(patch);

    if (gt > 0) ctx.state.setScratch("lm_drives_last_gt", gt);
    var curPlace = curDim + "|" + curBiome;
    if (curPlace !== String(scratch.lm_last_place || "")) {
      ctx.state.setScratch("lm_last_place", curPlace);
    }
    return "SUCCESS";
  }
};
