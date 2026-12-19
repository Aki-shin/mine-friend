// @query: Find flat, dry, hazard-free, non-protected buildable sites near a center coordinate using engine geometry and tags.
// @params: { width?: 7, depth?: 7, radius?: 28, step?: 2, max_slope?: 1, center_x?: self.x, center_z?: self.z, allow_protected?: false, limit?: 5 }

module.exports = function(ctx, params) {
  var p = params || {};
  var width = Math.max(3, Math.min(17, Math.floor(p.width || 7)));
  var depth = Math.max(3, Math.min(17, Math.floor(p.depth || 7)));
  var radius = Math.max(6, Math.min(40, Math.floor(p.radius || 28)));
  var step = Math.max(1, Math.min(6, Math.floor(p.step || 2)));
  var maxSlope = Math.max(0, Math.min(4, Math.floor(p.max_slope !== undefined ? p.max_slope : 1)));
  var centerX = Math.floor(p.center_x !== undefined ? p.center_x : ctx.self.x);
  var centerZ = Math.floor(p.center_z !== undefined ? p.center_z : ctx.self.z);
  var allowProtected = !!p.allow_protected;
  var limit = Math.max(1, Math.min(12, Math.floor(p.limit || 5)));

  var zones = (!allowProtected && ctx.map) ? (ctx.map.getZones("") || []) : [];
  var protZones = [];
  for (var zi = 0; zi < zones.length; zi++) {
    var zn = zones[zi];
    if (zn && zn.protected && zn.min && zn.max) protZones.push(zn);
  }
  function isProtLocal(px, py, pz) {
    for (var pi = 0; pi < protZones.length; pi++) {
      var pzObj = protZones[pi];
      if (px >= pzObj.min[0] && px <= pzObj.max[0]
          && py >= pzObj.min[1] && py <= pzObj.max[1]
          && pz >= pzObj.min[2] && pz <= pzObj.max[2]) {
        return true;
      }
    }
    return false;
  }

  var colCache = {};
  function evalCol(cx, cz) {
    var key = cx + "," + cz;
    if (colCache[key] !== undefined) return colCache[key];
    if (!ctx.sensors.isLoaded(cx, cz)) {
      colCache[key] = null;
      return null;
    }
    var sy = ctx.sensors.getSurfaceY(cx, cz);
    if (sy < -60 || (!allowProtected && isProtLocal(cx, sy, cz))) {
      colCache[key] = null;
      return null;
    }
    if (!ctx.sensors.isFullSolid(cx, sy - 1, cz) || !ctx.sensors.canBeReplaced(cx, sy, cz)) {
      colCache[key] = null;
      return null;
    }
    if (ctx.sensors.hasBlockTag(cx, sy - 1, cz, "#minecraft:ice")
        || ctx.sensors.hasBlockTag(cx, sy - 1, cz, "#minecraft:leaves")) {
      colCache[key] = null;
      return null;
    }
    if (ctx.nav && (ctx.nav.isHazard(cx, sy - 1, cz) || ctx.nav.isHazard(cx, sy, cz))) {
      colCache[key] = null;
      return null;
    }
    var entry = { y: sy };
    colCache[key] = entry;
    return entry;
  }

  var halfW = Math.floor(width / 2);
  var halfD = Math.floor(depth / 2);
  var footStep = (width > 11 || depth > 11) ? 2 : 1;
  var candidates = [];
  var scanned = 0;

  for (var dx = -radius; dx <= radius; dx += step) {
    for (var dz = -radius; dz <= radius; dz += step) {
      if (dx * dx + dz * dz > radius * radius) continue;
      var ax = centerX + dx;
      var az = centerZ + dz;
      scanned++;

      var centerCol = evalCol(ax, az);
      if (!centerCol) continue;
      var cy = centerCol.y;
      if (ctx.nav && !ctx.nav.canStandAt(ax, cy, az)) continue;

      var minY = 9999;
      var maxY = -9999;
      var valid = true;

      for (var fx = -halfW; fx <= halfW && valid; fx += footStep) {
        for (var fz = -halfD; fz <= halfD; fz += footStep) {
          var col = evalCol(ax + fx, az + fz);
          if (!col) {
            valid = false;
            break;
          }
          if (col.y < minY) minY = col.y;
          if (col.y > maxY) maxY = col.y;
          if ((maxY - minY) > maxSlope) {
            valid = false;
            break;
          }
        }
      }

      if (valid && maxY >= minY) {
        var slope = maxY - minY;
        var dist = Math.round(Math.sqrt(dx * dx + dz * dz) * 10) / 10;
        var avgY = Math.round((minY + maxY) * 0.5);
        var yDiff = Math.abs(avgY - Math.floor(ctx.self.y));
        var score = Math.round((slope * 15.0 + dist * 0.6 + yDiff * 1.5) * 10) / 10;
        candidates.push({
          x: ax,
          y: avgY,
          z: az,
          min_y: minY,
          max_y: maxY,
          slope: slope,
          dist: dist,
          biome: ctx.sensors.getBiomeAt(ax, cy, az),
          score: score
        });
      }
    }
  }

  candidates.sort(function(a, b) { return a.score - b.score; });

  var picked = [];
  var minSep = Math.max(3, Math.floor(Math.min(width, depth) * 0.7));
  var minSepSq = minSep * minSep;
  for (var i = 0; i < candidates.length && picked.length < limit; i++) {
    var c = candidates[i];
    var tooClose = false;
    for (var j = 0; j < picked.length; j++) {
      var pdx = c.x - picked[j].x;
      var pdz = c.z - picked[j].z;
      if (pdx * pdx + pdz * pdz < minSepSq) {
        tooClose = true;
        break;
      }
    }
    if (!tooClose) picked.push(c);
  }

  return {
    center: { x: centerX, z: centerZ },
    width: width,
    depth: depth,
    scanned_candidates: scanned,
    valid_count: candidates.length,
    sites: picked
  };
};
