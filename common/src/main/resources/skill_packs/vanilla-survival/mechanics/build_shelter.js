// @skill: Build a 5x5x3 wooden cabin shell (walls, doorway, 2 windows, roof) persisted in scratchpad
// @params: { minPlanks?: 16 }
// @limits: Shell only — does not lay floors, place doors/torches/beds, or clear hillsides automatically
var bt = require("core/bt");
var Status = bt.Status;
var inv = require("motor/inventory_ops");

var localBp = null;
var cachedBlocks = null;
var savedPlacedSnapshot = -1;
var targetBlockKey = "";
var targetBlockTicks = 0;

function isReplaceableAt(ctx, x, y, z) {
  return !!ctx.sensors.canBeReplaced(x, y, z);
}

function overlapsBody(ctx, bx, by, bz) {
  var minX = ctx.self.x - 0.34;
  var maxX = ctx.self.x + 0.34;
  var minY = ctx.self.bbMinY;
  var maxY = minY + 1.82;
  var minZ = ctx.self.z - 0.34;
  var maxZ = ctx.self.z + 0.34;
  return maxX > bx && minX < bx + 1 && maxY > by && minY < by + 1 && maxZ > bz && minZ < bz + 1;
}

function eyeDistSq(ctx, bx, by, bz) {
  var dx = (bx + 0.5) - ctx.self.x;
  var dy = (by + 0.5) - ctx.self.eyeY;
  var dz = (bz + 0.5) - ctx.self.z;
  return dx * dx + dy * dy + dz * dz;
}

function generateShelterBlocks(ax, ay, az) {
  var list = [];
  for (var x = 0; x <= 4; x++) {
    for (var z = 0; z <= 4; z++) {
      var edge = (x === 0 || x === 4 || z === 0 || z === 4);
      if (!edge) continue;
      if (x === 2 && z === 0) continue;
      list.push({ x: ax + x, y: ay, z: az + z });
    }
  }
  for (var x1 = 0; x1 <= 4; x1++) {
    for (var z1 = 0; z1 <= 4; z1++) {
      var edge1 = (x1 === 0 || x1 === 4 || z1 === 0 || z1 === 4);
      if (!edge1) continue;
      if ((x1 === 2 && z1 === 0) || (x1 === 0 && z1 === 2) || (x1 === 4 && z1 === 2)) continue;
      list.push({ x: ax + x1, y: ay + 1, z: az + z1 });
    }
  }
  var topRing = [
    [0,0],[1,0],[3,0],[4,0],[2,0],
    [0,1],[0,2],[0,3],[0,4],
    [4,1],[4,2],[4,3],[4,4],
    [1,4],[2,4],[3,4]
  ];
  for (var t = 0; t < topRing.length; t++) {
    list.push({ x: ax + topRing[t][0], y: ay + 2, z: az + topRing[t][1] });
  }
  var roofCols = [0, 4, 1, 3, 2];
  for (var ci = 0; ci < roofCols.length; ci++) {
    var rx = roofCols[ci];
    for (var rz = 0; rz <= 4; rz++) {
      list.push({ x: ax + rx, y: ay + 3, z: az + rz });
    }
  }
  return list;
}

function chooseBestAnchor(ctx) {
  var bx = Math.floor(ctx.self.x);
  var by = Math.floor(ctx.self.y);
  var bz = Math.floor(ctx.self.z);
  var candidates = [
    { ax: bx + 2, ay: by, az: bz - 2 },
    { ax: bx - 6, ay: by, az: bz - 2 },
    { ax: bx - 2, ay: by, az: bz + 2 },
    { ax: bx - 2, ay: by, az: bz - 6 }
  ];
  var best = candidates[0];
  var bestPenalty = 999999;
  for (var c = 0; c < candidates.length; c++) {
    var cand = candidates[c];
    var penalty = 0;
    for (var x = 0; x <= 4; x++) {
      for (var z = 0; z <= 4; z++) {
        var edge = (x === 0 || x === 4 || z === 0 || z === 4);
        var wx = cand.ax + x;
        var wy = cand.ay;
        var wz = cand.az + z;
        if (ctx.map && typeof ctx.map.isProtected === "function" && ctx.map.isProtected(wx, wy, wz)) {
          penalty += 1000;
        }
        if (!isReplaceableAt(ctx, wx, wy, wz)) {
          var hasBe = typeof ctx.sensors.hasBlockEntity === "function" && ctx.sensors.hasBlockEntity(wx, wy, wz);
          penalty += hasBe ? 20 : (edge ? 4 : 2);
        }
        if (edge && isReplaceableAt(ctx, wx, wy - 1, wz)) {
          penalty += 3;
        }
      }
    }
    if (penalty < bestPenalty) {
      bestPenalty = penalty;
      best = cand;
    }
  }
  return best;
}

function ensureBlueprint(ctx) {
  var wm = ctx.state.getWm ? ctx.state.getWm() : null;
  var curIntentId = (wm && wm.intention && wm.intention.id) ? String(wm.intention.id) : "";
  if (!localBp) {
    localBp = ctx.state.getScratch("shelter_blueprint", null);
    if (localBp && localBp.ax !== undefined) {
      cachedBlocks = generateShelterBlocks(localBp.ax, localBp.ay, localBp.az);
      savedPlacedSnapshot = localBp.placedCount || 0;
    }
  }
  if (localBp && localBp.completed && curIntentId && localBp.intentionId && localBp.intentionId !== curIntentId) {
    localBp = null;
  }
  if (!localBp) {
    var anchor = chooseBestAnchor(ctx);
    localBp = {
      ax: anchor.ax, ay: anchor.ay, az: anchor.az,
      intentionId: curIntentId,
      placedCount: 0,
      completed: false,
      skipped: {}
    };
    cachedBlocks = generateShelterBlocks(anchor.ax, anchor.ay, anchor.az);
    savedPlacedSnapshot = 0;
    ctx.state.setScratch("shelter_blueprint", localBp);
    ctx.events.logActivity("Started 5x5 wooden shelter blueprint at (" + anchor.ax + ", " + anchor.ay + ", " + anchor.az + ")");
  }
  return localBp;
}

module.exports = {
  tick: function(ctx, params) {
    var cfg = params || {};
    var minPlanks = cfg.minPlanks !== undefined ? cfg.minPlanks : 16;
    var bp = ensureBlueprint(ctx);
    if (bp.completed) {
      return Status.FAILURE;
    }

    var pending = null;
    var remainingCount = 0;
    var builtCount = 0;
    var skipped = bp.skipped || {};

    for (var i = 0; i < cachedBlocks.length; i++) {
      var b = cachedBlocks[i];
      var k = b.x + "," + b.y + "," + b.z;
      if (!isReplaceableAt(ctx, b.x, b.y, b.z)) {
        builtCount++;
        continue;
      }
      if (skipped[k]) continue;
      if (ctx.map && typeof ctx.map.isProtected === "function" && ctx.map.isProtected(b.x, b.y, b.z)) {
        skipped[k] = true;
        continue;
      }
      remainingCount++;
      if (!pending && ctx.motor.place.findSupportFace(ctx, b.x, b.y, b.z)) {
        pending = b;
      }
    }

    bp.placedCount = builtCount;
    if (Math.abs(builtCount - savedPlacedSnapshot) >= 4) {
      savedPlacedSnapshot = builtCount;
      ctx.state.setScratch("shelter_blueprint", bp);
    }

    if (remainingCount === 0) {
      bp.completed = true;
      bp.placedCount = builtCount;
      ctx.state.setScratch("shelter_blueprint", bp);
      ctx.state.patchIntentionStatus("completed", "Built 5x5 wooden shelter (" + builtCount + " blocks)");
      ctx.state.pushStm("completed", "Built 5x5 wooden shelter at (" + bp.ax + "," + bp.ay + "," + bp.az + ")");
      ctx.events.publishCognitive("goal_completed", "build_shelter", "Finished 5x5 wooden shelter at (" + bp.ax + "," + bp.ay + "," + bp.az + ")!", {
        ax: bp.ax, ay: bp.ay, az: bp.az, placed: builtCount
      }, 30);
      return Status.SUCCESS;
    }

    if (!pending) {
      ctx.events.reportOutcome({ completed: false, reason: "no_supported_blocks", remaining: remainingCount, placed: builtCount });
      return Status.FAILURE;
    }

    var planks = inv.countByTag(ctx, "#minecraft:planks");
    var logs = inv.countByTag(ctx, "#minecraft:logs");
    var totalWood = planks + logs * 4;

    var siteDx = (bp.ax + 2.5) - ctx.self.x;
    var siteDz = (bp.az + 2.5) - ctx.self.z;
    var nearSite = (siteDx * siteDx + siteDz * siteDz) <= 121.0;

    if (totalWood === 0) {
      return Status.FAILURE;
    }
    if (!nearSite && totalWood < Math.min(minPlanks, remainingCount)) {
      return Status.FAILURE;
    }
    if (planks < 4 && logs > 0) {
      var toCraft = Math.min(logs, Math.max(1, Math.min(4, Math.ceil(remainingCount / 4))));
      if (inv.craft(ctx, "_planks", toCraft) > 0) {
        ctx.events.logActivity("Crafted planks for shelter (" + toCraft + " logs)");
        return Status.RUNNING;
      }
    }
    if (inv.countByTag(ctx, "#minecraft:planks") === 0) {
      return Status.FAILURE;
    }

    var pk = pending.x + "," + pending.y + "," + pending.z;
    if (pk === targetBlockKey) {
      targetBlockTicks++;
    } else {
      targetBlockKey = pk;
      targetBlockTicks = 1;
    }

    if (overlapsBody(ctx, pending.x, pending.y, pending.z)) {
      ctx.motor.nav.awayFrom(ctx, pending.x + 0.5, pending.y, pending.z + 0.5, false);
      if (targetBlockTicks > 45) {
        bp.skipped[pk] = true;
        targetBlockTicks = 0;
      }
      return Status.RUNNING;
    }

    var distSq = eyeDistSq(ctx, pending.x, pending.y, pending.z);
    if (distSq > 16.5) {
      ctx.look.at(pending.x + 0.5, pending.y + 0.5, pending.z + 0.5, 28.0);
      var navSt = ctx.motor.nav.pathToStatus(ctx, pending.x + 0.5, bp.ay, pending.z + 0.5, distSq > 144.0, 2.6);
      if (navSt === "STUCK" || targetBlockTicks > 55) {
        bp.skipped[pk] = true;
        ctx.motor.nav.resetStuck();
        targetBlockTicks = 0;
      }
      return Status.RUNNING;
    }

    ctx.move.stop();
    ctx.motor.place.placeAt(ctx, pending.x, pending.y, pending.z, "#minecraft:planks");
    if (!isReplaceableAt(ctx, pending.x, pending.y, pending.z)) {
      targetBlockTicks = 0;
      return Status.RUNNING;
    }
    if (targetBlockTicks > 30) {
      bp.skipped[pk] = true;
      targetBlockTicks = 0;
    }
    return Status.RUNNING;
  }
};
