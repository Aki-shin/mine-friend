var Status = require("core/bt").Status;

var activeFleeId = -1;

module.exports = {
  tick: function(ctx, params) {
    if (ctx.self.creative) {
      activeFleeId = -1;
      return Status.FAILURE;
    }
    var safeDist = (params && params.safeDist) ? params.safeDist : 10.5;
    var creeper = ctx.threats.byType("creeper", safeDist);
    if (!creeper) {
      activeFleeId = -1;
      return Status.FAILURE;
    }

    var isSwell = creeper.creeperSwell > 0.05;
    if (activeFleeId === creeper.id) {
      if (creeper.distance > Math.max(9.5, safeDist - 0.5) && !isSwell) {
        activeFleeId = -1;
        return Status.FAILURE;
      }
    } else {
      if (creeper.distance > 7.2 && !isSwell) {
        return Status.FAILURE;
      }
      activeFleeId = creeper.id;
    }

    ctx.move.awayFrom(creeper.x, creeper.y, creeper.z, true);
    if (ctx.inventory.equipRangedWithAmmo() && creeper.visible && creeper.distance > 4.5) {
      ctx.look.aimProjectile(creeper, 2.9, 0.05);
      if (ctx.self.itemUseTicks >= 18) {
        ctx.hands.releaseUse();
      } else {
        ctx.hands.holdUse();
      }
    } else {
      if (ctx.self.usingItem) {
        ctx.hands.releaseUse();
      }
      ctx.look.atEntity(creeper, 35.0);
    }
    return Status.RUNNING;
  }
};
