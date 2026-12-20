var bootedAtMs = Date.now();
var lastImpulseMs = 0;
var lastDuskImpulseAtMs = 0;
var lastSleepImpulseAtMs = 0;
var IMPULSE_COOLDOWN_MS = 70000;
var WARMUP_MS = 25000;

function isPassiveBranch(branch) {
  var b = String(branch || "idle");
  return b === "idle" || b === "kernel/idle" || b === "paused"
      || (b.length >= 5 && b.indexOf("/idle", b.length - 5) !== -1)
      || b.indexOf("idle_companion") !== -1
      || b.indexOf("follow_friend") !== -1
      || b.indexOf("free_wander") !== -1;
}

function isPassiveIntention(wm) {
  if (!wm || !wm.intention || wm.intention.status !== "active") return true;
  var g = wm.intention.params && wm.intention.params.goal;
  var kind = (g && g.kind) ? String(g.kind).toLowerCase() : "";
  return kind === "" || kind === "idle" || kind === "none" || kind === "follow";
}

function collectNeeds(ctx) {
  var needs = [];
  if (ctx.self.creative) {
    return needs;
  }
  var slots = ctx.sensors.getInventorySlots();
  var hasPick = false;
  var hasAxe = false;
  var hasTorch = false;
  var hasArmor = false;
  var safeFoodCount = 0;

  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    var id = String(s.id);
    if ((typeof s.hasTag === "function" && s.hasTag("#minecraft:pickaxes")) || id.indexOf("_pickaxe") !== -1) hasPick = true;
    if ((typeof s.hasTag === "function" && s.hasTag("#minecraft:axes")) || (id.indexOf("_axe") !== -1 && id.indexOf("pickaxe") === -1)) hasAxe = true;
    if (id.indexOf("torch") !== -1) hasTorch = true;
    if ((s.slot >= 36 && s.slot <= 39) || (s.armorValue && s.armorValue > 0)) hasArmor = true;
    if (s.isFood && !s.hasHarmfulEffect) safeFoodCount += s.count;
  }

  if (!hasPick) needs.push("no_pickaxe");
  if (!hasAxe) needs.push("no_axe");
  if (!hasTorch) needs.push("no_torches");
  if (!hasArmor) needs.push("no_armor");
  if (safeFoodCount < 4) needs.push("low_food");

  var dt = ctx.sensors.dayTime;
  if (dt >= 11000 && dt < 13500) needs.push("night_approaching");
  else if (ctx.sensors.night) needs.push("night_now");

  if (ctx.self.timeSinceRest >= 60000) {
    needs.push("insomnia_phantom_risk");
  }
  if ((ctx.sensors.night || dt >= 12500) && typeof ctx.sensors.isBedSafeInDimension === "function"
      && ctx.sensors.isBedSafeInDimension() && !ctx.self.sleeping) {
    needs.push("should_sleep");
  }
  return needs;
}

function collectNearbyCues(ctx) {
  var cues = [];
  var animals = ctx.sensors.scanEntities("animal", 18.0, true, 3);
  if (animals && animals.length > 0) {
    cues.push("animals:" + animals[0].type + "(" + Math.round(animals[0].distance) + "m)");
  }
  var ores = ctx.sensors.scanVisibleBlocks("_ore", 12, 6, 3, 0);
  if (ores && ores.length > 0) {
    var dy = Math.round(ores[0].y - ctx.self.y);
    cues.push("ore:" + ores[0].id + "(dist=" + Math.round(ores[0].distance) + "m,dy=" + dy + ")");
  }
  var trees = ctx.sensors.scanVisibleBlocks("#minecraft:logs", 16, 4, 1, 0);
  if (trees && trees.length > 0) {
    cues.push("trees_nearby(" + Math.round(trees[0].distance) + "m)");
  }
  if (ctx.friend && ctx.friend.present) {
    cues.push("friend_dist=" + Math.round(ctx.friend.distance) + "m");
  }
  return cues;
}

module.exports = {
  tick: function(ctx, opts) {
    var now = Date.now();
    var cfg = opts || {};
    var warmupMs = cfg.warmupMs !== undefined ? cfg.warmupMs : WARMUP_MS;
    var cooldownMs = cfg.cooldownMs !== undefined ? cfg.cooldownMs : IMPULSE_COOLDOWN_MS;
    if (now - bootedAtMs < warmupMs) return;
    if (now - lastImpulseMs < cooldownMs) return;

    var threatNear = !ctx.self.creative && ctx.sensors.scanEntities("monster", 16.0, true, 1).length > 0;
    if (threatNear) return;

    var wm = ctx.state.getWm();
    var drives = (wm && wm.drives) ? wm.drives : {};
    var boredom = drives.boredom !== undefined ? drives.boredom : 0.0;
    var curiosity = drives.curiosity !== undefined ? drives.curiosity : 0.5;
    var social = drives.social_affinity !== undefined ? drives.social_affinity
        : (drives.social !== undefined ? drives.social : 0.2);

    var branch = ctx.self.activeBranch !== undefined ? String(ctx.self.activeBranch) : "idle";
    var behavior = ctx.self.activeBehavior !== undefined ? String(ctx.self.activeBehavior) : "";
    var actAgeSec = ctx.self.lastActivityAgeSec !== undefined ? Number(ctx.self.lastActivityAgeSec) : 30.0;
    var passive = isPassiveBranch(branch) || isPassiveIntention(wm);

    if (!passive && actAgeSec < 25.0) return;

    var dt = ctx.sensors.dayTime;
    var bedSafe = typeof ctx.sensors.isBedSafeInDimension === "function" ? ctx.sensors.isBedSafeInDimension() : true;
    var needSleep = !ctx.self.creative && (ctx.sensors.night || ctx.self.timeSinceRest >= 65000) && bedSafe && !ctx.self.sleeping && passive && (now - lastSleepImpulseAtMs > 300000);
    var duskPrep = !ctx.self.creative && (dt >= 11000 && dt < 13200) && (now - lastDuskImpulseAtMs > 300000);

    var triggerReason = "";
    if (needSleep) {
      triggerReason = "need_sleep";
    } else if (boredom >= 0.55) {
      triggerReason = "bored_or_passive";
    } else if (curiosity >= 0.85 && actAgeSec >= 35.0) {
      triggerReason = "high_curiosity";
    } else if (duskPrep) {
      triggerReason = "night_approaching";
    } else if (social >= 0.70 && passive && ctx.friend && ctx.friend.present) {
      triggerReason = "social_check_in";
    }

    if (!triggerReason) return;

    var needs = collectNeeds(ctx);
    var cues = collectNearbyCues(ctx);
    var selfGoals = (wm && wm.selfGoals) ? wm.selfGoals : [];

    lastImpulseMs = now;
    if (triggerReason === "night_approaching") lastDuskImpulseAtMs = now;
    if (triggerReason === "need_sleep") lastSleepImpulseAtMs = now;

    var summary = "Autonomous thought (" + triggerReason + "): branch=" + branch
        + ", boredom=" + boredom + ", curiosity=" + curiosity
        + (needs.length > 0 ? (", needs=[" + needs.join(",") + "]") : "")
        + (cues.length > 0 ? (", nearby=[" + cues.join(",") + "]") : "");

    ctx.events.publishCognitive("autonomous_impulse", "self_thought", summary, {
      reason: triggerReason,
      active_behavior: behavior,
      active_branch: branch,
      idle_sec: Math.round(actAgeSec),
      drives: drives,
      needs: needs,
      nearby_cues: cues,
      self_goals: selfGoals
    }, 65);

    ctx.state.patchDrives({ boredom: Math.min(boredom, 0.20) });
  }
};
