// @query: Audit mob-spawnable dark spots (including roofed interiors inside zones), hazards, and known containers inside a zone or radius.
// @params: { zone_id?: string, radius?: 18, center_x?: self.x, center_y?: self.y, center_z?: self.z, min_light?: 1, max_dark_spots?: 24 }

function pointInBox(px, py, pz, minX, minY, minZ, maxX, maxY, maxZ, pad) {
  return px >= (minX - pad) && px <= (maxX + pad)
      && py >= (minY - pad) && py <= (maxY + pad)
      && pz >= (minZ - pad) && pz <= (maxZ + pad);
}

module.exports = function(ctx, params) {
  var p = params || {};
  var zoneId = p.zone_id ? String(p.zone_id).trim().toLowerCase() : "";
  var zoneUsed = null;
  if (zoneId && ctx.map) {
    var zones = ctx.map.getZones("");
    for (var zi = 0; zi < zones.length; zi++) {
      if (String(zones[zi].id || "").toLowerCase() === zoneId) {
        zoneUsed = zones[zi];
        break;
      }
    }
  }

  var minX, minY, minZ, maxX, maxY, maxZ;
  if (zoneUsed && zoneUsed.min && zoneUsed.max) {
    minX = Math.floor(zoneUsed.min[0]);
    minY = Math.floor(zoneUsed.min[1]);
    minZ = Math.floor(zoneUsed.min[2]);
    maxX = Math.floor(zoneUsed.max[0]);
    maxY = Math.floor(zoneUsed.max[1]);
    maxZ = Math.floor(zoneUsed.max[2]);
  } else {
    var r = Math.max(4, Math.min(32, Math.floor(p.radius || 18)));
    var cx = Math.floor(p.center_x !== undefined ? p.center_x : ctx.self.x);
    var cy = Math.floor(p.center_y !== undefined ? p.center_y : ctx.self.y);
    var cz = Math.floor(p.center_z !== undefined ? p.center_z : ctx.self.z);
    minX = cx - r; maxX = cx + r;
    minY = cy - 8; maxY = cy + 8;
    minZ = cz - r; maxZ = cz + r;
  }

  if (maxX - minX > 64) { var midX = Math.floor((minX + maxX) / 2); minX = midX - 32; maxX = midX + 32; }
  if (maxZ - minZ > 64) { var midZ = Math.floor((minZ + maxZ) / 2); minZ = midZ - 32; maxZ = midZ + 32; }

  var span = Math.max(maxX - minX, maxZ - minZ);
  var step = span > 28 ? 2 : 1;
  var minLight = Math.max(1, Math.min(15, Math.floor(p.min_light !== undefined ? p.min_light : 1)));
  var maxDark = Math.max(1, Math.min(48, Math.floor(p.max_dark_spots || 24)));

  var sampled = 0;
  var skippedOutOfRange = 0;
  var yCapped = false;
  var rawDark = [];

  function checkStandableCell(x, checkY, z) {
    var dx = (x + 0.5) - ctx.self.x;
    var dy = (checkY + 0.5) - ctx.self.eyeY;
    var dz = (z + 0.5) - ctx.self.z;
    if (dx * dx + dy * dy + dz * dz > 2304) {
      skippedOutOfRange++;
      return;
    }
    sampled++;
    if (ctx.nav && (!ctx.nav.canStandAt(x, checkY, z) || ctx.nav.isHazard(x, checkY, z))) return;
    if (!ctx.sensors.isFullSolid(x, checkY - 1, z)) return;
    if (ctx.sensors.hasBlockTag(x, checkY - 1, z, "#minecraft:leaves")) return;
    if (ctx.sensors.getFluidAt) {
      var fl = ctx.sensors.getFluidAt(x, checkY, z);
      if (fl && !fl.empty) return;
    }
    if (ctx.sensors.canBeReplaced && !ctx.sensors.canBeReplaced(x, checkY, z)) return;
    var sl = ctx.sensors.getSkyLight(x, checkY, z);
    if (p.ignore_sky_lit === true && sl >= 12) return;
    var bl = ctx.sensors.getBlockLight(x, checkY, z);
    if (bl < minLight) {
      rawDark.push({
        x: x,
        y: checkY,
        z: z,
        block_light: bl,
        sky_light: sl
      });
    }
  }

  for (var x = minX; x <= maxX; x += step) {
    for (var z = minZ; z <= maxZ; z += step) {
      if (!ctx.sensors.isLoaded(x, z)) continue;
      if (zoneUsed) {
        var yTop = Math.min(maxY, minY + 12);
        if (maxY > yTop) yCapped = true;
        for (var iy = minY; iy <= yTop; iy++) {
          if (ctx.nav && ctx.nav.canStandAt(x, iy, z)) {
            checkStandableCell(x, iy, z);
          }
        }
      } else {
        var candidateY = ctx.sensors.getSurfaceY(x, z);
        if (candidateY >= minY && candidateY <= maxY) {
          checkStandableCell(x, candidateY, z);
        }
      }
    }
  }

  var pickedDark = [];
  for (var i = 0; i < rawDark.length && pickedDark.length < maxDark; i++) {
    var d = rawDark[i];
    var covered = false;
    for (var j = 0; j < pickedDark.length; j++) {
      var ex = pickedDark[j];
      if (Math.abs(d.x - ex.x) <= 3 && Math.abs(d.z - ex.z) <= 3 && Math.abs(d.y - ex.y) <= 2) {
        covered = true;
        break;
      }
    }
    if (!covered) pickedDark.push(d);
  }

  var nearHazards = [];
  var nearContainers = [];
  if (ctx.map) {
    var allHaz = ctx.map.getPois("hazard", false).concat(ctx.map.getPois("spawner", false));
    for (var hi = 0; hi < allHaz.length && nearHazards.length < 24; hi++) {
      var h = allHaz[hi];
      if (pointInBox(h.x, h.y, h.z, minX, minY, minZ, maxX, maxY, maxZ, 6)) {
        nearHazards.push({ id: h.id, kind: h.kind, x: h.x, y: h.y, z: h.z, note: h.note });
      }
    }
    var allCons = ctx.map.getContainers("");
    for (var ci = 0; ci < allCons.length && nearContainers.length < 24; ci++) {
      var c = allCons[ci];
      if (pointInBox(c.x, c.y, c.z, minX, minY, minZ, maxX, maxY, maxZ, 4)) {
        nearContainers.push({ x: c.x, y: c.y, z: c.z, kind: c.kind, inspected: c.inspected, empty: c.empty });
      }
    }
  }

  return {
    scope: zoneUsed ? zoneUsed.id : (zoneId ? ("missing_zone:" + zoneId) : "radius"),
    bounds: { min: [minX, minY, minZ], max: [maxX, maxY, maxZ] },
    sampled: sampled,
    skipped_out_of_range: skippedOutOfRange,
    y_capped: yCapped,
    dark_count: rawDark.length,
    recommended_torch_spots: pickedDark,
    hazards: nearHazards,
    containers: nearContainers
  };
};
