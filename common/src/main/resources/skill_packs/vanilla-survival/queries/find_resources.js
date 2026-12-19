// @query: Locate a resource across inventory, indexed world_map containers, POIs, nearby blocks (IDs or #tags), and live recipes.
// @params: { query: string, block_radius?: 24, surface_radius?: 48 }

module.exports = function(ctx, params) {
  var p = params || {};
  var rawQuery = p.query ? String(p.query).trim() : "";
  if (!rawQuery) {
    return { error: "params.query is required" };
  }
  var needle = rawQuery.toLowerCase();
  var isTagQuery = needle.indexOf("#") === 0;
  var blockRadius = Math.max(4, Math.min(32, Math.floor(p.block_radius || 24)));
  var surfRadius = Math.max(8, Math.min(80, Math.floor(p.surface_radius || 48)));

  var invTotal = 0;
  var invSlots = [];
  var slots = ctx.sensors.getInventorySlots() || [];
  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    var hit = isTagQuery
        ? (typeof s.hasTag === "function" && s.hasTag(needle))
        : (String(s.id || "").toLowerCase().indexOf(needle) >= 0);
    if (hit) {
      invTotal += s.count;
      if (invSlots.length < 12) {
        invSlots.push({ slot: s.slot, id: s.id, count: s.count });
      }
    }
  }

  var mapNeedle = isTagQuery ? needle.substring(needle.indexOf(":") >= 0 ? (needle.indexOf(":") + 1) : 1) : needle;
  var inContainers = ctx.map ? (ctx.map.findItemInContainers(mapNeedle) || []).slice(0, 10) : [];

  var mapPois = [];
  if (ctx.map) {
    var allPois = ctx.map.getPois("", false) || [];
    for (var pi = 0; pi < allPois.length && mapPois.length < 12; pi++) {
      var poi = allPois[pi];
      var hay = (String(poi.kind || "") + " " + String(poi.note || "") + " " + String(poi.id || "")).toLowerCase();
      if (hay.indexOf(mapNeedle) >= 0) {
        mapPois.push({ id: poi.id, kind: poi.kind, x: poi.x, y: poi.y, z: poi.z, note: poi.note });
      }
    }
  }

  var seenKeys = {};
  var nearbyBlocks = [];
  var b3d = isTagQuery
      ? (ctx.sensors.scanBlocksByTag(needle, blockRadius, 12, 12) || [])
      : (ctx.sensors.scanBlocks(needle, blockRadius, 12, 12) || []);
  for (var bi = 0; bi < b3d.length; bi++) {
    var b = b3d[bi];
    var k = b.x + "," + b.y + "," + b.z;
    seenKeys[k] = true;
    nearbyBlocks.push({
      x: b.x, y: b.y, z: b.z, id: b.id,
      dist: Math.round(b.distance * 10) / 10
    });
  }
  if (nearbyBlocks.length < 6) {
    var bSurf = isTagQuery
        ? (ctx.sensors.scanSurfaceBlocksByTag(needle, surfRadius, 10) || [])
        : (ctx.sensors.scanSurfaceBlocks(needle, surfRadius, 10) || []);
    for (var si = 0; si < bSurf.length && nearbyBlocks.length < 12; si++) {
      var bs = bSurf[si];
      var sk = bs.x + "," + bs.y + "," + bs.z;
      if (!seenKeys[sk]) {
        seenKeys[sk] = true;
        nearbyBlocks.push({
          x: bs.x, y: bs.y, z: bs.z, id: bs.id,
          dist: Math.round(bs.distance * 10) / 10
        });
      }
    }
  }

  var recs = ctx.recipes ? (ctx.recipes.getFor(mapNeedle) || []).slice(0, 6) : [];

  return {
    query: needle,
    inventory_total: invTotal,
    inventory_slots: invSlots,
    in_containers: inContainers,
    map_pois: mapPois,
    nearby_blocks: nearbyBlocks,
    recipes: recs
  };
};
