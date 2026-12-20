// @skill: Mod-agnostic 1Hz Option A internal_pulse emitter (calm 60->120->180s steady cruise, NO AFK kill-switch!).
// Delivers raw objective facts (drives, temperament, exploration, autonomy, competence, dimension caps, audience_present)
// so the fast Limbic/Sensory LLM semantically appraises needs, speaks ONLY when audience_present, and signals Brain.

var BACKOFF_SEC = [60, 120, 180];

function isPassiveBranch(branch) {
  var b = String(branch || "idle");
  return b === "idle" || b === "kernel/idle" || b === "idle_companion" || b === "paused"
    || (b.length >= 5 && b.slice(-5) === "/idle")
    || (b.length >= 15 && b.slice(-15) === "/idle_companion");
}

function isRoutineNoiseSound(id, src) {
  if (!id) return true;
  if (id.slice(-5) === ".step" || id.slice(-5) === ".swim" || id.slice(-5) === ".fall" || id.slice(-7) === ".splash") {
    return true;
  }
  if (id.slice(-8) === ".ambient" && (src === "neutral" || src === "blocks" || src === "ambient")) {
    return true;
  }
  return false;
}

function pickActionableGoalSummary(selfGoals) {
  var actionable = 0;
  var blocked = 0;
  var top = null;
  var arr = Array.isArray(selfGoals) ? selfGoals : [];
  for (var i = 0; i < arr.length; i++) {
    var g = arr[i];
    if (typeof g === "string") {
      if (g.trim()) {
        actionable++;
        if (!top) top = { title: g.trim(), status: "queued" };
      }
      continue;
    }
    if (!g || typeof g !== "object") continue;
    var st = String(g.status || "queued").toLowerCase();
    if (st === "done" || st === "completed" || st === "cancelled") continue;
    if (st === "blocked" || st === "deferred") {
      blocked++;
      continue;
    }
    actionable++;
    if (!top) {
      top = {
        id: String(g.id || ""),
        title: String(g.title || g.goal || g.text || ""),
        status: st
      };
    }
  }
  return { actionableCount: actionable, blockedCount: blocked, topGoal: top };
}

function selectDominantNeed(drives, temp, audiencePresent, isCreative) {
  var candidates = ["autonomy", "competence", "exploration"];
  if (!isCreative) candidates.push("vitality");
  // Solo isolation rule: when no human is actually around (offline, other dim, or far away/unseen),
  // relatedness stays in metadata and cannot hijack dominant_need away from solo-actionable needs.
  if (audiencePresent) candidates.push("relatedness");

  var bestNeed = "exploration";
  var bestPressure = -1;
  for (var i = 0; i < candidates.length; i++) {
    var k = candidates[i];
    var val = (typeof drives[k] === "number" && isFinite(drives[k])) ? drives[k] : 0.6;
    var w = (typeof temp[k] === "number" && isFinite(temp[k])) ? Math.max(0.1, Math.min(2.0, temp[k])) : 1.0;
    var pressure = (1.0 - val) * w;
    if (pressure > bestPressure) {
      bestPressure = pressure;
      bestNeed = k;
    }
  }
  return { need: bestNeed, pressure: Math.round(bestPressure * 1000) / 1000 };
}

module.exports = {
  tick: function(ctx) {
    if (!ctx || !ctx.events || !ctx.state || !ctx.self) return "SUCCESS";
    // Grace window prevents dropping pulses during brief LLM thinking gaps while avoiding stale buffering when disconnected
    if (typeof ctx.events.hadActiveWaiterWithin === "function") {
      if (!ctx.events.hadActiveWaiterWithin(90)) return "SUCCESS";
    } else if (typeof ctx.events.hasActiveWaiter === "function" && !ctx.events.hasActiveWaiter()) {
      return "SUCCESS";
    }

    var nowMs = Date.now();
    var wm = ctx.wm || {};
    var scratch = wm.scratchpad || {};
    var drives = wm.drives || {};
    var temp = (typeof ctx.state.getTemperament === "function")
      ? (ctx.state.getTemperament() || {})
      : (wm.temperament || {});

    var lastEmitMs = Number(scratch.lm_impulse_last_ms || 0);
    var cruiseStreak = Number(scratch.lm_cruise_streak || 0);

    var f = ctx.friend || {};
    var friendDist = Number(f.distance !== undefined ? f.distance : -1);
    var friendInDim = !!(f.present && f.sameDimension && friendDist >= 0);
    var friendVisible = friendInDim && !!f.visible;
    var fSpeedSq = friendVisible
      ? (Number(f.vx || 0) * Number(f.vx || 0) + Number(f.vy || 0) * Number(f.vy || 0) + Number(f.vz || 0) * Number(f.vz || 0))
      : 0;
    var friendActive = friendVisible && (fSpeedSq > 0.006);

    var nearbyPlayers = (ctx.sensors && typeof ctx.sensors.getNearbyPlayers === "function")
      ? (ctx.sensors.getNearbyPlayers(32) || [])
      : [];
    var audiencePresent = friendVisible || nearbyPlayers.length > 0;

    var queueEmpty = !ctx.queue || typeof ctx.queue.size !== "function" || ctx.queue.size() === 0;
    var isIdle = (!!ctx.self.passiveBranch || isPassiveBranch(ctx.self.activeBranch)) && queueEmpty;
    var idleAge = Number(ctx.self.lastActivityAgeSec || 0);

    // Track sustained non-idle duration (>=3s) so 3-tick failing scripts don't pin cruise backoff at 60s
    var nonIdleSinceMs = Number(scratch.lm_non_idle_since_ms || 0);
    var sustainedActive = false;
    if (!isIdle) {
      if (nonIdleSinceMs <= 0) {
        ctx.state.setScratch("lm_non_idle_since_ms", nowMs);
      } else if ((nowMs - nonIdleSinceMs) >= 3000) {
        sustainedActive = true;
      }
    } else if (nonIdleSinceMs > 0) {
      ctx.state.setScratch("lm_non_idle_since_ms", 0);
    }

    if (sustainedActive || friendActive) {
      if (cruiseStreak !== 0) {
        ctx.state.setScratch("lm_cruise_streak", 0);
        cruiseStreak = 0;
      }
    }

    // Calm steady-cruise pacing: 60s -> 120s -> 180s forever (NEVER hard-halts!).
    var requiredCooldownSec = BACKOFF_SEC[Math.min(cruiseStreak, BACKOFF_SEC.length - 1)];
    if (lastEmitMs > 0 && (nowMs - lastEmitMs) < requiredCooldownSec * 1000) {
      return "SUCCESS";
    }

    var curDim = String(ctx.self.dimension || "");
    var curBiome = String(ctx.self.biome || "");
    var curPlace = curDim + "|" + curBiome;
    var notedPlace = String(scratch.lm_noted_place || "");
    var placeChanged = (notedPlace !== "" && notedPlace !== curPlace);
    if (notedPlace === "") {
      ctx.state.setScratch("lm_noted_place", curPlace);
    }

    var sounds = (ctx.sensors && typeof ctx.sensors.getRecentSounds === "function")
      ? ctx.sensors.getRecentSounds(3000, 20)
      : [];
    var notableSound = "";
    var seenSoundsRaw = String(scratch.lm_seen_sounds || "");
    var seenSoundsResetMs = Number(scratch.lm_seen_sounds_reset_ms || 0);
    var seenArr = (seenSoundsResetMs > 0 && (nowMs - seenSoundsResetMs) < 180000 && seenSoundsRaw)
      ? seenSoundsRaw.split(",")
      : [];
    for (var si = 0; si < sounds.length; si++) {
      var cand = String(sounds[si].soundId || "");
      var candSrc = String(sounds[si].source || "").toLowerCase();
      if (isRoutineNoiseSound(cand, candSrc)) continue;
      if (seenArr.indexOf(cand) < 0) {
        notableSound = cand;
        break;
      }
    }

    var isCreative = !!ctx.self.creative || String(ctx.self.gameMode || "") === "creative";
    var dom = selectDominantNeed(drives, temp, audiencePresent, isCreative);
    var novelDelta = Number(scratch.lm_novel_delta_recent || 0);
    var newSectorsRecent = Number(scratch.lm_new_sectors_recent || 0);

    // Determine pulse trigger reason
    var trigger = "";
    if (placeChanged) {
      trigger = "biome_shift";
    } else if (notableSound !== "" && isIdle) {
      trigger = "novelty_sound";
    } else if (isIdle && idleAge >= 45) {
      trigger = dom.pressure >= 0.45 ? "need_pressure" : "steady_pulse";
    } else if (!isIdle && (novelDelta >= 2 || newSectorsRecent >= 2 || (lastEmitMs === 0 && sustainedActive) || (lastEmitMs > 0 && (nowMs - lastEmitMs) >= 180000))) {
      trigger = "active_check_in";
    }
    if (!trigger) {
      return "SUCCESS";
    }

    var hasSky = (ctx.sensors && typeof ctx.sensors.hasSkyLight === "function") ? !!ctx.sensors.hasSkyLight() : true;
    var hasFixed = (ctx.sensors && typeof ctx.sensors.hasFixedTime === "function") ? !!ctx.sensors.hasFixedTime() : false;
    var hasCeiling = (ctx.sensors && typeof ctx.sensors.hasCeiling === "function") ? !!ctx.sensors.hasCeiling() : false;
    var rainingLocal = false;
    if (hasSky && !hasFixed && !hasCeiling && ctx.sensors && typeof ctx.sensors.isRainingAt === "function") {
      rainingLocal = !!ctx.sensors.isRainingAt(
        Math.floor(Number(ctx.self.x || 0)),
        Math.floor(Number(ctx.self.y || 64)),
        Math.floor(Number(ctx.self.z || 0))
      );
    }

    var goalInfo = pickActionableGoalSummary(wm.selfGoals);
    var friendPayload = { in_dim: friendInDim, visible: friendVisible };
    if (friendInDim) {
      friendPayload.distance = Math.round(friendDist * 10) / 10;
    }

    var payload = {
      trigger: trigger,
      dominant_need: dom.need,
      dominant_pressure: dom.pressure,
      drives: drives,
      audience_present: audiencePresent,
      idle_sec: Math.round(idleAge),
      is_idle: isIdle,
      game_mode: String(ctx.self.gameMode || "survival"),
      is_creative: isCreative,
      dimension: curDim,
      biome: curBiome,
      dim_caps: { sky: hasSky, fixed_time: hasFixed, ceiling: hasCeiling, raining_here: rainingLocal },
      friend: friendPayload,
      exploration_facts: {
        seen_blocks_total: (typeof ctx.state.getSeenBlocksTotal === "function") ? Number(ctx.state.getSeenBlocksTotal()) : 0,
        last_novel_block: (typeof ctx.state.getLastNovelBlock === "function") ? String(ctx.state.getLastNovelBlock() || "") : "",
        novel_delta_recent: novelDelta,
        new_sectors_recent: newSectorsRecent
      },
      autonomy_facts: (typeof ctx.state.getTaskSourceHistory === "function") ? ctx.state.getTaskSourceHistory() : {},
      competence_facts: (typeof ctx.state.getSkillStatsSummary === "function") ? ctx.state.getSkillStatsSummary() : {},
      queued_goals_count: goalInfo.actionableCount,
      blocked_goals_count: goalInfo.blockedCount,
      top_queued_goal: goalInfo.topGoal
    };
    if (notableSound) payload.notable_sound = notableSound;
    if (temp && Object.keys(temp).length > 0) payload.temperament = temp;

    // Single cooldown authority: short anti-burst floor (<=30s) in Java; scratchpad manages 60->120->180s cruise.
    var summary = "Internal pulse (" + trigger + ", dominant=" + dom.need + (audiencePresent ? ", audience=present" : ", solo") + ")";
    var published = ctx.events.publishCognitive(
      "internal_pulse",
      "lm_pulse",
      summary,
      payload,
      Math.min(requiredCooldownSec, 30)
    );
    if (published) {
      ctx.state.setScratch("lm_impulse_last_ms", nowMs);
      ctx.state.setScratch("lm_noted_place", curPlace);
      ctx.state.setScratch("lm_novel_delta_recent", 0);
      ctx.state.setScratch("lm_new_sectors_recent", 0);
      if (notableSound) {
        seenArr.push(notableSound);
        if (seenArr.length > 16) seenArr = seenArr.slice(seenArr.length - 16);
        ctx.state.setScratch("lm_seen_sounds", seenArr.join(","));
        ctx.state.setScratch("lm_seen_sounds_reset_ms", seenSoundsResetMs > 0 && (nowMs - seenSoundsResetMs) < 180000 ? seenSoundsResetMs : nowMs);
      }
      if (isIdle && !friendActive) {
        ctx.state.setScratch("lm_cruise_streak", Math.min(BACKOFF_SEC.length - 1, cruiseStreak + 1));
      }
    }
    return "SUCCESS";
  }
};
