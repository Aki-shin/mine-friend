// @skill: Search up to 64m for trees (#minecraft:logs), chop full trunk columns, pick up ground drops, optionally deliver batches
// @params: { radius?: 48, deliverBatch?: 0, allowPillar?: true }
// @limits: Does not replant saplings automatically yet — can be upgraded in skills/
var bt = require("core/bt");
var Status = bt.Status;
var inv = require("motor/inventory_ops");
var blackboard = require("mechanics/blackboard");

var state = "SEARCH";
var targetLog = null;
var stateTicks = 0;
var scanCooldown = 0;
var pillarPlaced = 0;
var deliverCooldownTicks = 0;
var ignoreDropsTicks = 0;
var dropChaseId = -1;
var dropChaseTicks = 0;

function eyeDistSq(ctx, bx, by, bz) {
  var dx = (bx + 0.5) - ctx.self.x;
  var dy = (by + 0.5) - ctx.self.eyeY;
  var dz = (bz + 0.5) - ctx.self.z;
  return dx * dx + dy * dy + dz * dz;
}

function isLogBlock(ctx, x, y, z) {
  if (typeof ctx.sensors.hasBlockTag === "function") {
    return ctx.sensors.hasBlockTag(x, y, z, "#minecraft:logs");
  }
  var id = String(ctx.sensors.getBlockId(x, y, z));
  return id.indexOf("_log") !== -1 || id.indexOf("_stem") !== -1;
}

function findReachableDrop(ctx, maxDist) {
  var drops = ctx.sensors.scanEntities("item", maxDist || 5.5, false, 6);
  if (!drops || drops.length === 0) return null;
  for (var i = 0; i < drops.length; i++) {
    var d = drops[i];
    if (d.distance <= 1.25) continue;
    if (Math.abs(d.y - ctx.self.y) > 2.0) continue;
    if (blackboard.isEntityIgnored(d.id)) continue;
    return d;
  }
  return null;
}

function pickBestTrunk(ctx, radius) {
  var nearLogs = ctx.sensors.scanBlocksByTag("#minecraft:logs", Math.min(24, radius), 4, 24);
  for (var i = 0; i < nearLogs.length; i++) {
    var b = nearLogs[i];
    if (b.y <= ctx.self.y + 3.6 && !blackboard.isUnreachable(b.x, b.y, b.z)) {
      return b;
    }
  }
  if (scanCooldown > 0) {
    scanCooldown--;
    return null;
  }
  scanCooldown = 15;
  var farLogs = ctx.sensors.scanSurfaceBlocksByTag("#minecraft:logs", Math.max(radius, 64), 16);
  for (var j = 0; j < farLogs.length; j++) {
    var fb = farLogs[j];
    if (!blackboard.isUnreachable(fb.x, fb.y, fb.z)) {
      return fb;
    }
  }
  return null;
}

function findNextColumnLog(ctx, baseX, baseZ) {
  var minY = Math.floor(ctx.self.y) - 1;
  var maxY = Math.floor(ctx.self.y) + 4;
  var higherCandidate = null;
  for (var y = minY; y <= maxY; y++) {
    for (var ox = -1; ox <= 1; ox++) {
      for (var oz = -1; oz <= 1; oz++) {
        var bx = baseX + ox;
        var bz = baseZ + oz;
        if (blackboard.isUnreachable(bx, y, bz)) continue;
        if (!isLogBlock(ctx, bx, y, bz)) continue;
        var id = String(ctx.sensors.getBlockId(bx, y, bz));
        if (eyeDistSq(ctx, bx, y, bz) <= 19.5) {
          return { x: bx, y: y, z: bz, id: id, reachable: true };
        }
        if (!higherCandidate && y > ctx.self.y + 3.5) {
          higherCandidate = { x: bx, y: y, z: bz, id: id, reachable: false };
        }
      }
    }
  }
  return higherCandidate;
}

module.exports = {
  tick: function(ctx, params) {
    var cfg = params || {};
    var radius = cfg.radius || 48;
    var deliverBatch = cfg.deliverBatch !== undefined ? cfg.deliverBatch : 0;
    var allowPillar = cfg.allowPillar !== false;
    stateTicks++;
    if (deliverCooldownTicks > 0) deliverCooldownTicks--;
    if (ignoreDropsTicks > 0) ignoreDropsTicks--;

    var logCount = inv.countByTag(ctx, "#minecraft:logs");

    if (state !== "DELIVER" && deliverBatch > 0 && deliverCooldownTicks <= 0 && logCount >= deliverBatch && ctx.friend.present && ctx.friend.distance < 32.0) {
      state = "DELIVER";
      stateTicks = 0;
    }

    if (state === "DELIVER") {
      if (!ctx.friend.present || logCount === 0 || stateTicks > 180) {
        state = "SEARCH";
        stateTicks = 0;
        deliverCooldownTicks = 200;
        return Status.FAILURE;
      }
      if (ctx.friend.distance > 2.8) {
        ctx.look.atFriend(28.0);
        ctx.motor.nav.pathToStatus(ctx, ctx.friend.x, ctx.friend.y, ctx.friend.z, true, 2.4);
        return Status.RUNNING;
      }
      ctx.move.stop();
      ctx.look.atFriend(35.0);
      if (inv.equipByTag(ctx, "#minecraft:logs")) {
        ctx.raw.dropSelected(true);
        ctx.events.logActivity("Delivered harvested logs to friend");
      }
      deliverCooldownTicks = 600;
      ignoreDropsTicks = 80;
      state = "SEARCH";
      stateTicks = 0;
      return Status.SUCCESS;
    }

    var drop = ignoreDropsTicks > 0 ? null : findReachableDrop(ctx, 5.5);
    if (drop) {
      if (drop.id === dropChaseId) {
        dropChaseTicks++;
      } else {
        dropChaseId = drop.id;
        dropChaseTicks = 1;
      }
      ctx.look.atEntity(drop, 30.0);
      var dStatus = ctx.motor.nav.pathToStatus(ctx, drop.x, drop.y, drop.z, false, 0.8);
      if (dStatus === "STUCK" || dropChaseTicks >= 50) {
        blackboard.markEntityIgnored(drop.id, 60000);
        ctx.motor.nav.resetStuck();
        dropChaseId = -1;
        dropChaseTicks = 0;
      } else {
        return Status.RUNNING;
      }
    } else {
      dropChaseId = -1;
      dropChaseTicks = 0;
    }

    if (state === "SEARCH" || !targetLog) {
      var found = pickBestTrunk(ctx, radius);
      if (!found) {
        ctx.events.notifyOnce("no_reachable_trees", "No reachable trees within " + Math.max(radius, 64) + "m", 35);
        return Status.FAILURE;
      }
      targetLog = found;
      pillarPlaced = 0;
      state = "APPROACH";
      stateTicks = 0;
    }

    if (state === "APPROACH") {
      var targetId = String(ctx.sensors.getBlockId(targetLog.x, targetLog.y, targetLog.z));
      if (targetId !== "occluded" && !isLogBlock(ctx, targetLog.x, targetLog.y, targetLog.z)) {
        state = "SEARCH";
        targetLog = null;
        return Status.RUNNING;
      }
      if (eyeDistSq(ctx, targetLog.x, targetLog.y, targetLog.z) <= 18.0
          || (stateTicks > 60 && eyeDistSq(ctx, targetLog.x, targetLog.y, targetLog.z) <= 27.0)) {
        state = "CHOP_COLUMN";
        stateTicks = 0;
      } else {
        ctx.look.at(targetLog.x + 0.5, targetLog.y + 0.5, targetLog.z + 0.5, 28.0);
        var navStatus = ctx.motor.nav.pathToStatus(ctx, targetLog.x + 0.5, targetLog.y, targetLog.z + 0.5, targetLog.distance > 12, 2.2);
        if (navStatus === "STUCK" || stateTicks > 140) {
          blackboard.markUnreachable(targetLog.x, targetLog.y, targetLog.z, 90000);
          ctx.motor.nav.resetStuck();
          targetLog = null;
          state = "SEARCH";
          stateTicks = 0;
          return Status.RUNNING;
        }
        return Status.RUNNING;
      }
    }

    if (state === "CHOP_COLUMN") {
      var nextBlock = findNextColumnLog(ctx, targetLog.x, targetLog.z);
      if (!nextBlock) {
        targetLog = null;
        state = "SEARCH";
        stateTicks = 0;
        return Status.SUCCESS;
      }
      if (!nextBlock.reachable) {
        if (allowPillar && pillarPlaced < 2) {
          var pRes = ctx.motor.place.pillarStep(ctx, null);
          if (pRes === "PLACED") {
            pillarPlaced++;
            return Status.RUNNING;
          }
          if (pRes === "JUMPING") {
            return Status.RUNNING;
          }
        }
        blackboard.markUnreachable(nextBlock.x, nextBlock.y, nextBlock.z, 90000);
        targetLog = null;
        state = "SEARCH";
        return Status.SUCCESS;
      }
      ctx.move.stop();
      if (stateTicks > 100) {
        blackboard.markUnreachable(nextBlock.x, nextBlock.y, nextBlock.z, 90000);
        targetLog = null;
        state = "SEARCH";
        stateTicks = 0;
        return Status.FAILURE;
      }
      var broken = ctx.hands.mineBlock(nextBlock.x, nextBlock.y, nextBlock.z);
      if (broken) {
        stateTicks = 0;
        ctx.events.logActivity("Chopped " + nextBlock.id + " at (" + nextBlock.x + ", " + nextBlock.y + ", " + nextBlock.z + ")");
      } else if (stateTicks > 25 && typeof ctx.sensors.hasBlockTag === "function" && typeof ctx.self.raycastLook === "function") {
        var hit = ctx.self.raycastLook(5.0, false);
        if (hit && hit.kind === "block" && ctx.sensors.hasBlockTag(hit.x, hit.y, hit.z, "#minecraft:leaves")) {
          ctx.hands.mineBlock(hit.x, hit.y, hit.z);
        }
      }
      return Status.RUNNING;
    }

    return Status.FAILURE;
  }
};
