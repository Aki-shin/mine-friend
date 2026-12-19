const { selector, when, use } = require("core/bt");
const { commonSurvival } = require("behaviors/common_survival");

module.exports = selector("archer_escort", [
  commonSurvival({ fleeCreeperDist: 10.5, eatBelowHp: 10 }),
  use("mechanics/bow_strafe", { range: 18.0, fallbackMelee: true }),
  when(ctx => ctx.threats.nearest(8.0) !== null, use("mechanics/melee_shield", { range: 8.0 })),
  when(ctx => ctx.friend.present && ctx.friend.distance > 4.2, use("mechanics/follow_friend", { stopDist: 3.0, sprintDist: 7.5 })),
  use("mechanics/idle_companion")
]);
