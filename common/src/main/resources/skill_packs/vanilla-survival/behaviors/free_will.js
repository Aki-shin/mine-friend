// @skill: Autonomous default mode — survival reflexes + self-defense without forced follow_friend leash
var bt = require("core/bt");
var survival = require("behaviors/common_survival");

module.exports = bt.selector("free_will", [
  survival.commonSurvival({ fleeCreeperDist: 10.5, eatBelowHp: 10 }),
  bt.use("mechanics/bow_strafe", { range: 11.0, fallbackMelee: true }),
  bt.use("mechanics/idle_companion")
]);
