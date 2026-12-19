// @skill: Composable universal goal-driven bot — survival/combat + reactive GOAP planner (`cognition/goal_planner`) chaining live recipes and reusable `skills/*.js` primitives; switch goals instantly via `activate_behavior(action='set_params', params={ goal: ... })`
// @params: { goal: { kind: "acquire"|"equip"|"gather"|"build_shelter"|"sleep"|"follow"|"skill"|"project"|"idle", item?, count?, tier?, radius?, placeBed?, module?, params? } }
var bt = require("core/bt");
var survival = require("behaviors/common_survival");

module.exports = bt.selector("universal_agent", [
  survival.commonSurvival({ fleeCreeperDist: 10.5, eatBelowHp: 10 }),
  bt.use("mechanics/bow_strafe", { range: 12.0, fallbackMelee: true }),
  bt.use("cognition/goal_planner"),
  bt.use("mechanics/idle_companion")
]);
