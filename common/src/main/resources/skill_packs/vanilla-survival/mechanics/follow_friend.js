const { Status } = require("core/bt");

module.exports = {
  tick(ctx, params) {
    if (!ctx.friend.present) return Status.FAILURE;
    const stopDist = params.stopDist || 3.2;
    const sprintDist = params.sprintDist || 7.5;

    if (ctx.friend.distance <= stopDist) {
      ctx.move.stop();
      return Status.FAILURE;
    }

    const shouldSprint = ctx.friend.distance >= sprintDist || ctx.friend.underAttack;
    ctx.look.at(ctx.friend.x, ctx.friend.y + 1.5, ctx.friend.z, 24.0);
    ctx.move.pathTo(ctx.friend.x, ctx.friend.y, ctx.friend.z, shouldSprint, stopDist);
    return Status.RUNNING;
  }
};
