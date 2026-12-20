const { selector, when, use } = require("core/bt");

function commonSurvival(opts) {
  const cfg = opts || {};
  return selector("common_survival", [
    when(ctx => !ctx.self.creative && ctx.self.underWater, function swimSurface(ctx) {
      ctx.move.swimUp();
      return "RUNNING";
    }),
    use("mechanics/flee_creeper", { safeDist: cfg.fleeCreeperDist || 10.5 }),
    use("mechanics/auto_eat", { minHp: cfg.eatBelowHp || 10, minFood: cfg.eatBelowFood || 14 })
  ]);
}

module.exports = { commonSurvival };
