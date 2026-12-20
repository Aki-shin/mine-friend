// @skill: Mod-agnostic 20Hz spinal reflexes (drowning rescue, lava/hazard step-out, urgent combat evade, and idle social glance; zero vanilla IDs).
// @params: { disableBodyReflexes?: boolean, suppressReflexes?: boolean }
var SAFE_DIRS = [
  [1, 0], [-1, 0], [0, 1], [0, -1],
  [1, 1], [1, -1], [-1, 1], [-1, -1]
];
var ambientTick = 0;
var nextGlanceTick = 55;
var glanceUntilTick = 0;
var glanceYawDeg = 0;
var glancePitchDeg = 0;

function numOr(v, def) {
  return (v === undefined || v === null || isNaN(Number(v))) ? def : Number(v);
}

function trySafeStepAway(ctx, dangerX, dangerZ, sprint) {
  var sx = numOr(ctx.self.x, 0);
  var sy = Math.floor(numOr(ctx.self.y, 64));
  var sz = numOr(ctx.self.z, 0);
  var bx = Math.floor(sx);
  var bz = Math.floor(sz);
  var bestScore = -1e9;
  var bestX = null;
  var bestDy = 0;
  var bestZ = null;
  var dyList = [0, 1, -1];
  for (var i = 0; i < SAFE_DIRS.length; i++) {
    var nx = bx + SAFE_DIRS[i][0];
    var nz = bz + SAFE_DIRS[i][1];
    for (var j = 0; j < dyList.length; j++) {
      var ny = sy + dyList[j];
      if (!ctx.nav.canStandAt(nx, ny, nz)) continue;
      if (ctx.nav.isHazard(nx, ny, nz) || ctx.nav.isHazard(nx, ny + 1, nz)) continue;
      var ddx = (nx + 0.5) - dangerX;
      var ddz = (nz + 0.5) - dangerZ;
      var score = (ddx * ddx + ddz * ddz) - (dyList[j] === 1 ? 0.4 : 0.0);
      if (score > bestScore) {
        bestScore = score;
        bestX = nx + 0.5;
        bestDy = dyList[j];
        bestZ = nz + 0.5;
      }
      break;
    }
  }
  if (bestX !== null && ctx.raw) {
    var yawDiff = Math.atan2(bestZ - sz, bestX - sx) * (180.0 / Math.PI) - 90.0;
    var rel = ((yawDiff - numOr(ctx.self.yaw, 0)) % 360 + 540) % 360 - 180;
    var rad = rel * Math.PI / 180.0;
    var fwd = Math.cos(rad);
    var left = -Math.sin(rad);
    ctx.raw.lookAt(bestX, sy + 1.4, bestZ, 35.0);
    ctx.raw.setControls(fwd, left, bestDy > 0, false, !!sprint);
    return true;
  }
  return false;
}

module.exports = {
  tick: function(ctx, params) {
    if (!ctx || !ctx.self || !ctx.raw || !ctx.nav) return "FAILURE";
    var cfg = params || {};
    if (cfg.disableBodyReflexes || cfg.suppressReflexes) return "FAILURE";

    var fx = Math.floor(numOr(ctx.self.x, 0));
    var fy = Math.floor(numOr(ctx.self.y, 64));
    var fz = Math.floor(numOr(ctx.self.z, 0));
    var qSize = (ctx.queue && typeof ctx.queue.size === "function") ? ctx.queue.size() : 0;

    if (!ctx.self.creative) {
      // 1. Urgent air rescue if submerged & running low on breath
      if (ctx.self.underWater && numOr(ctx.self.airSupply, 300) <= 90) {
        ctx.raw.setControls(0.25, 0.0, true, false, false);
        return "RUNNING";
      }

      // 2. Escape lava or hazardous block under/around feet
      if (ctx.self.inLava || ctx.nav.isHazard(fx, fy, fz)) {
        if (!trySafeStepAway(ctx, fx + 0.5, fz + 0.5, true)) {
          ctx.raw.setControls(0.8, 0.0, true, false, true);
        }
        return "RUNNING";
      }

      // 3. Urgent dodge away from recent attacker only when idle or hurt (<35% HP)
      var lowHp = numOr(ctx.self.health, 20) < numOr(ctx.self.maxHealth, 20) * 0.35;
      var dmg = ctx.self.lastDamage;
      if (dmg && numOr(dmg.ageMs, 99999) <= 1500 && numOr(dmg.attackerId, -1) >= 0 && (qSize === 0 || lowHp)) {
        if (trySafeStepAway(ctx, numOr(dmg.attackerX, fx), numOr(dmg.attackerZ, fz), true)) {
          return "RUNNING";
        }
      }
    }

    // 4. Passive living glance (returns FAILURE so kernel/idle & living-mind stay intact!)
    var isAmbientEligible = qSize === 0
      && !!ctx.self.passiveBranch
      && !(params && params.module)
      && !ctx.self.sleeping
      && !ctx.self.externalContainerOpen
      && !ctx.self.usingItem
      && !ctx.self.isListening
      && !ctx.self.isGestureActive;
    if (isAmbientEligible) {
      var f = ctx.friend;
      var friendDist = f ? numOr(f.distance, -1) : -1;
      if (f && f.present && f.sameDimension && f.visible && friendDist >= 0 && friendDist <= 14.0) {
        ctx.raw.lookAt(Number(f.x), Number(f.y) + 1.55, Number(f.z), 10.0);
      } else if (ctx.raw && typeof ctx.raw.lookAt === "function") {
        ambientTick++;
        if (ambientTick >= nextGlanceTick) {
          var baseYaw = numOr(ctx.self.yaw, 0);
          var seed = (ambientTick * 37 + Math.floor(numOr(ctx.self.x, 0) * 13) + Math.floor(numOr(ctx.self.z, 0) * 17)) & 255;
          glanceYawDeg = baseYaw + ((seed % 71) - 35);
          glancePitchDeg = ((seed % 21) - 8);
          glanceUntilTick = ambientTick + 12;
          nextGlanceTick = ambientTick + 55 + (seed % 36);
        }
        if (ambientTick <= glanceUntilTick) {
          var yawRad = (glanceYawDeg + 90.0) * (Math.PI / 180.0);
          var pitchRad = -glancePitchDeg * (Math.PI / 180.0);
          var dist = 6.0;
          var tx = numOr(ctx.self.x, 0) + Math.cos(yawRad) * Math.cos(pitchRad) * dist;
          var ty = numOr(ctx.self.y, 64) + 1.5 + Math.sin(pitchRad) * dist;
          var tz = numOr(ctx.self.z, 0) + Math.sin(yawRad) * Math.cos(pitchRad) * dist;
          ctx.raw.lookAt(tx, ty, tz, 6.0);
        }
      }
    }
    return "FAILURE";
  }
};
