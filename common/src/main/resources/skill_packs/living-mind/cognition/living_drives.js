// @skill: Mod-agnostic 1Hz living-mind drives updater (curiosity, boredom, autonomy, social_affinity + bounded mood/relationship baselines).
// Runs cleanly on top of any profile (tabula_rasa, vanilla-survival, or modded packs) with ZERO hardcoded item/block/entity IDs.

function clamp01(v) {
  if (v < 0) return 0;
  if (v > 1) return 1;
  return Math.round(v * 1000) / 1000;
}

function isPassiveBranch(branch) {
  var b = String(branch || "idle");
  return b === "idle" || b === "kernel/idle" || b === "idle_companion" || b === "paused"
    || (b.length >= 5 && b.slice(-5) === "/idle")
    || (b.length >= 15 && b.slice(-15) === "/idle_companion");
}

module.exports = {
  tick: function(ctx) {
    if (!ctx || !ctx.state || !ctx.self) return "SUCCESS";
    var wm = ctx.wm || {};
    var scratch = wm.scratchpad || {};
    var gt = (ctx.sensors && typeof ctx.sensors.getGameTime === "function") ? Number(ctx.sensors.getGameTime()) : 0;
    var lastGt = Number(scratch.lm_drives_last_gt || 0);
    if (gt > 0 && lastGt > 0 && gt >= lastGt && (gt - lastGt) < 100) {
      return "SUCCESS";
    }

    var drives = wm.drives || {};
    var curiosity = typeof drives.curiosity === "number" ? drives.curiosity : 0.35;
    var boredom = typeof drives.boredom === "number" ? drives.boredom : 0.15;
    var autonomy = typeof drives.autonomy === "number" ? drives.autonomy : 0.65;
    var social = typeof drives.social_affinity === "number" ? drives.social_affinity : 0.50;

    var curBiome = String(ctx.self.biome || "");
    var curDim = String(ctx.self.dimension || "");
    var seenKey = curDim + "|" + curBiome;
    var lastSeenPlace = String(scratch.lm_last_place || "");
    var placeChanged = (lastSeenPlace !== "" && lastSeenPlace !== seenKey);

    var queueEmpty = !ctx.queue || typeof ctx.queue.size !== "function" || ctx.queue.size() === 0;
    var intentActive = !!(wm.intention && wm.intention.status === "active");
    var isIdle = isPassiveBranch(ctx.self.activeBranch) || (queueEmpty && !intentActive);
    var idleAge = Number(ctx.self.lastActivityAgeSec || 0);

    var f = ctx.friend || {};
    var friendVisible = !!(f.present && f.sameDimension && f.visible);
    var friendMovingFast = friendVisible && (Math.abs(Number(f.vx || 0)) + Math.abs(Number(f.vy || 0)) + Math.abs(Number(f.vz || 0)) > 0.10);

    if (placeChanged) {
      curiosity = clamp01(curiosity + 0.22);
      boredom = clamp01(boredom - 0.15);
    } else if (isIdle && idleAge >= 30) {
      boredom = clamp01(boredom + 0.06);
      // Do NOT ramp curiosity infinitely during pure idle; cap gentle passive curiosity below 0.62
      curiosity = clamp01(curiosity < 0.60 ? curiosity + 0.01 : curiosity * 0.99);
    } else if (!isIdle) {
      boredom = clamp01(boredom - 0.10);
      curiosity = clamp01(curiosity - 0.02);
    } else {
      curiosity = clamp01(curiosity * 0.98 + 0.005);
    }

    if (friendVisible) {
      social = clamp01(social + (friendMovingFast ? 0.03 : 0.015));
    } else if (isIdle && idleAge > 60) {
      autonomy = clamp01(autonomy + 0.02);
      social = clamp01(social - 0.005);
    }

    ctx.state.patchDrives({
      curiosity: curiosity,
      boredom: boredom,
      autonomy: autonomy,
      social_affinity: social
    });

    if (gt > 0) ctx.state.setScratch("lm_drives_last_gt", gt);
    if (seenKey !== lastSeenPlace) ctx.state.setScratch("lm_last_place", seenKey);

    var energy = clamp01(Number(ctx.self.health || 20) / Math.max(1, Number(ctx.self.maxHealth || 20)));
    ctx.state.patchMood({
      restlessness: boredom,
      curiosity_level: curiosity,
      energy: energy
    });

    if (friendVisible) {
      ctx.state.patchRelationship({
        company_warmth: social,
        last_seen_gt: gt
      });
    }
    return "SUCCESS";
  }
};
