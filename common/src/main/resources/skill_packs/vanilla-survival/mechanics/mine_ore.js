// @skill: Mine exposed surface/cave ore blocks nearby using best tool
// @params: { block?: "_ore", radius?: 16 }
// @limits: Only mines reachable blocks within y+-6; does not craft a pickaxe or dig staircase shafts downward yet — upgrade into skills/ when mining underground ore!
var bt = require("core/bt");
var Status = bt.Status;
var blackboard = require("mechanics/blackboard");

var approachKey = "";
var approachTicks = 0;
var dropChaseId = -1;
var dropChaseTicks = 0;

function eyeDistSq(ctx, bx, by, bz) {
  var dx = (bx + 0.5) - ctx.self.x;
  var dy = (by + 0.5) - ctx.self.eyeY;
  var dz = (bz + 0.5) - ctx.self.z;
  return dx * dx + dy * dy + dz * dz;
}

function findReachableDrop(ctx, maxDist) {
  var drops = ctx.sensors.scanEntities("item", maxDist || 5.0, false, 6);
  if (!drops || drops.length === 0) return null;
  for (var i = 0; i < drops.length; i++) {
    var d = drops[i];
    if (d.distance <= 1.2) continue;
    if (Math.abs(d.y - ctx.self.y) > 2.0) continue;
    if (blackboard.isEntityIgnored(d.id)) continue;
    return d;
  }
  return null;
}

function findFirstReachable(ctx, blockFilter, radius) {
  var candidates = ctx.sensors.scanBlocks(blockFilter, radius, 6, 16);
  for (var i = 0; i < candidates.length; i++) {
    var b = candidates[i];
    if (b.y > ctx.self.y + 3.8) {
      blackboard.markUnreachable(b.x, b.y, b.z, 60000);
      continue;
    }
    if (blackboard.isUnreachable(b.x, b.y, b.z)) continue;
    return b;
  }
  return null;
}

module.exports = {
  tick: function(ctx, params) {
    if (ctx.self.creative && !(params && params.allowCreative)) {
      ctx.events.notifyOnce("creative_no_drops", "Skipping survival mine_ore in Creative mode (blocks drop no items).", 60);
      return Status.FAILURE;
    }
    var blockFilter = params.block || "_ore";
    var radius = params.radius || 16;

    var drop = findReachableDrop(ctx, 5.0);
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

    var ore = findFirstReachable(ctx, blockFilter, radius);
    if (!ore) {
      ctx.events.notifyOnce("no_matching_blocks", "No reachable '" + blockFilter + "' blocks within " + radius + "m", 30);
      return Status.FAILURE;
    }

    if (eyeDistSq(ctx, ore.x, ore.y, ore.z) > 18.5) {
      var k = ore.x + "," + ore.y + "," + ore.z;
      approachTicks = (k === approachKey) ? (approachTicks + 1) : 0;
      approachKey = k;
      ctx.look.at(ore.x + 0.5, ore.y + 0.5, ore.z + 0.5, 28.0);
      var navStatus = ctx.motor.nav.pathToStatus(ctx, ore.x + 0.5, ore.y, ore.z + 0.5, false, 2.4);
      if (navStatus === "STUCK" || approachTicks > 90) {
        blackboard.markUnreachable(ore.x, ore.y, ore.z, 90000);
        ctx.motor.nav.resetStuck();
        approachTicks = 0;
        return Status.RUNNING;
      }
      return Status.RUNNING;
    }

    approachTicks = 0;
    ctx.move.stop();
    if (typeof ctx.sensors.canBreakWithHeldItem === "function" && !ctx.sensors.canBreakWithHeldItem(ore.x, ore.y, ore.z)) {
      ctx.motor.inv.equipBestToolFor(ctx, ore.x, ore.y, ore.z, 2);
      if (!ctx.sensors.canBreakWithHeldItem(ore.x, ore.y, ore.z)) {
        blackboard.markUnreachable(ore.x, ore.y, ore.z, 90000);
        return Status.RUNNING;
      }
    }
    var broken = ctx.hands.mineBlock(ore.x, ore.y, ore.z);
    if (broken) {
      ctx.events.logActivity("Mined " + ore.id + " at (" + ore.x + ", " + ore.y + ", " + ore.z + ")");
    }
    return Status.RUNNING;
  }
};
