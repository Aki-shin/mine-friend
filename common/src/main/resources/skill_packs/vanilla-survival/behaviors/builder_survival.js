var bt = require("core/bt");
var survival = require("behaviors/common_survival");

module.exports = bt.selector("builder_survival", [
  survival.commonSurvival({ fleeCreeperDist: 10.5, eatBelowHp: 10 }),
  bt.use("mechanics/bow_strafe", { range: 16.0, fallbackMelee: true }),
  bt.use("mechanics/craft_gear", { needAxe: true, needPickaxe: false }),
  bt.use("mechanics/build_shelter", { minPlanks: 16 }),
  bt.use("mechanics/chop_tree", { radius: 48, deliverBatch: 0 }),
  bt.when(function(ctx) { return ctx.friend.present && ctx.friend.distance > 6.0; }, bt.use("mechanics/follow_friend", { stopDist: 3.5, sprintDist: 8.5 })),
  bt.use("mechanics/idle_companion")
]);
