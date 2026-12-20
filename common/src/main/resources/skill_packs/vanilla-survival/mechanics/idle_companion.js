var Status = require("core/bt").Status;

var tickCounter = 0;
var nextActionAt = 0;
var gazeMode = "horizon";
var gazeTarget = null;
var gazeYaw = 0.0;
var gazePitch = 0.0;
var prevFriendCrouching = false;
var crouchAckTicks = 0;

function pseudoRand01(seed) {
  var x = Math.sin(seed * 12.9898 + 78.233) * 43758.5453;
  return x - Math.floor(x);
}

function pickNearbyInterest(ctx) {
  var ents = ctx.sensors.scanEntities("all", 12.0, true, 8);
  if (!ents || ents.length === 0) return null;
  for (var i = 0; i < ents.length; i++) {
    var e = ents[i];
    var t = String(e.type || "");
    if (t.indexOf("display") !== -1) continue;
    if (ctx.friend && ctx.friend.present && t === "minecraft:player") {
      var dx = e.x - ctx.friend.x;
      var dz = e.z - ctx.friend.z;
      if (dx * dx + dz * dz < 1.0) continue;
    }
    if (e.isAnimal || e.isItem || e.isMonster || t === "minecraft:player" || t.indexOf("villager") !== -1) {
      return e;
    }
  }
  return null;
}

function chooseNextGaze(ctx) {
  var r1 = pseudoRand01(tickCounter + ctx.self.x * 0.37 + ctx.self.z * 0.73);
  var r2 = pseudoRand01(tickCounter * 1.7 + ctx.self.y * 0.53);
  var r3 = pseudoRand01(tickCounter * 2.3 + 17.0);
  var friendClose = ctx.friend && ctx.friend.present && ctx.friend.distance < 10.0;

  gazeTarget = null;
  if (friendClose) {
    if (r1 < 0.55) {
      gazeMode = "friend";
      nextActionAt = tickCounter + 45 + Math.floor(r2 * 45);
      return;
    }
    if (r1 < 0.80) {
      var interest = pickNearbyInterest(ctx);
      if (interest) {
        gazeMode = "entity";
        gazeTarget = {
          x: interest.x,
          y: interest.y + (interest.bbHeight ? interest.bbHeight * 0.72 : 0.7),
          z: interest.z
        };
        nextActionAt = tickCounter + 35 + Math.floor(r2 * 35);
        return;
      }
      if (typeof ctx.friend.raycastLook === "function") {
        var hit = ctx.friend.raycastLook(16.0);
        if (hit && hit.hit && hit.kind === "block") {
          gazeMode = "point";
          gazeTarget = { x: hit.x + 0.5, y: hit.y + 0.5, z: hit.z + 0.5 };
          nextActionAt = tickCounter + 35 + Math.floor(r2 * 35);
          return;
        }
      }
    }
    gazeMode = "horizon";
    gazeYaw = ctx.self.yaw + (r2 - 0.5) * 70.0;
    gazePitch = -8.0 + r3 * 20.0;
    nextActionAt = tickCounter + 40 + Math.floor(r2 * 40);
    return;
  }

  var farInterest = r1 < 0.45 ? pickNearbyInterest(ctx) : null;
  if (farInterest) {
    gazeMode = "entity";
    gazeTarget = {
      x: farInterest.x,
      y: farInterest.y + (farInterest.bbHeight ? farInterest.bbHeight * 0.72 : 0.7),
      z: farInterest.z
    };
    nextActionAt = tickCounter + 40 + Math.floor(r2 * 40);
  } else {
    gazeMode = "horizon";
    gazeYaw = ctx.self.yaw + (r2 - 0.5) * 90.0;
    gazePitch = -10.0 + r3 * 20.0;
    nextActionAt = tickCounter + 45 + Math.floor(r2 * 45);
  }
}

module.exports = {
  name: "mechanics/idle_companion",
  tick: function(ctx) {
    tickCounter++;

    var friendCrouchNow = !!(ctx.friend && ctx.friend.present && ctx.friend.distance < 8.0 && ctx.friend.crouching);
    if (friendCrouchNow && !prevFriendCrouching) {
      crouchAckTicks = 5;
    }
    prevFriendCrouching = friendCrouchNow;

    if (crouchAckTicks > 0 && !ctx.self.flying) {
      crouchAckTicks--;
      ctx.raw.setControls(0.0, 0.0, false, true, false);
      if (ctx.friend && ctx.friend.present) {
        ctx.look.atFriend(18.0);
      }
      return Status.RUNNING;
    }
    if (ctx.self.flying) {
      crouchAckTicks = 0;
    }

    ctx.move.stop();

    if (nextActionAt === 0 || tickCounter >= nextActionAt) {
      chooseNextGaze(ctx);
    }

    if (gazeMode === "friend" && ctx.friend && ctx.friend.present && ctx.friend.distance < 12.0) {
      ctx.look.atFriend(14.0);
    } else if ((gazeMode === "entity" || gazeMode === "point") && gazeTarget) {
      ctx.look.at(gazeTarget.x, gazeTarget.y, gazeTarget.z, 12.0);
    } else {
      ctx.raw.setRotation(gazeYaw, gazePitch, 8.0);
    }
    return Status.RUNNING;
  }
};
