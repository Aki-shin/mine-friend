var bt = require("core/bt");
var survival = require("behaviors/common_survival");

module.exports = bt.selector("lumberjack_escort", [
  survival.commonSurvival({ fleeCreeperDist: 10.5, eatBelowHp: 10 }),
  bt.use("mechanics/bow_strafe", { range: 16.0, fallbackMelee: true }),
  bt.when(function(ctx) { return ctx.friend.present && ctx.friend.distance > 48.0; }, bt.use("mechanics/follow_friend", { stopDist: 5.0, sprintDist: 9.0 })),
  bt.use("mechanics/craft_gear", { needAxe: true, needPickaxe: false }),
  bt.use("mechanics/chop_tree", { radius: 48, deliverBatch: 16 }),
  bt.when(function(ctx) { return ctx.friend.present && ctx.friend.distance > 4.2; }, bt.use("mechanics/follow_friend", { stopDist: 3.0, sprintDist: 7.5 })),
  bt.use("mechanics/idle_companion")
]);
