const { selector, when, use } = require("core/bt");
const { commonSurvival } = require("behaviors/common_survival");

module.exports = selector("miner_companion", [
  commonSurvival({ fleeCreeperDist: 11.0, eatBelowHp: 11 }),
  use("mechanics/bow_strafe", { range: 14.0, fallbackMelee: true }),
  when(ctx => ctx.friend.present && ctx.friend.distance > 14.0, use("mechanics/follow_friend", { stopDist: 5.0, sprintDist: 10.0 })),
  use("mechanics/mine_ore", { block: "_ore", radius: 16 }),
  when(ctx => ctx.friend.present && ctx.friend.distance > 4.5, use("mechanics/follow_friend", { stopDist: 3.2, sprintDist: 8.0 })),
  use("mechanics/idle_companion")
]);
