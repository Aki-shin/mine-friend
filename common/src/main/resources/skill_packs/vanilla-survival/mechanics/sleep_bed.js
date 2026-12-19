// @skill: Survivor sleep mechanic — finds or places a bed (#minecraft:beds), checks dimension safety & nearby monsters, sleeps through the night until dawn.
// @provides: ["sleep", "sleep:*"]
// @params: { radius?: 28, placeBed?: true, setSpawnOnly?: false }
var bt = require("core/bt");
var Status = bt.Status;
var inv = require("motor/inventory_ops");
var placeMod = require("motor/place_block");
var blackboard = require("mechanics/blackboard");

var wasSleeping = false;
var targetBed = null;
var approachTicks = 0;
var lastInteractTick = -999;
var tickCounter = 0;
var interactAttempts = 0;

function resetState() {
  wasSleeping = false;
  targetBed = null;
  approachTicks = 0;
  lastInteractTick = -999;
  interactAttempts = 0;
}

function eyeDistSq(ctx, bx, by, bz) {
  var dx = (bx + 0.5) - ctx.self.x;
  var dy = (by + 0.5) - ctx.self.eyeY;
  var dz = (bz + 0.5) - ctx.self.z;
  return dx * dx + dy * dy + dz * dz;
}

function isValidFreeBed(ctx, x, y, z) {
  if (!ctx.sensors.isLoaded(x, z)) return false;
  if (!ctx.sensors.hasBlockTag(x, y, z, "#minecraft:beds")) return false;
  if (ctx.sensors.isBedOccupied(x, y, z)) return false;
  if (blackboard.isUnreachable(x, y, z)) return false;
  return true;
}

function isKnownOrValidFreeBed(ctx, x, y, z) {
  if (!ctx.sensors.isLoaded(x, z)) return true;
  if (String(ctx.sensors.getBlockId(x, y, z)) === "occluded") {
    return !blackboard.isUnreachable(x, y, z);
  }
  return isValidFreeBed(ctx, x, y, z);
}

function findBestBed(ctx, radius) {
  var beds = ctx.sensors.scanBlocksByTag("#minecraft:beds", radius, 10, 12);
  if (beds && beds.length > 0) {
    for (var i = 0; i < beds.length; i++) {
      var b = beds[i];
      if (!ctx.sensors.isBedOccupied(b.x, b.y, b.z) && !blackboard.isUnreachable(b.x, b.y, b.z)) {
        return { x: b.x, y: b.y, z: b.z };
      }
    }
  }
  if (ctx.map && typeof ctx.map.getPois === "function") {
    var pois = ctx.map.getPois("bed", false) || [];
    var bestPoi = null;
    var bestDistSq = 48.0 * 48.0;
    for (var p = 0; p < pois.length; p++) {
      var poi = pois[p];
      var dx = poi.x - ctx.self.x;
      var dy = poi.y - ctx.self.y;
      var dz = poi.z - ctx.self.z;
      var dsq = dx * dx + dy * dy + dz * dz;
      if (dsq < bestDistSq && !blackboard.isUnreachable(poi.x, poi.y, poi.z)) {
        if (isKnownOrValidFreeBed(ctx, poi.x, poi.y, poi.z)) {
          bestDistSq = dsq;
          bestPoi = { x: Math.floor(poi.x), y: Math.floor(poi.y), z: Math.floor(poi.z) };
        }
      }
    }
    if (bestPoi) return bestPoi;
  }
  if (ctx.self.hasRespawnBed) {
    var rx = ctx.self.respawnX;
    var ry = ctx.self.respawnY;
    var rz = ctx.self.respawnZ;
    var rdx = rx - ctx.self.x;
    var rdy = ry - ctx.self.y;
    var rdz = rz - ctx.self.z;
    if ((rdx * rdx + rdy * rdy + rdz * rdz) <= 48.0 * 48.0) {
      if (isKnownOrValidFreeBed(ctx, rx, ry, rz)) {
        return { x: rx, y: ry, z: rz };
      }
    }
  }
  return null;
}

function tryPlaceInventoryBed(ctx) {
  if (!inv.hasTag(ctx, "#minecraft:beds")) return null;
  var bx = Math.floor(ctx.self.x);
  var by = Math.floor(ctx.self.y);
  var bz = Math.floor(ctx.self.z);
  var dirs = [
    [1, 0], [-1, 0], [0, 1], [0, -1]
  ];
  for (var i = 0; i < dirs.length; i++) {
    var dx = dirs[i][0];
    var dz = dirs[i][1];
    var fx = bx + dx * 2;
    var fz = bz + dz * 2;
    var hx = bx + dx * 3;
    var hz = bz + dz * 3;
    for (var dy = 0; dy >= -1; dy--) {
      var fy = by + dy;
      if (!ctx.sensors.isLoaded(fx, fz) || !ctx.sensors.isLoaded(hx, hz)) continue;
      if (ctx.sensors.canBeReplaced(fx, fy, fz) && ctx.sensors.canBeReplaced(hx, fy, hz)
          && ctx.nav.isSolidSupport(fx, fy - 1, fz) && ctx.nav.isSolidSupport(hx, fy - 1, hz)
          && !ctx.nav.isHazard(fx, fy, fz) && !ctx.nav.isHazard(hx, fy, hz)) {
        ctx.move.stop();
        if (placeMod.placeAt(ctx, fx, fy, fz, "#minecraft:beds")) {
          if (ctx.sensors.hasBlockTag(fx, fy, fz, "#minecraft:beds")) {
            ctx.events.logActivity("Placed bed at (" + fx + ", " + fy + ", " + fz + ")");
            return { x: fx, y: fy, z: fz };
          }
        }
      }
    }
  }
  return null;
}

module.exports = {
  name: "mechanics/sleep_bed",
  provides: ["sleep", "sleep:*"],
  tick: function(ctx, params) {
    tickCounter++;
    var cfg = params || {};

    if (typeof ctx.sensors.isBedSafeInDimension === "function" && !ctx.sensors.isBedSafeInDimension()) {
      resetState();
      ctx.events.notifyOnce("unsafe_sleep_dim", "Cannot sleep in " + ctx.self.dimension + " (beds explode here).", 90);
      ctx.events.reportOutcome({ slept: false, reason: "unsafe_dimension", dimension: ctx.self.dimension });
      return Status.FAILURE;
    }

    if (ctx.self.sleeping) {
      wasSleeping = true;
      interactAttempts = 0;
      if (ctx.self.hurtTime > 0 || ctx.threats.nearest(5.5) !== null) {
        ctx.raw.wakeUp();
        wasSleeping = false;
        return Status.FAILURE;
      }
      ctx.move.stop();
      return Status.RUNNING;
    }

    var dt = ctx.sensors.dayTime;
    var isDay = !ctx.sensors.night && dt < 12541;
    if (wasSleeping) {
      wasSleeping = false;
      targetBed = null;
      approachTicks = 0;
      interactAttempts = 0;
      if (isDay) {
        ctx.events.logActivity("Woke up at dawn (dayTime=" + dt + ")");
        ctx.events.reportOutcome({ slept: true, dayTime: dt });
        ctx.state.pushStm("sleep", "Slept through the night until morning.");
        return Status.SUCCESS;
      }
    }

    if (isDay && !cfg.setSpawnOnly) {
      ctx.events.reportOutcome({ slept: false, reason: "already_daytime", dayTime: dt });
      return Status.SUCCESS;
    }

    if (ctx.threats.nearest(8.5) !== null) {
      return Status.FAILURE;
    }

    if (targetBed && !isValidFreeBed(ctx, targetBed.x, targetBed.y, targetBed.z)) {
      if (ctx.sensors.isLoaded(targetBed.x, targetBed.z)) {
        targetBed = null;
      }
    }

    if (!targetBed) {
      targetBed = findBestBed(ctx, cfg.radius || 28);
      approachTicks = 0;
      interactAttempts = 0;
    }

    if (!targetBed && cfg.placeBed !== false) {
      targetBed = tryPlaceInventoryBed(ctx);
      approachTicks = 0;
      interactAttempts = 0;
    }

    if (!targetBed) {
      ctx.events.notifyOnce("no_bed_to_sleep", "Nighttime or rest needed, but no unoccupied bed found nearby or in inventory.", 60);
      ctx.events.reportOutcome({ slept: false, reason: "no_bed_found" });
      return Status.FAILURE;
    }

    if (eyeDistSq(ctx, targetBed.x, targetBed.y, targetBed.z) > 9.0) {
      approachTicks++;
      ctx.look.at(targetBed.x + 0.5, targetBed.y + 0.4, targetBed.z + 0.5, 28.0);
      var navSt = ctx.motor.nav.pathToStatus(ctx, targetBed.x + 0.5, targetBed.y, targetBed.z + 0.5, false, 2.0);
      if (navSt === "STUCK" || approachTicks > 140) {
        blackboard.markUnreachable(targetBed.x, targetBed.y, targetBed.z, 60000);
        ctx.motor.nav.resetStuck();
        targetBed = null;
        approachTicks = 0;
        interactAttempts = 0;
        return Status.RUNNING;
      }
      return Status.RUNNING;
    }

    approachTicks = 0;
    ctx.move.stop();
    ctx.look.at(targetBed.x + 0.5, targetBed.y + 0.4, targetBed.z + 0.5, 45.0);

    if (tickCounter - lastInteractTick >= 10) {
      lastInteractTick = tickCounter;
      interactAttempts++;
      ctx.raw.interactBlockFace(
        targetBed.x, targetBed.y, targetBed.z, "up",
        targetBed.x + 0.5, targetBed.y + 0.56, targetBed.z + 0.5,
        "main", false
      );
      if (ctx.self.sleeping) {
        wasSleeping = true;
        return Status.RUNNING;
      }
      if (interactAttempts >= 8) {
        blackboard.markUnreachable(targetBed.x, targetBed.y, targetBed.z, 30000);
        targetBed = null;
        interactAttempts = 0;
        ctx.events.reportOutcome({ slept: false, reason: "sleep_blocked" });
        return Status.FAILURE;
      }
    }
    return Status.RUNNING;
  }
};
