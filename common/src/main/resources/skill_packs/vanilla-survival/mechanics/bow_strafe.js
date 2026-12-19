var Status = require("core/bt").Status;
var meleeShield = require("mechanics/melee_shield");

var lastTargetId = -1;

module.exports = {
  tick: function(ctx, params) {
    var cfg = params || {};
    var maxRange = cfg.range || 18.0;
    var target = ctx.threats.nearestVisible(maxRange);
    if (!target) {
      lastTargetId = -1;
      return Status.FAILURE;
    }

    var closeCombat = target.distance < 3.6;
    var hasBow = ctx.inventory.equipRangedWithAmmo();

    if (closeCombat || !hasBow) {
      if (ctx.self.usingItem) {
        ctx.hands.releaseUse();
      }
      if (!hasBow) {
        ctx.events.notifyOnce("no_arrows", "Switched to melee: no ranged weapon or arrows available.", 60);
      }
      if (cfg.fallbackMelee !== false) {
        return meleeShield.tick(ctx, { range: maxRange, engageCreepers: cfg.engageCreepers });
      }
      return Status.FAILURE;
    }

    if (target.id !== lastTargetId) {
      lastTargetId = target.id;
      ctx.events.logActivity("Engaged " + target.type + " with bow at " + Math.round(target.distance) + "m");
    }

    ctx.motor.combat.rangedStrafe(ctx, target, { orbitDist: 9.5, drawTicks: 20 });
    return Status.RUNNING;
  }
};
