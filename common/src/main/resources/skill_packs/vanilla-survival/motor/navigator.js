var currentPath = [];
var pathIndex = 0;
var cachedGoal = null;
var ticksSinceRepath = 999;
var lastProgressPos = null;
var stuckTicks = 0;
var progressAnchor = null;
var noProgressTicks = 0;
var lastGoalPos = null;
var stuckFlag = false;
var orbitDir = 1;
var orbitFlipTimer = 0;
var doorInteractCooldown = 0;

function distSq3(x1, y1, z1, x2, y2, z2) {
  var dx = x1 - x2;
  var dy = y1 - y2;
  var dz = z1 - z2;
  return dx * dx + dy * dy + dz * dz;
}

function horizDistSq(x1, z1, x2, z2) {
  var dx = x1 - x2;
  var dz = z1 - z2;
  return dx * dx + dz * dz;
}

function horizDist(x1, z1, x2, z2) {
  return Math.sqrt(horizDistSq(x1, z1, x2, z2));
}

function steerWorldDirection(ctx, worldDx, worldDz, jump, sneak, sprint) {
  var len = Math.sqrt(worldDx * worldDx + worldDz * worldDz);
  if (len < 0.0001) {
    stop(ctx);
    return;
  }
  var nx = worldDx / len;
  var nz = worldDz / len;

  var yawRad = ctx.self.yaw * Math.PI / 180.0;
  var lookX = -Math.sin(yawRad);
  var lookZ = Math.cos(yawRad);
  var leftX = Math.cos(yawRad);
  var leftZ = Math.sin(yawRad);

  var forward = nx * lookX + nz * lookZ;
  var left = nx * leftX + nz * leftZ;
  var maxComp = Math.max(Math.abs(forward), Math.abs(left));
  if (maxComp > 0.001) {
    forward /= maxComp;
    left /= maxComp;
  }
  ctx.raw.setControls(forward, left, jump, sneak, sprint && forward > 0.45);
}

function tryOpenClosedDoor(ctx, bx, by, bz) {
  if (doorInteractCooldown > 0) return;
  var id = String(ctx.sensors.getBlockId(bx, by, bz));
  if (id.indexOf("door") === -1 && id.indexOf("fence_gate") === -1) return;
  if (id.indexOf("iron_door") !== -1) return;
  if (ctx.sensors.isBlockOpen(bx, by, bz)) return;
  if (distSq3(ctx.self.x, ctx.self.eyeY, ctx.self.z, bx + 0.5, by + 0.5, bz + 0.5) <= 9.0) {
    ctx.raw.interactBlockFace(bx, by, bz, "up", bx + 0.5, by + 0.5, bz + 0.5, "main", false);
    doorInteractCooldown = 10;
  }
}

function resetStuck() {
  stuckTicks = 0;
  noProgressTicks = 0;
  stuckFlag = false;
  progressAnchor = null;
  lastProgressPos = null;
  lastGoalPos = null;
  ticksSinceRepath = 999;
}

function isStuck() {
  return stuckFlag;
}

function stop(ctx) {
  ctx.raw.clearControls();
  resetStuck();
}

function swimUp(ctx) {
  ctx.raw.setControls(0.2, 0.0, true, false, false);
}

function lookAtFriend(ctx, degPerTick) {
  if (!ctx.friend.present) return;
  ctx.raw.lookAt(ctx.friend.x, ctx.friend.y + 1.62, ctx.friend.z, degPerTick || 28.0);
}

function pathToStatus(ctx, tx, ty, tz, sprint, stopDist) {
  ticksSinceRepath++;
  if (doorInteractCooldown > 0) doorInteractCooldown--;

  var stopD = stopDist !== undefined ? stopDist : 2.0;
  if (distSq3(ctx.self.x, ctx.self.y, ctx.self.z, tx, ty, tz) <= stopD * stopD) {
    stop(ctx);
    return "ARRIVED";
  }

  // Reset 2-second progress tracker whenever switching to a genuinely different target
  if (!lastGoalPos || distSq3(lastGoalPos.x, lastGoalPos.y, lastGoalPos.z, tx, ty, tz) > 6.25) {
    lastGoalPos = { x: tx, y: ty, z: tz };
    progressAnchor = { x: ctx.self.x, y: ctx.self.y, z: ctx.self.z };
    noProgressTicks = 0;
    stuckFlag = false;
    stuckTicks = 0;
  }

  var gx = Math.floor(tx);
  var gy = Math.floor(ty);
  var gz = Math.floor(tz);
  var goalShifted = !cachedGoal || distSq3(cachedGoal.x, cachedGoal.y, cachedGoal.z, gx, gy, gz) > 4.0;

  if (ctx.self.flying) {
    currentPath = [];
    ticksSinceRepath = 999;
    var fdx = tx - ctx.self.x;
    var fdy = ty - ctx.self.y;
    var fdz = tz - ctx.self.z;
    var flyUp = fdy > 0.35;
    var flyDown = fdy < -0.35;
    if (!progressAnchor) {
      progressAnchor = { x: ctx.self.x, y: ctx.self.y, z: ctx.self.z };
      noProgressTicks = 0;
    } else {
      var flyMovedSq = horizDistSq(ctx.self.x, ctx.self.z, progressAnchor.x, progressAnchor.z);
      var flyMovedVert = Math.abs(ctx.self.y - progressAnchor.y) >= 0.9;
      if (flyMovedSq >= 0.64 || flyMovedVert) {
        progressAnchor = { x: ctx.self.x, y: ctx.self.y, z: ctx.self.z };
        noProgressTicks = 0;
        stuckFlag = false;
      } else {
        noProgressTicks += 1;
        if (noProgressTicks >= 40) {
          stuckFlag = true;
          noProgressTicks = 0;
          progressAnchor = null;
          ctx.raw.clearControls();
          return "STUCK";
        }
      }
    }
    if (Math.sqrt(fdx * fdx + fdz * fdz) < 0.25) {
      ctx.raw.setControls(0.0, 0.0, flyUp, flyDown, false);
    } else {
      steerWorldDirection(ctx, fdx, fdz, flyUp, flyDown, !!sprint);
    }
    return "MOVING";
  }

  if (goalShifted || !currentPath || currentPath.length === 0 || ticksSinceRepath >= 14) {
    currentPath = ctx.nav.computePath(tx, ty, tz, 2200, Math.max(1.2, stopD));
    pathIndex = 0;
    cachedGoal = { x: gx, y: gy, z: gz };
    ticksSinceRepath = 0;
  }

  while (currentPath && pathIndex < currentPath.length - 1) {
    var wp = currentPath[pathIndex];
    var hDist = horizDist(ctx.self.x, ctx.self.z, wp.x + 0.5, wp.z + 0.5);
    if (hDist < 0.75 && Math.abs(ctx.self.y - wp.y) <= 1.25) {
      pathIndex++;
    } else {
      break;
    }
  }

  var steerX = tx;
  var steerZ = tz;
  var needJump = false;
  var hasPath = currentPath && pathIndex < currentPath.length;
  if (hasPath) {
    var curWp = currentPath[pathIndex];
    steerX = curWp.x + 0.5;
    steerZ = curWp.z + 0.5;
    if (pathIndex === currentPath.length - 1
        && horizDist(ctx.self.x, ctx.self.z, steerX, steerZ) < 0.75
        && Math.abs(ctx.self.y - curWp.y) <= 1.25) {
      steerX = tx;
      steerZ = tz;
    }
    if (curWp.y > ctx.self.y + 0.45 && horizDist(ctx.self.x, ctx.self.z, steerX, steerZ) < 1.55) {
      needJump = true;
    }
    if (ctx.self.inWater && curWp.y > ctx.self.y + 0.3) {
      needJump = true;
    }
    tryOpenClosedDoor(ctx, curWp.x, curWp.y, curWp.z);
    tryOpenClosedDoor(ctx, curWp.x, curWp.y + 1, curWp.z);
  } else {
    // Avoid walking blindly into hazards or off cliffs when A* returned no path!
    var distToGoalSq = distSq3(ctx.self.x, ctx.self.y, ctx.self.z, tx, ty, tz);
    if (distToGoalSq > 4.0) {
      var ndx = tx - ctx.self.x;
      var ndz = tz - ctx.self.z;
      var nlen = Math.sqrt(ndx * ndx + ndz * ndz);
      if (nlen > 0.05) {
        var stepX = Math.floor(ctx.self.x + (ndx / nlen) * 1.1);
        var stepY = Math.floor(ctx.self.y);
        var stepZ = Math.floor(ctx.self.z + (ndz / nlen) * 1.1);
        if (ctx.nav.isHazard(stepX, stepY, stepZ)
            || ctx.nav.isHazard(stepX, stepY - 1, stepZ)
            || (!ctx.self.inWater && !ctx.nav.isSolidSupport(stepX, stepY - 1, stepZ) && !ctx.nav.isSolidSupport(stepX, stepY - 2, stepZ))) {
          ctx.raw.clearControls();
          stuckFlag = true;
          noProgressTicks = 0;
          progressAnchor = null;
          return "STUCK";
        }
      }
    }
  }

  if (ctx.self.inWater && !hasPath) needJump = true;

  // Short micro-hop reflex for small terrain lips (0.5s hop, 1.0s repath)
  if (!lastProgressPos || horizDistSq(ctx.self.x, ctx.self.z, lastProgressPos.x, lastProgressPos.z) < 0.025) {
    stuckTicks++;
    if (stuckTicks === 10) {
      needJump = true;
    } else if (stuckTicks >= 20) {
      ticksSinceRepath = 999;
      stuckTicks = 0;
    }
  } else {
    lastProgressPos = { x: ctx.self.x, y: ctx.self.y, z: ctx.self.z };
    stuckTicks = 0;
  }

  // Fast 2.0-second local stuck detector (immune to jumping in place; resets anchor so callers don't deadlock!)
  if (!progressAnchor) {
    progressAnchor = { x: ctx.self.x, y: ctx.self.y, z: ctx.self.z };
    noProgressTicks = 0;
  } else {
    var movedHorizSq = horizDistSq(ctx.self.x, ctx.self.z, progressAnchor.x, progressAnchor.z);
    var climbedGrounded = ctx.self.onGround && Math.abs(ctx.self.y - progressAnchor.y) >= 0.9;
    if (movedHorizSq >= 0.64 || climbedGrounded) {
      progressAnchor = { x: ctx.self.x, y: ctx.self.y, z: ctx.self.z };
      noProgressTicks = 0;
      stuckFlag = false;
    } else {
      noProgressTicks += hasPath ? 1 : 2;
      if (noProgressTicks >= 40) {
        stuckFlag = true;
        noProgressTicks = 0;
        progressAnchor = null;
        currentPath = [];
        ctx.raw.clearControls();
        return "STUCK";
      }
    }
  }

  steerWorldDirection(ctx, steerX - ctx.self.x, steerZ - ctx.self.z, needJump, false, !!sprint);
  return "MOVING";
}

function pathTo(ctx, tx, ty, tz, sprint, stopDist) {
  return pathToStatus(ctx, tx, ty, tz, sprint, stopDist) === "ARRIVED";
}

function toward(ctx, tx, ty, tz, sprint) {
  var dx = tx - ctx.self.x;
  var dz = tz - ctx.self.z;
  var jump = ctx.self.inWater || (ty > ctx.self.y + 0.6 && (dx * dx + dz * dz) < 3.0);
  steerWorldDirection(ctx, dx, dz, jump, false, !!sprint);
}

function awayFrom(ctx, threatX, threatY, threatZ, sprint) {
  var awayX = ctx.self.x - threatX;
  var awayZ = ctx.self.z - threatZ;
  var baseAngle = Math.atan2(awayZ, awayX);
  var offsetsDeg = [0, 32, -32, 65, -65];
  for (var i = 0; i < offsetsDeg.length; i++) {
    var ang = baseAngle + offsetsDeg[i] * Math.PI / 180.0;
    var nx = Math.cos(ang);
    var nz = Math.sin(ang);
    var px = Math.floor(ctx.self.x + nx * 1.6);
    var py = Math.floor(ctx.self.y);
    var pz = Math.floor(ctx.self.z + nz * 1.6);
    if (ctx.nav.canStandAt(px, py, pz) || ctx.nav.canStandAt(px, py - 1, pz) || ctx.nav.canStandAt(px, py + 1, pz)) {
      var jump = ctx.nav.canStandAt(px, py + 1, pz) && !ctx.nav.canStandAt(px, py, pz);
      steerWorldDirection(ctx, nx, nz, jump || ctx.self.inWater, false, !!sprint);
      return;
    }
  }
  steerWorldDirection(ctx, awayX, awayZ, ctx.self.inWater, !ctx.self.flying, false);
}

function orbit(ctx, cx, cy, cz, desiredRadius, fast) {
  orbitFlipTimer++;
  if (orbitFlipTimer >= 36) {
    orbitFlipTimer = 0;
    if (Math.random() < 0.45) orbitDir = -orbitDir;
  }
  var dx = ctx.self.x - cx;
  var dz = ctx.self.z - cz;
  var dist = Math.max(0.01, Math.sqrt(dx * dx + dz * dz));
  var rx = dx / dist;
  var rz = dz / dist;

  var tx = -rz * orbitDir;
  var tz = rx * orbitDir;
  var radialPush = Math.max(-0.75, Math.min(0.75, (desiredRadius - dist) * 0.45));
  var moveX = tx + rx * radialPush;
  var moveZ = tz + rz * radialPush;

  var px = Math.floor(ctx.self.x + moveX * 1.3);
  var py = Math.floor(ctx.self.y);
  var pz = Math.floor(ctx.self.z + moveZ * 1.3);
  if (!ctx.nav.canStandAt(px, py, pz) && !ctx.nav.canStandAt(px, py - 1, pz)) {
    orbitDir = -orbitDir;
    moveX = -tx + rx * radialPush;
    moveZ = -tz + rz * radialPush;
  }
  steerWorldDirection(ctx, moveX, moveZ, ctx.self.inWater, false, !!fast);
}

module.exports = {
  stop: stop,
  swimUp: swimUp,
  pathTo: pathTo,
  pathToStatus: pathToStatus,
  isStuck: isStuck,
  resetStuck: resetStuck,
  toward: toward,
  awayFrom: awayFrom,
  orbit: orbit,
  lookAtFriend: lookAtFriend
};
