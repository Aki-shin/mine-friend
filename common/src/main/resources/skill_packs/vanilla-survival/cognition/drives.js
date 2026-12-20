var lastBiome = "";
var biomeLastSeenMs = {};
var BIOME_STM_COOLDOWN_MS = 600000;

function clamp01(v) {
  return Math.max(0.0, Math.min(1.0, v));
}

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

module.exports = {
  tick: function(ctx) {
    var wm = ctx.state.getWm();
    var d = (wm && wm.drives) ? wm.drives : {};
    var caution = d.caution !== undefined ? d.caution : 0.25;
    var curiosity = d.curiosity !== undefined ? d.curiosity : 0.50;
    var boredom = d.boredom !== undefined ? d.boredom : 0.10;
    var social = d.social !== undefined ? d.social : 0.20;

    // 1. Caution rises at night, low HP, low food, or nearby hostiles (suppressed in Creative)
    var threatNear = !ctx.self.creative && ctx.sensors.scanEntities("monster", 16.0, true, 1).length > 0;
    var targetCaution = 0.15;
    if (!ctx.self.creative) {
      if (ctx.sensors.night) targetCaution += 0.25;
      if (ctx.self.health < 12) targetCaution += 0.30;
      if (ctx.self.food <= 6) targetCaution += 0.20;
      if (threatNear) targetCaution += 0.25;
    }
    caution += (clamp01(targetCaution) - caution) * 0.12;

    var scratch = (wm && wm.scratchpad) ? wm.scratchpad : {};
    var gt = (ctx.sensors && typeof ctx.sensors.getGameTime === "function") ? Number(ctx.sensors.getGameTime()) : 0;
    var lmFresh = scratch.lm_drives_last_gt && gt > 0 && gt >= Number(scratch.lm_drives_last_gt)
        && (gt - Number(scratch.lm_drives_last_gt)) < 240;
    if (lmFresh) {
      ctx.state.patchDrives({
        caution: Math.round(caution * 100) / 100
      });
      return;
    }

    // 2. Curiosity spikes on genuinely new biomes (10-min cooldown) and gently floats up in calm daytime
    var now = Date.now();
    var biome = String(ctx.self.biome || "");
    if (biome) {
      if (lastBiome && biome !== lastBiome) {
        biomeLastSeenMs[lastBiome] = now;
        var prevVisit = biomeLastSeenMs[biome] || 0;
        if (now - prevVisit >= BIOME_STM_COOLDOWN_MS) {
          curiosity = clamp01(curiosity + 0.35);
          ctx.state.pushStm("explore", "Entered biome " + biome);
        }
      } else if (!ctx.sensors.night && !threatNear) {
        curiosity = clamp01(curiosity + (0.65 - curiosity) * 0.015);
      } else {
        curiosity = clamp01(curiosity * 0.985 + 0.005);
      }
      biomeLastSeenMs[biome] = now;
      lastBiome = biome;
    }

    // 3. Boredom rises when standing idle OR merely tailing friend without real world activity
    var branch = ctx.self.activeBranch !== undefined ? String(ctx.self.activeBranch) : "idle";
    var actAgeSec = ctx.self.lastActivityAgeSec !== undefined ? Number(ctx.self.lastActivityAgeSec) : 30.0;
    var passive = isPassiveBranch(branch) || isPassiveIntention(wm);

    if (passive && !threatNear && actAgeSec >= 12.0) {
      boredom = clamp01(boredom + 0.02);
    } else if (!passive || threatNear || actAgeSec < 6.0) {
      boredom = clamp01(boredom - 0.06);
    }

    // 4. Social drive grows slowly when separated from friend, relaxes when close
    if (ctx.friend && ctx.friend.present) {
      if (ctx.friend.distance > 28.0) {
        social = clamp01(social + 0.006);
      } else if (ctx.friend.distance < 12.0) {
        social = clamp01(social - 0.03);
      }
    }

    ctx.state.patchDrives({
      caution: Math.round(caution * 100) / 100,
      curiosity: Math.round(curiosity * 100) / 100,
      boredom: Math.round(boredom * 100) / 100,
      social: Math.round(social * 100) / 100
    });
  }
};
