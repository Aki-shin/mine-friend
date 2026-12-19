// @skill: Autonomously craft planks, sticks, crafting_table (and place it), plus wooden/stone axe and/or pickaxe
// @params: { needAxe?: true, needPickaxe?: false }
// @limits: Crafts wooden/stone tools only; does not smelt iron or craft torches/furnaces yet
var bt = require("core/bt");
var Status = bt.Status;
var inv = require("motor/inventory_ops");

var tickCounter = 0;
var lastActionTick = -10;
var placeFailCount = 0;

var TABLE_OFFSETS = [
  { dx: 2, dz: 0 }, { dx: -2, dz: 0 }, { dx: 0, dz: 2 }, { dx: 0, dz: -2 },
  { dx: 1, dz: 1 }, { dx: -1, dz: 1 }, { dx: 1, dz: -1 }, { dx: -1, dz: -1 },
  { dx: 2, dz: 1 }, { dx: -2, dz: 1 }, { dx: 1, dz: 2 }, { dx: -1, dz: -2 }
];

function isReplaceable(id) {
  return id === "minecraft:air" || id === "minecraft:cave_air"
      || id === "minecraft:short_grass" || id === "minecraft:tall_grass"
      || id === "minecraft:fern" || id === "minecraft:snow";
}

function hasWorkingTool(ctx, kind) {
  var slots = ctx.sensors.getInventorySlots();
  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    if (s.slot >= 36) continue;
    if (s.maxDamage > 0 && s.durabilityLeft <= 2) continue;
    var id = String(s.id);
    if (kind === "axe" && id.indexOf("_axe") !== -1 && id.indexOf("pickaxe") === -1) return true;
    if (kind === "pickaxe" && id.indexOf("_pickaxe") !== -1) return true;
  }
  return false;
}

function findTableSpot(ctx) {
  var bx = Math.floor(ctx.self.x);
  var by = Math.floor(ctx.self.y);
  var bz = Math.floor(ctx.self.z);
  for (var i = 0; i < TABLE_OFFSETS.length; i++) {
    var tx = bx + TABLE_OFFSETS[i].dx;
    var tz = bz + TABLE_OFFSETS[i].dz;
    for (var dy = 0; dy >= -1; dy--) {
      var ty = by + dy;
      var cur = String(ctx.sensors.getBlockId(tx, ty, tz));
      if (isReplaceable(cur) && ctx.nav.isSolidSupport(tx, ty - 1, tz)) {
        if (ctx.motor.place.findSupportFace(ctx, tx, ty, tz)) {
          return { x: tx, y: ty, z: tz };
        }
      }
    }
  }
  return null;
}

module.exports = {
  tick: function(ctx, params) {
    tickCounter++;
    var wantAxe = params.needAxe !== false && !hasWorkingTool(ctx, "axe");
    var wantPick = !!params.needPickaxe && !hasWorkingTool(ctx, "pickaxe");
    if (!wantAxe && !wantPick) {
      placeFailCount = 0;
      return Status.FAILURE;
    }

    var logs = inv.countItem(ctx, "_log");
    var planks = inv.countItem(ctx, "_planks");
    var sticks = inv.countItem(ctx, "minecraft:stick");
    var cobble = inv.countItem(ctx, "cobblestone");
    var hasTableItem = inv.hasItem(ctx, "crafting_table");
    var tables = ctx.sensors.scanBlocks("crafting_table", 8, 3, 1);
    var nearTable = tables && tables.length > 0 ? tables[0] : null;

    var neededPlanks = 0;
    if (!nearTable && !hasTableItem) neededPlanks += 4;
    if (sticks < 2) neededPlanks += 2;
    if (wantAxe && cobble < 3) neededPlanks += 3;
    if (wantPick && cobble < 3) neededPlanks += 3;

    var totalWoodPlanks = planks + logs * 4;
    if (totalWoodPlanks < neededPlanks) {
      return Status.FAILURE;
    }

    if (tickCounter - lastActionTick < 4) {
      return Status.RUNNING;
    }

    // 1. Convert logs to planks if needed
    if (planks < neededPlanks && logs > 0) {
      var craftedP = inv.craft(ctx, "_planks", Math.min(logs, Math.ceil((neededPlanks - planks) / 4)));
      if (craftedP > 0) {
        lastActionTick = tickCounter;
        ctx.events.logActivity("Crafted planks (" + craftedP + "x)");
        return Status.RUNNING;
      }
    }

    // 2. Craft crafting table if none nearby or in inventory
    if (!nearTable && !hasTableItem) {
      if (planks >= 4 && inv.craft(ctx, "crafting_table", 1) > 0) {
        lastActionTick = tickCounter;
        ctx.events.logActivity("Crafted crafting_table");
        return Status.RUNNING;
      }
      return Status.FAILURE;
    }

    // 3. Craft sticks if fewer than 2
    if (sticks < 2) {
      if (planks >= 2 && inv.craft(ctx, "stick", 1) > 0) {
        lastActionTick = tickCounter;
        ctx.events.logActivity("Crafted sticks");
        return Status.RUNNING;
      }
      return Status.FAILURE;
    }

    // 4. Place crafting table nearby if holding one
    if (!nearTable && hasTableItem) {
      if (placeFailCount >= 12) {
        return Status.FAILURE;
      }
      var spot = findTableSpot(ctx);
      if (!spot) {
        placeFailCount++;
        return Status.FAILURE;
      }
      ctx.move.stop();
      var placed = ctx.motor.place.placeAt(ctx, spot.x, spot.y, spot.z, "crafting_table");
      lastActionTick = tickCounter;
      if (placed) {
        placeFailCount = 0;
        ctx.events.logActivity("Placed crafting_table at (" + spot.x + ", " + spot.y + ", " + spot.z + ")");
      } else {
        placeFailCount++;
      }
      return Status.RUNNING;
    }

    // 5. Walk within crafting range of nearby table
    if (nearTable && nearTable.distance > 4.2) {
      var navSt = ctx.motor.nav.pathToStatus(ctx, nearTable.x + 0.5, nearTable.y, nearTable.z + 0.5, false, 2.8);
      if (navSt === "STUCK") {
        ctx.motor.nav.resetStuck();
        return Status.FAILURE;
      }
      return Status.RUNNING;
    }

    // 6. Craft axe / pickaxe (prefer stone if cobblestone available)
    if (wantAxe) {
      var axeRecipe = cobble >= 3 ? "stone_axe" : "wooden_axe";
      if (inv.craft(ctx, axeRecipe, 1) > 0) {
        lastActionTick = tickCounter;
        ctx.events.logActivity("Crafted " + axeRecipe);
        ctx.state.pushStm("craft", "Crafted " + axeRecipe + " at crafting table");
        return Status.RUNNING;
      }
    }
    if (wantPick) {
      var pickRecipe = cobble >= 3 ? "stone_pickaxe" : "wooden_pickaxe";
      if (inv.craft(ctx, pickRecipe, 1) > 0) {
        lastActionTick = tickCounter;
        ctx.events.logActivity("Crafted " + pickRecipe);
        ctx.state.pushStm("craft", "Crafted " + pickRecipe + " at crafting table");
        return Status.RUNNING;
      }
    }

    return Status.FAILURE;
  }
};
