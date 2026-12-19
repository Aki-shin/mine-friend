// @skill: Passive spatial indexer — populates world_map (containers, stations, beds, hazards, ores) using one visible-only CSV scan per round-robin step at zero token cost.
var phase = 0;

function recordContainerBlocks(ctx, blocks) {
  if (!blocks) return;
  for (var i = 0; i < blocks.length; i++) {
    var b = blocks[i];
    ctx.map.recordContainer({ x: b.x, y: b.y, z: b.z, kind: b.id, inspected: false });
  }
}

function recordPoiBlocks(ctx, blocks, kindFn) {
  if (!blocks) return;
  for (var i = 0; i < blocks.length; i++) {
    var b = blocks[i];
    var id = String(b.id || "");
    var kind = kindFn(ctx, b, id);
    ctx.map.upsertPoi({ kind: kind, x: b.x, y: b.y, z: b.z, note: id });
  }
}

module.exports = {
  tick: function(ctx) {
    if (!ctx || !ctx.map || !ctx.sensors) return "SUCCESS";
    var step = phase % 4;
    phase++;

    if (step === 0) {
      recordContainerBlocks(ctx, ctx.sensors.scanVisibleBlocks("chest,barrel,furnace,smoker,blast_furnace,hopper", 14, 6, 12, 0));
    } else if (step === 1) {
      recordPoiBlocks(ctx, ctx.sensors.scanVisibleBlocks("crafting_table,anvil,#minecraft:beds,enchanting_table,brewing_stand", 16, 6, 10, 0), function(c, b, id) {
        if (id.indexOf("_bed") >= 0 || (c.sensors.hasBlockTag && c.sensors.hasBlockTag(b.x, b.y, b.z, "minecraft:beds"))) {
          return "bed";
        }
        return "station";
      });
    } else if (step === 2) {
      recordPoiBlocks(ctx, ctx.sensors.scanVisibleBlocks("lava,spawner,magma_block", 14, 6, 10, 0), function(c, b, id) {
        return id.indexOf("spawner") >= 0 ? "spawner" : "hazard";
      });
    } else {
      recordPoiBlocks(ctx, ctx.sensors.scanVisibleBlocks("_ore,ancient_debris", 12, 5, 10, 0), function() {
        return "ore";
      });
    }
    return "SUCCESS";
  }
};
