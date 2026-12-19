var inv = require("motor/inventory_ops");

var lastTrackedIntentId = "";

function inferExpectedType(intent, exp) {
  if (exp && exp.type) return String(exp.type);
  if (exp && exp.item) return "item_gain";
  var beh = intent && intent.behavior ? String(intent.behavior) : "";
  if (beh.indexOf("builder_survival") !== -1 || beh.indexOf("build_shelter") !== -1) {
    return "structure_complete";
  }
  return "";
}

function isProtectedPos(ctx, x, y, z) {
  try {
    return !!(ctx.map && typeof ctx.map.isProtected === "function" && ctx.map.isProtected(x, y, z));
  } catch (e) {
    return false;
  }
}

function runCleanlinessWatchdog(ctx) {
  if (!ctx || !ctx.sensors || typeof ctx.sensors.scanEntities !== "function") return;
  var threatNear = (ctx.sensors.scanEntities("monster", 14.0, true, 1) || []).length > 0;
  if (threatNear) return;

  var drops = ctx.sensors.scanEntities("item", 12.0, true, 32) || [];
  var unprotectedDrops = 0;
  for (var i = 0; i < drops.length; i++) {
    var d = drops[i];
    if (!isProtectedPos(ctx, Math.floor(d.x), Math.floor(d.y), Math.floor(d.z))) {
      unprotectedDrops++;
    }
  }
  if (unprotectedDrops >= 6 && ctx.events && typeof ctx.events.publishCognitive === "function") {
    ctx.events.publishCognitive(
      "uncollected_drops",
      "uncollected_drops",
      unprotectedDrops + " unprotected item drops left nearby within 12m.",
      { unprotected_drops: unprotectedDrops, radius: 12 },
      90
    );
  }

  if (ctx.events && typeof ctx.events.getActionTelemetry === "function"
      && typeof ctx.sensors.getBlockId === "function") {
    var tel = ctx.events.getActionTelemetry() || {};
    var notable = tel.recent_notable_placements || [];
    var now = Date.now();
    var seen = {};
    var strayTables = [];
    for (var j = 0; j < notable.length; j++) {
      var nb = notable[j];
      if (!nb || nb.id !== "minecraft:crafting_table") continue;
      if (nb.timestampMs && now - nb.timestampMs > 300000) continue;
      var key = nb.x + "," + nb.y + "," + nb.z;
      if (seen[key]) continue;
      seen[key] = true;
      if (isProtectedPos(ctx, nb.x, nb.y, nb.z)) continue;
      if (String(ctx.sensors.getBlockId(nb.x, nb.y, nb.z) || "") === "minecraft:crafting_table") {
        strayTables.push({ x: nb.x, y: nb.y, z: nb.z });
      }
    }
    if (strayTables.length >= 2 && typeof ctx.events.publishCognitive === "function") {
      ctx.events.publishCognitive(
        "field_stations_left",
        "field_tables",
        strayTables.length + " temporary crafting_table(s) left outside protected zones.",
        { count: strayTables.length, coords: strayTables.slice(0, 6) },
        120
      );
    }
  }
}

module.exports = {
  tick: function(ctx) {
    if (ctx.events && typeof ctx.events.getRepeatedActivity === "function") {
      var rep = ctx.events.getRepeatedActivity();
      if (rep && rep.count >= 6 && rep.text) {
        var repDiag = "Behavior appears stuck repeating '" + rep.text + "' x" + rep.count + " in a row.";
        ctx.events.clearRepeatedActivity();
        ctx.state.pushStm("stalled", repDiag);
        ctx.events.publishCognitive("action_stalled", "repeat_loop", repDiag, {
          repeated_activity: rep.text,
          count: rep.count
        }, 35);
        return;
      }
    }

    runCleanlinessWatchdog(ctx);

    var wm = ctx.state.getWm();
    if (!wm || !wm.intention || wm.intention.status !== "active") {
      if (lastTrackedIntentId) {
        ctx.state.setScratch("aa_track_" + lastTrackedIntentId, null);
        lastTrackedIntentId = "";
      }
      return;
    }

    var intent = wm.intention;
    var curId = intent.id || "default";
    if (lastTrackedIntentId && lastTrackedIntentId !== curId) {
      ctx.state.setScratch("aa_track_" + lastTrackedIntentId, null);
    }
    lastTrackedIntentId = curId;

    var exp = intent.expectedDelta || {};
    var expType = inferExpectedType(intent, exp);
    if (!expType || expType === "none") return;

    var now = Date.now();
    var trackKey = "aa_track_" + curId;
    var tr = ctx.state.getScratch(trackKey, null);

    if (expType === "item_gain") {
      var curCount = inv.countItem(ctx, exp.item || "");
      if (!tr || tr.prevCount === undefined) {
        ctx.state.setScratch(trackKey, { prevCount: curCount, totalGained: 0, lastProgMs: now });
        return;
      }
      var changed = false;
      if (curCount > tr.prevCount) {
        tr.totalGained = (tr.totalGained || 0) + (curCount - tr.prevCount);
        tr.lastProgMs = now;
        changed = true;
      }
      if (curCount !== tr.prevCount) {
        tr.prevCount = curCount;
        changed = true;
      }
      if (changed) {
        ctx.state.setScratch(trackKey, tr);
      }

      var target = exp.target || 16;
      if (tr.totalGained >= target) {
        ctx.state.patchIntentionStatus("completed", "Collected +" + tr.totalGained + " " + exp.item);
        ctx.state.pushStm("completed", "Finished goal: " + intent.goal + " (+" + tr.totalGained + " " + exp.item + ")");
        ctx.events.publishCognitive("goal_completed", intent.id || "goal", "Goal completed: " + intent.goal, {
          id: intent.id, item: exp.item, gained: tr.totalGained
        }, 10);
        return;
      }

      var timeoutMs = (exp.timeoutSec || 22) * 1000;
      if (now - tr.lastProgMs >= timeoutMs) {
        var surfaceMatches = ctx.sensors.scanSurfaceBlocks(exp.item || "", 64, 3);
        var diag = surfaceMatches.length > 0
            ? "No progress in " + (timeoutMs / 1000) + "s; nearest surface match is " + Math.round(surfaceMatches[0].distance) + "m away."
            : "No progress in " + (timeoutMs / 1000) + "s and no '" + exp.item + "' found within 64m.";
        ctx.state.patchIntentionStatus("stalled", diag);
        ctx.state.pushStm("stalled", "Stalled on '" + intent.goal + "': " + diag);
        ctx.events.publishCognitive("action_stalled", intent.id || "stall", diag, {
          id: intent.id, goal: intent.goal, gained: tr.totalGained, target: target,
          nearest_surface_dist: surfaceMatches.length > 0 ? Math.round(surfaceMatches[0].distance) : -1
        }, 30);
      }
    } else if (expType === "structure_complete") {
      var bp = ctx.state.getScratch("shelter_blueprint", null);
      var placed = bp ? (bp.placedCount || 0) : 0;
      if (bp && bp.completed && (!bp.intentionId || bp.intentionId === intent.id)) {
        ctx.state.patchIntentionStatus("completed", "Structure complete (" + placed + " blocks)");
        return;
      }
      if (!tr || tr.lastPlaced === undefined) {
        ctx.state.setScratch(trackKey, { lastPlaced: placed, lastProgMs: now });
        return;
      }
      var activeBranch = String(ctx.self.activeBranch || "");
      if (activeBranch.indexOf("chop_tree") !== -1 || activeBranch.indexOf("craft_gear") !== -1) {
        tr.lastProgMs = now;
        ctx.state.setScratch(trackKey, tr);
        return;
      }
      if (placed > tr.lastPlaced) {
        tr.lastPlaced = placed;
        tr.lastProgMs = now;
        ctx.state.setScratch(trackKey, tr);
        return;
      }
      var sTimeoutMs = (exp.timeoutSec || 45) * 1000;
      if (now - tr.lastProgMs >= sTimeoutMs) {
        var sDiag = "No blocks placed on structure in " + (sTimeoutMs / 1000) + "s (placed=" + placed + ").";
        ctx.state.patchIntentionStatus("stalled", sDiag);
        ctx.state.pushStm("stalled", sDiag);
        ctx.events.publishCognitive("action_stalled", intent.id || "structure_stall", sDiag, {
          id: intent.id, goal: intent.goal, placed: placed
        }, 35);
      }
    }
  }
};
