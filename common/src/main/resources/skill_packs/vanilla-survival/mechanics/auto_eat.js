const { Status } = require("core/bt");

module.exports = {
  tick(ctx, params) {
    if (ctx.self.creative) {
      return Status.FAILURE;
    }
    const minHp = params.minHp !== undefined ? params.minHp : 10;
    const minFood = params.minFood !== undefined ? params.minFood : 14;
    const needsHeal = ctx.self.health < minHp && ctx.self.food < 20;
    const needsFood = ctx.self.food <= minFood;

    if (!needsHeal && !needsFood) {
      return Status.FAILURE;
    }
    if (!ctx.motor.inv.equipBestFood(ctx, true)) {
      ctx.events.notifyOnce("no_food", "Hungry or injured, but no safe food in inventory!", 90);
      return Status.FAILURE;
    }

    const threat = ctx.threats.nearest(7.0);
    if (threat) {
      ctx.move.awayFrom(threat.x, threat.y, threat.z, false);
    }
    ctx.raw.startUse("main");
    return Status.RUNNING;
  }
};
