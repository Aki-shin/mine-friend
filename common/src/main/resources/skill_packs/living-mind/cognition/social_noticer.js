// @skill: Mod-agnostic 1Hz social & curiosity noticer (emits curiosity_spark or boredom_impulse with >=120s cooldown & AFK backoff).
// Checks ctx.events.hasActiveWaiter() so no stale autonomous impulses buffer while disconnected or paused.

var BACKOFF_SEC = [120, 300, 600];

function isPassiveBranch(branch) {
  var b = String(branch || "idle");
  return b === "idle" || b === "kernel/idle" || b === "idle_companion"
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

module.exports = {
  tick: function(ctx) {
    if (!ctx || !ctx.events || !ctx.state || !ctx.self) return "SUCCESS";
    if (typeof ctx.events.hasActiveWaiter === "function" && !ctx.events.hasActiveWaiter()) {
      return "SUCCESS";
    }

    var nowMs = Date.now();
    var wm = ctx.wm || {};
    var scratch = wm.scratchpad || {};
    var drives = wm.drives || {};

    var lastEmitMs = Number(scratch.lm_impulse_last_ms || 0);
    var afkStreak = Number(scratch.lm_afk_streak || 0);
    var f = ctx.friend || {};
    var friendVisible = !!(f.present && f.sameDimension && f.visible);
    var fSpeedSq = friendVisible
      ? (Number(f.vx || 0) * Number(f.vx || 0) + Number(f.vy || 0) * Number(f.vy || 0) + Number(f.vz || 0) * Number(f.vz || 0))
      : 0;
    var friendActive = friendVisible && (fSpeedSq > 0.006);

    var queueEmpty = !ctx.queue || typeof ctx.queue.size !== "function" || ctx.queue.size() === 0;
    var intentActive = !!(wm.intention && wm.intention.status === "active");
    var isIdle = isPassiveBranch(ctx.self.activeBranch) || (queueEmpty && !intentActive);
    var idleAge = Number(ctx.self.lastActivityAgeSec || 0);

    // Reset AFK backoff streak when the companion becomes active again or friend visibly moves/flies nearby.
    if ((!isIdle && idleAge < 15) || friendActive) {
      if (afkStreak !== 0) {
        ctx.state.setScratch("lm_afk_streak", 0);
        afkStreak = 0;
      }
    }

    var requiredCooldownSec = BACKOFF_SEC[Math.min(afkStreak, BACKOFF_SEC.length - 1)];
    if (lastEmitMs > 0 && (nowMs - lastEmitMs) < requiredCooldownSec * 1000) {
      return "SUCCESS";
    }

    // Hard pause unacknowledged idle impulses after full AFK backoff escalation unless friend becomes active again
    if (afkStreak >= BACKOFF_SEC.length && isIdle && !friendActive) {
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

    // 1. Curiosity spark from genuine novelty (biome shift, new distinct sound, or high curiosity)
    var curiosity = typeof drives.curiosity === "number" ? drives.curiosity : 0.35;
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

    if (curiosity >= 0.70 || placeChanged || (notableSound !== "" && isIdle)) {
      var reason = placeChanged ? "biome_shift" : (notableSound ? "notable_sound" : "high_curiosity");
      ctx.state.setScratch("lm_noted_place", curPlace);
      ctx.state.setScratch("lm_impulse_last_ms", nowMs);
      if (notableSound) {
        seenArr.push(notableSound);
        if (seenArr.length > 16) seenArr = seenArr.slice(seenArr.length - 16);
        ctx.state.setScratch("lm_seen_sounds", seenArr.join(","));
        ctx.state.setScratch("lm_seen_sounds_reset_ms", seenSoundsResetMs > 0 && (nowMs - seenSoundsResetMs) < 180000 ? seenSoundsResetMs : nowMs);
      }
      if (curiosity >= 0.70) {
        ctx.state.patchDrives({ curiosity: Math.round(Math.max(0.25, curiosity - 0.30) * 1000) / 1000 });
      }
      if (isIdle && !friendActive) {
        ctx.state.setScratch("lm_afk_streak", afkStreak + 1);
      }
      ctx.events.publishCognitive(
        "curiosity_spark",
        "lm_curiosity",
        "Curiosity sparked (" + reason + (curBiome ? " in " + curBiome : "") + ")",
        {
          reason: reason,
          biome: curBiome,
          dimension: curDim,
          sound: notableSound,
          curiosity: curiosity,
          friend_visible: friendVisible
        },
        requiredCooldownSec
      );
      return "SUCCESS";
    }

    // 2. Boredom impulse with exponential AFK backoff (120s -> 300s -> 600s -> pause)
    var boredom = typeof drives.boredom === "number" ? drives.boredom : 0.15;
    if (afkStreak < BACKOFF_SEC.length && isIdle && queueEmpty && idleAge >= 90 && boredom >= 0.72) {
      ctx.state.setScratch("lm_impulse_last_ms", nowMs);
      ctx.state.setScratch("lm_afk_streak", afkStreak + 1);
      ctx.events.publishCognitive(
        "boredom_impulse",
        "lm_boredom",
        "Restless after " + Math.round(idleAge) + "s idle; feels like taking own initiative.",
        {
          idle_sec: Math.round(idleAge),
          boredom: boredom,
          autonomy: typeof drives.autonomy === "number" ? drives.autonomy : 0.65,
          afk_streak: afkStreak + 1,
          friend_visible: friendVisible
        },
        requiredCooldownSec
      );
    }
    return "SUCCESS";
  }
};
