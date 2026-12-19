var Status = require("core/bt").Status;

module.exports = {
  tick: function(ctx, params) {
    var cfg = params || {};
    var maxRange = cfg.range || 14.0;
    var target = ctx.threats.nearest(maxRange);
    if (!target) return Status.FAILURE;

    // Never rush straight into an un-fled creeper unless explicitly requested
    if (target.isCreeper && !cfg.engageCreepers && target.distance <= 8.5) {
      return Status.FAILURE;
    }

    ctx.motor.combat.meleeEngage(ctx, target, cfg);
    return Status.RUNNING;
  }
};
