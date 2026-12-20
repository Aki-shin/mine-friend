function findSlot(ctx, predicate) {
  var slots = ctx.sensors.getInventorySlots();
  var bestBack = -1;
  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    if (s.slot >= 36) continue;
    if (predicate(s)) {
      if (s.slot < 9) return s.slot;
      if (bestBack < 0) bestBack = s.slot;
    }
  }
  return bestBack;
}

function selectOrSwapToHotbar(ctx, slot) {
  if (slot < 0) return false;
  if (slot < 9) {
    return ctx.raw.selectHotbar(slot);
  }
  var targetHotbar = 8;
  if (ctx.raw.swapSlots(slot, targetHotbar)) {
    return ctx.raw.selectHotbar(targetHotbar);
  }
  return false;
}

function normalizeTag(tagId) {
  var t = String(tagId || "").trim().toLowerCase();
  if (!t) return "";
  return t.indexOf("#") === 0 ? t : ("#" + t);
}

function slotHasTag(s, normTag) {
  if (!s || !normTag) return false;
  if (typeof s.hasTag === "function") {
    return !!s.hasTag(normTag);
  }
  var tags = s.tags || [];
  for (var i = 0; i < tags.length; i++) {
    if (String(tags[i]).toLowerCase() === normTag) return true;
  }
  return false;
}

function countByTag(ctx, tagId) {
  var normTag = normalizeTag(tagId);
  if (!normTag) return 0;
  var slots = ctx.sensors.getInventorySlots();
  var sum = 0;
  for (var i = 0; i < slots.length; i++) {
    if (slotHasTag(slots[i], normTag)) {
      sum += slots[i].count;
    }
  }
  return sum;
}

function hasTag(ctx, tagId) {
  return countByTag(ctx, tagId) > 0;
}

function equipByTag(ctx, tagId) {
  var normTag = normalizeTag(tagId);
  if (!normTag) return false;
  var slot = findSlot(ctx, function(s) {
    return slotHasTag(s, normTag);
  });
  return selectOrSwapToHotbar(ctx, slot);
}

function countItem(ctx, idOrSubstr) {
  if (!idOrSubstr) return 0;
  var raw = String(idOrSubstr).trim();
  if (raw.indexOf("#") === 0) {
    return countByTag(ctx, raw);
  }
  var needle = raw.toLowerCase();
  var slots = ctx.sensors.getInventorySlots();
  var sum = 0;
  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    if (String(s.id).toLowerCase().indexOf(needle) !== -1) {
      sum += s.count;
    }
  }
  return sum;
}

function hasItem(ctx, idOrSubstr) {
  return countItem(ctx, idOrSubstr) > 0;
}

function equipItem(ctx, idOrSubstr) {
  if (!idOrSubstr) return false;
  var raw = String(idOrSubstr).trim();
  if (raw.indexOf("#") === 0) {
    return equipByTag(ctx, raw);
  }
  var needle = raw.toLowerCase();
  var slot = findSlot(ctx, function(s) {
    return String(s.id).toLowerCase().indexOf(needle) !== -1;
  });
  return selectOrSwapToHotbar(ctx, slot);
}

function equipBestFood(ctx, allowEmergencyFood) {
  var slots = ctx.sensors.getInventorySlots();
  var bestSlot = -1;
  var bestScore = -9999;
  var emergency = allowEmergencyFood && (ctx.self.health <= 5 || ctx.self.food <= 2);

  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    if (s.slot >= 36 || !s.isFood) continue;
    var risky = !!s.hasHarmfulEffect;
    if (risky && !emergency) continue;
    var sat = s.saturation !== undefined ? s.saturation : 0.0;
    var score = (s.nutrition + sat * 0.5) - (risky ? 12.0 : 0.0);
    if (score > bestScore) {
      bestScore = score;
      bestSlot = s.slot;
    }
  }
  return bestSlot >= 0 && selectOrSwapToHotbar(ctx, bestSlot);
}

function equipRangedWithAmmo(ctx) {
  var slots = ctx.sensors.getInventorySlots();
  var bowSlot = -1;
  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    if (s.slot >= 36) continue;
    if (s.maxDamage > 0 && s.durabilityLeft <= 1) continue;
    if (s.isProjectileWeapon && String(s.useAction || "") === "bow") {
      if (typeof ctx.sensors.hasAmmoForWeapon === "function" && ctx.sensors.hasAmmoForWeapon(s.slot)) {
        bowSlot = s.slot;
        break;
      }
    }
  }
  if (bowSlot < 0) return false;
  return selectOrSwapToHotbar(ctx, bowSlot);
}

function equipBestMelee(ctx, preferAxe) {
  var slots = ctx.sensors.getInventorySlots();
  var bestSlot = -1;
  var bestScore = 0;
  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    if (s.slot >= 36) continue;
    if (s.maxDamage > 0 && s.durabilityLeft <= 2) continue;
    var dmg = s.attackDamage !== undefined ? s.attackDamage : 1.0;
    if (dmg <= 1.5) continue;
    var spd = s.attackSpeed !== undefined ? s.attackSpeed : 1.0;
    var score = preferAxe
        ? dmg
        : (dmg * Math.min(2.0, Math.max(0.6, spd)));
    if (slotHasTag(s, "#minecraft:swords")) score += 0.5;
    else if (slotHasTag(s, "#minecraft:pickaxes")) score -= 0.5;
    if (score > bestScore) {
      bestScore = score;
      bestSlot = s.slot;
    }
  }
  return bestSlot >= 0 && selectOrSwapToHotbar(ctx, bestSlot);
}

function equipBestToolFor(ctx, x, y, z, minDurabilityReserve) {
  var reserve = minDurabilityReserve || 0;
  var slots = ctx.sensors.getInventorySlots();
  if (ctx.self.creative) {
    if (typeof ctx.sensors.canBreakWithHeldItem === "function" && ctx.sensors.canBreakWithHeldItem(x, y, z)) {
      return true;
    }
    var usedHotbar = {};
    for (var ci = 0; ci < slots.length; ci++) {
      var cs = slots[ci];
      if (cs.slot < 9) usedHotbar[cs.slot] = true;
      if (cs.slot < 36 && typeof ctx.sensors.canAttackBlockWith === "function"
          && ctx.sensors.canAttackBlockWith(cs.slot, x, y, z)) {
        return selectOrSwapToHotbar(ctx, cs.slot);
      }
    }
    for (var hb = 0; hb < 9; hb++) {
      if (!usedHotbar[hb]) {
        return ctx.raw.selectHotbar(hb);
      }
    }
    return false;
  }
  var handEff = ctx.sensors.getEffectiveDestroySpeed(-1, x, y, z);
  var bestHarvestSlot = -1;
  var bestHarvestEff = handEff * 1.05;
  var bestAnySlot = -1;
  var bestAnySpeed = 1.05;

  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    if (s.slot >= 36) continue;
    if (s.maxDamage > 0 && s.durabilityLeft <= reserve) continue;
    if (ctx.sensors.canHarvestWith(s.slot, x, y, z)) {
      var eff = ctx.sensors.getEffectiveDestroySpeed(s.slot, x, y, z);
      if (eff > bestHarvestEff) {
        bestHarvestEff = eff;
        bestHarvestSlot = s.slot;
      }
    }
    var spd = ctx.sensors.getDestroySpeed(s.slot, x, y, z);
    if (spd > bestAnySpeed) {
      bestAnySpeed = spd;
      bestAnySlot = s.slot;
    }
  }
  var chosen = bestHarvestSlot >= 0 ? bestHarvestSlot : bestAnySlot;
  return chosen >= 0 && selectOrSwapToHotbar(ctx, chosen);
}

function equipShieldOffhand(ctx) {
  var slots = ctx.sensors.getInventorySlots();
  for (var j = 0; j < slots.length; j++) {
    if (slots[j].slot === 40 && String(slots[j].useAction || "") === "block") {
      return true;
    }
  }
  if (String(ctx.self.offHandId).indexOf("shield") !== -1) return true;
  var slot = findSlot(ctx, function(s) {
    return String(s.useAction || "") === "block";
  });
  if (slot < 0) return false;
  return ctx.raw.swapSlots(slot, 40);
}

function equipAnyPlaceableBlock(ctx, preferredFilter) {
  if (preferredFilter && equipItem(ctx, preferredFilter)) {
    return true;
  }
  var slots = ctx.sensors.getInventorySlots();
  var bestSlot = -1;
  var bestCount = -1;
  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    if (s.slot >= 36 || !s.isFullSolidBlock) continue;
    var id = String(s.id).toLowerCase();
    if (slotHasTag(s, "#minecraft:beds") || id.indexOf("_ore") !== -1) continue;
    if (slotHasTag(s, "#forge:ores") || slotHasTag(s, "#c:ores")) continue;
    if (s.count > bestCount) {
      bestCount = s.count;
      bestSlot = s.slot;
    }
  }
  return bestSlot >= 0 && selectOrSwapToHotbar(ctx, bestSlot);
}

function craft(ctx, outputOrRecipeSubstr, times) {
  return ctx.raw.craftSimple(String(outputOrRecipeSubstr), times || 1);
}

function transferContainerItems(ctx, itemFilter, toContainer) {
  var containerSlotsCount = ctx.sensors.getContainerSize();
  if (containerSlotsCount <= 0) return 0;
  var rawFilter = itemFilter ? String(itemFilter).trim() : "";
  var isTagFilter = rawFilter.indexOf("#") === 0;
  var needle = isTagFilter ? normalizeTag(rawFilter) : rawFilter.toLowerCase();
  var slots = ctx.sensors.getContainerSlots();
  var moved = 0;
  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    var inContainer = s.slot < containerSlotsCount;
    if (toContainer ? inContainer : !inContainer) continue;
    if (needle) {
      if (isTagFilter) {
        if (!slotHasTag(s, needle)) continue;
      } else if (String(s.id).toLowerCase().indexOf(needle) === -1) {
        continue;
      }
    }
    if (ctx.raw.clickContainerSlot(s.slot, 0, "quick_move")) {
      moved++;
      break;
    }
  }
  return moved;
}

module.exports = {
  countByTag: countByTag,
  hasTag: hasTag,
  equipByTag: equipByTag,
  countItem: countItem,
  hasItem: hasItem,
  equipItem: equipItem,
  equipBestFood: equipBestFood,
  equipRangedWithAmmo: equipRangedWithAmmo,
  equipBestMelee: equipBestMelee,
  equipBestToolFor: equipBestToolFor,
  equipShieldOffhand: equipShieldOffhand,
  equipAnyPlaceableBlock: equipAnyPlaceableBlock,
  craft: craft,
  transferContainerItems: transferContainerItems
};
