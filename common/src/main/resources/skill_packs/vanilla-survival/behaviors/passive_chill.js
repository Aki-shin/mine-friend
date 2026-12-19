const { selector, when, use } = require("core/bt");
const { commonSurvival } = require("behaviors/common_survival");

module.exports = selector("passive_chill", [
  commonSurvival({ fleeCreeperDist: 11.0, eatBelowHp: 10 }),
  when(ctx => ctx.friend.present && ctx.friend.distance > 5.0, use("mechanics/follow_friend", { stopDist: 3.5, sprintDist: 8.5 })),
  use("mechanics/idle_companion")
]);
