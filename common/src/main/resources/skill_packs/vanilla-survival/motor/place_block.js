var inv = require("motor/inventory_ops");

var SUPPORT_OFFSETS = [
  { dx: 0, dy: -1, dz: 0, face: "up", hox: 0.5, hoy: 1.0, hoz: 0.5 },
  { dx: 0, dy: 0, dz: -1, face: "south", hox: 0.5, hoy: 0.5, hoz: 1.0 },
  { dx: 0, dy: 0, dz: 1, face: "north", hox: 0.5, hoy: 0.5, hoz: 0.0 },
  { dx: -1, dy: 0, dz: 0, face: "east", hox: 1.0, hoy: 0.5, hoz: 0.5 },
  { dx: 1, dy: 0, dz: 0, face: "west", hox: 0.0, hoy: 0.5, hoz: 0.5 },
  { dx: 0, dy: 1, dz: 0, face: "down", hox: 0.5, hoy: 0.0, hoz: 0.5 }
];

var INTERACTABLE_HINTS = [
  "crafting_table", "chest", "furnace", "smoker", "barrel", "hopper",
  "dropper", "dispenser", "anvil", "enchanting", "brewing", "loom",
  "cartography", "smithing", "grindstone", "stonecutter", "lectern",
  "door", "trapdoor", "fence_gate", "bed", "button", "lever", "shulker_box"
];

function isUnknownBlockId(id) {
  return id === "occluded" || id === "unloaded";
}

function isReplaceableId(id) {
  return id === "minecraft:air" || id === "minecraft:cave_air" || id === "minecraft:short_grass"
      || id === "minecraft:tall_grass" || id === "minecraft:fern" || id === "minecraft:water" || id === "minecraft:snow";
}

function isReplaceableAt(ctx, x, y, z) {
  if (isUnknownBlockId(String(ctx.sensors.getBlockId(x, y, z)))) {
    return false;
  }
  if (ctx && ctx.sensors && typeof ctx.sensors.canBeReplaced === "function") {
    return !!ctx.sensors.canBeReplaced(x, y, z);
  }
  return isReplaceableId(String(ctx.sensors.getBlockId(x, y, z)));
}

function isInteractableId(id) {
  for (var i = 0; i < INTERACTABLE_HINTS.length; i++) {
    if (id.indexOf(INTERACTABLE_HINTS[i]) !== -1) return true;
  }
  return false;
}

function overlapsBody(ctx, bx, by, bz) {
  var minX = ctx.self.x - 0.32;
  var maxX = ctx.self.x + 0.32;
  var minY = ctx.self.bbMinY;
  var maxY = minY + 1.82;
  var minZ = ctx.self.z - 0.32;
  var maxZ = ctx.self.z + 0.32;
  return maxX > bx && minX < bx + 1 && maxY > by && minY < by + 1 && maxZ > bz && minZ < bz + 1;
}

function findSupportFace(ctx, x, y, z) {
  var fallbackInteractable = null;
  for (var i = 0; i < SUPPORT_OFFSETS.length; i++) {
    var o = SUPPORT_OFFSETS[i];
    var nx = x + o.dx;
    var ny = y + o.dy;
    var nz = z + o.dz;
    if (!ctx.sensors.isLoaded(nx, nz)) continue;
    var nid = String(ctx.sensors.getBlockId(nx, ny, nz));
    if (isUnknownBlockId(nid)) continue;
    if (!isReplaceableAt(ctx, nx, ny, nz) && !ctx.nav.isHazard(nx, ny, nz)) {
      var hasBe = typeof ctx.sensors.hasBlockEntity === "function" && ctx.sensors.hasBlockEntity(nx, ny, nz);
      var hit = {
        sx: nx, sy: ny, sz: nz, face: o.face,
        hx: nx + o.hox, hy: ny + o.hoy, hz: nz + o.hoz,
        interactable: hasBe || isInteractableId(nid)
      };
      if (!hit.interactable) {
        return hit;
      }
      if (!fallbackInteractable) {
        fallbackInteractable = hit;
      }
    }
  }
  return fallbackInteractable;
}

function placeAt(ctx, x, y, z, itemFilter) {
  if (!ctx.sensors.isLoaded(x, z)) return false;
  var curId = String(ctx.sensors.getBlockId(x, y, z));
  if (isUnknownBlockId(curId)) return false;
  if (!isReplaceableAt(ctx, x, y, z)) return true;
  if (overlapsBody(ctx, x, y, z)) return false;

  var sup = findSupportFace(ctx, x, y, z);
  if (!sup) return false;
  if (!inv.equipAnyPlaceableBlock(ctx, itemFilter)) return false;

  ctx.raw.lookAt(sup.hx, sup.hy, sup.hz, 50.0);
  if (typeof ctx.raw.placeBlockFace === "function") {
    ctx.raw.placeBlockFace(sup.sx, sup.sy, sup.sz, sup.face, sup.hx, sup.hy, sup.hz, "main", false);
  } else {
    ctx.raw.interactBlockFace(sup.sx, sup.sy, sup.sz, sup.face, sup.hx, sup.hy, sup.hz, "main", false);
  }
  var afterId = String(ctx.sensors.getBlockId(x, y, z));
  return !isUnknownBlockId(afterId) && !isReplaceableAt(ctx, x, y, z);
}

function pillarStep(ctx, itemFilter) {
  var bx = Math.floor(ctx.self.x);
  var by = Math.floor(ctx.self.y);
  var bz = Math.floor(ctx.self.z);

  var headId = String(ctx.sensors.getBlockId(bx, by + 2, bz));
  if (isUnknownBlockId(headId) || !isReplaceableAt(ctx, bx, by + 2, bz) || !ctx.nav.isPassable(bx, by + 2, bz)) {
    return "BLOCKED";
  }
  if (!inv.equipAnyPlaceableBlock(ctx, itemFilter)) {
    return "NO_BLOCKS";
  }
  ctx.raw.setRotation(ctx.self.yaw, 88.0, 60.0);
  ctx.raw.setControls(0.0, 0.0, true, false, false);

  var targetY = by;
  var footId = String(ctx.sensors.getBlockId(bx, targetY, bz));
  if (!isUnknownBlockId(footId) && !isReplaceableAt(ctx, bx, targetY, bz)) {
    return "PLACED";
  }
  if (ctx.self.bbMinY >= targetY + 1.02) {
    if (typeof ctx.raw.placeBlockFace === "function") {
      ctx.raw.placeBlockFace(bx, targetY - 1, bz, "up", bx + 0.5, targetY, bz + 0.5, "main", false);
    } else {
      ctx.raw.interactBlockFace(bx, targetY - 1, bz, "up", bx + 0.5, targetY, bz + 0.5, "main", false);
    }
    var postId = String(ctx.sensors.getBlockId(bx, targetY, bz));
    if (!isUnknownBlockId(postId) && !isReplaceableAt(ctx, bx, targetY, bz)) {
      return "PLACED";
    }
  }
  return "JUMPING";
}

function mineAt(ctx, x, y, z) {
  if (!ctx.sensors.isLoaded(x, z)) return false;
  var curId = String(ctx.sensors.getBlockId(x, y, z));
  if (isUnknownBlockId(curId)) return false;
  if (isReplaceableAt(ctx, x, y, z)) return true;
  inv.equipBestToolFor(ctx, x, y, z, 2);
  if (typeof ctx.sensors.canBreakWithHeldItem === "function" && !ctx.sensors.canBreakWithHeldItem(x, y, z)) {
    return false;
  }
  if (!ctx.self.creative
      && ctx.sensors.getEffectiveDestroySpeed(ctx.self.selectedSlot, x, y, z) <= 0.0
      && ctx.sensors.getEffectiveDestroySpeed(-1, x, y, z) <= 0.0) {
    return false;
  }
  ctx.raw.lookAt(x + 0.5, y + 0.5, z + 0.5, 45.0);
  return ctx.raw.mineBlockFace(x, y, z, "up");
}

function placeTorchIfDark(ctx, minLight) {
  if (!inv.hasItem(ctx, "torch")) return false;
  var fx = Math.floor(ctx.self.x);
  var fy = Math.floor(ctx.self.y);
  var fz = Math.floor(ctx.self.z);
  if (ctx.sensors.getBlockLight(fx, fy, fz) >= (minLight || 6)) return false;
  if (!ctx.nav.isSolidSupport(fx, fy - 1, fz)) return false;
  return placeAt(ctx, fx, fy, fz, "torch");
}

module.exports = {
  isReplaceableId: isReplaceableId,
  isReplaceableAt: isReplaceableAt,
  isInteractableId: isInteractableId,
  findSupportFace: findSupportFace,
  placeAt: placeAt,
  pillarStep: pillarStep,
  mineAt: mineAt,
  placeTorchIfDark: placeTorchIfDark
};
