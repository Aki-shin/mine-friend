var nav = require("motor/navigator");
var inv = require("motor/inventory_ops");

function hasOffhandShield(ctx) {
  var slots = ctx.sensors.getInventorySlots();
  for (var i = 0; i < slots.length; i++) {
    if (slots[i].slot === 40) {
      return String(slots[i].useAction || "") === "block";
    }
  }
  return String(ctx.self.offHandId).indexOf("shield") !== -1;
}

function nearestThreat(ctx, maxDist, requireLos, typeFilter) {
  var ents = ctx.sensors.scanEntities("monster", maxDist || 18.0, !!requireLos, 24);
  if (!ents || ents.length === 0) return null;
  var filt = typeFilter ? String(typeFilter).toLowerCase() : null;
  var best = null;
  var bestScore = 999999;

  for (var i = 0; i < ents.length; i++) {
    var e = ents[i];
    if (filt && String(e.type).toLowerCase().indexOf(filt) === -1) continue;
    var score = e.distance;
    if (ctx.friend.present) {
      var fdx = e.x - ctx.friend.x;
      var fdy = e.y - ctx.friend.y;
      var fdz = e.z - ctx.friend.z;
      if (fdx * fdx + fdy * fdy + fdz * fdz < 25.0) {
        score -= 3.0;
      }
    }
    if (score < bestScore) {
      bestScore = score;
      best = e;
    }
  }
  return best;
}

function lookAtEntity(ctx, target, degPerTick) {
  if (!target) return;
  var h = target.bbHeight > 0 ? target.bbHeight : 1.8;
  ctx.raw.lookAt(target.x, target.y + h * 0.72, target.z, degPerTick || 35.0);
}

function aimBallistic(ctx, target, arrowVelocity, gravity) {
  if (!target) return;
  var vel = arrowVelocity || 2.95;
  var grav = gravity !== undefined ? gravity : 0.05;
  var h = target.bbHeight > 0 ? target.bbHeight : 1.8;
  var baseY = target.y + h * 0.68;

  var dx = target.x - ctx.self.x;
  var dy = baseY - ctx.self.eyeY;
  var dz = target.z - ctx.self.z;
  var dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
  var flightTicks = dist / Math.max(0.5, vel);

  var predX = target.x + (target.vx || 0) * flightTicks * 0.85;
  var predY = baseY + 0.5 * grav * flightTicks * flightTicks;
  var predZ = target.z + (target.vz || 0) * flightTicks * 0.85;
  ctx.raw.lookAt(predX, predY, predZ, 38.0);
}

function attackTarget(ctx, target) {
  if (!target || target.distance > 3.6 || !target.visible || ctx.self.attackCharge < 0.9) return false;
  return ctx.raw.attackEntity(target.id);
}

function meleeEngage(ctx, target, opts) {
  if (!target) return false;
  var cfg = opts || {};
  inv.equipBestMelee(ctx, !!cfg.preferAxe);
  inv.equipShieldOffhand(ctx);
  var shieldReady = hasOffhandShield(ctx);

  // Release any leftover bow draw before blocking or swinging in melee
  if (ctx.self.usingItem && (!shieldReady || ctx.self.attackCharge >= 0.85)) {
    ctx.raw.releaseUse();
  }

  lookAtEntity(ctx, target, 42.0);

  if (target.distance > 2.9 || !target.visible) {
    nav.pathTo(ctx, target.x, target.y, target.z, true, 2.2);
  } else {
    nav.orbit(ctx, target.x, target.y, target.z, 2.4, true);
  }

  if (target.distance <= 3.5 && target.visible && ctx.self.attackCharge >= 0.92) {
    ctx.raw.releaseUse();
    ctx.raw.attackEntity(target.id);
  } else if (shieldReady && target.distance <= 6.0 && ctx.self.attackCharge < 0.7) {
    ctx.raw.startUse("off");
  }
  return true;
}

function rangedStrafe(ctx, target, opts) {
  if (!target) return false;
  var cfg = opts || {};
  if (!inv.equipRangedWithAmmo(ctx)) return false;
  aimBallistic(ctx, target, cfg.arrowVelocity || 2.95, 0.05);
  nav.orbit(ctx, target.x, target.y, target.z, cfg.orbitDist || 9.5, false);

  if (ctx.self.itemUseTicks >= (cfg.drawTicks || 20)) {
    ctx.raw.releaseUse();
  } else {
    ctx.raw.startUse("main");
  }
  return true;
}

module.exports = {
  nearestThreat: nearestThreat,
  lookAtEntity: lookAtEntity,
  aimBallistic: aimBallistic,
  attackTarget: attackTarget,
  meleeEngage: meleeEngage,
  rangedStrafe: rangedStrafe
};
