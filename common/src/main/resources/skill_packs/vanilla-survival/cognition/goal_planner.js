// @skill: Composable reactive GOAP/HTN goal planner — expands acquire/equip/gather/build/sleep/project goals using live RecipeManager, engine semantics, and auto-discovered skills/*.js primitives
// @params: { goal: { kind: "acquire"|"equip"|"gather"|"build_shelter"|"sleep"|"follow"|"skill"|"project"|"idle", item?, count?, tier?, module?, params? } }
// @limits: Publishes `missing_skill` when a required primitive (e.g. smelting, underground shaft mining, farming) is not yet in skills/*.js; automatically picks up new skills/*.js after hot-reload!
var bt = require("core/bt");
var Status = bt.Status;
var inv = require("motor/inventory_ops");
var chopTree = require("mechanics/chop_tree");
var mineOre = require("mechanics/mine_ore");
var buildShelter = require("mechanics/build_shelter");
var sleepBed = require("mechanics/sleep_bed");
var followFriend = require("mechanics/follow_friend");

var MAX_DEPTH = 6;
var STICKY_MS = 2500;
var FAIL_TTL_MS = 15000;

var discoveredSkills = null;
var lastSkillScanTick = -9999;
var tickNum = 0;

var lastGoalSig = "";
var lastIntentStartedAtMs = 0;
var completedGoalSig = "";
var stickyStep = null;
var stickyUntilMs = 0;
var failCounts = {};
var failBlacklistUntil = {};
var consecutiveFailTicks = 0;
var emittedFailedGoalSig = "";

function buildCompletionPayload(ctx, goal) {
  var payload = { goal: goal };
  try {
    if (ctx.events && typeof ctx.events.consumeOutcome === "function") {
      var outcome = ctx.events.consumeOutcome(15000);
      if (outcome !== null && outcome !== undefined) {
        payload.outcome = outcome;
      }
    }
  } catch (e) {}
  try {
    if (ctx.sensors && typeof ctx.sensors.scanEntities === "function") {
      var nearDrops = ctx.sensors.scanEntities("item", 12.0, false, 32) || [];
      var unprotectedCount = 0;
      for (var i = 0; i < nearDrops.length; i++) {
        var d = nearDrops[i];
        var prot = !!(ctx.map && typeof ctx.map.isProtected === "function"
            && ctx.map.isProtected(Math.floor(d.x), Math.floor(d.y), Math.floor(d.z)));
        if (!prot) unprotectedCount++;
      }
      payload.nearby_drops_count = unprotectedCount;
    }
  } catch (e2) {}
  return payload;
}

function recordGoalFailureTick(ctx, sig, goal, reason) {
  consecutiveFailTicks++;
  if (consecutiveFailTicks < 15) return;
  if (emittedFailedGoalSig === sig) return;
  emittedFailedGoalSig = sig;
  var msg = "Goal failed after " + consecutiveFailTicks + " ticks (" + reason + "): " + sig;
  if (ctx.state) {
    if (typeof ctx.state.patchIntentionStatus === "function") {
      ctx.state.patchIntentionStatus("failed", msg);
    }
    if (typeof ctx.state.pushStm === "function") {
      ctx.state.pushStm("failed", msg);
    }
  }
  if (ctx.events && typeof ctx.events.publishCognitive === "function") {
    ctx.events.publishCognitive("goal_failed", "failed_" + (goal.kind || "goal"), msg, {
      goal: goal,
      reason: String(reason || "failed"),
      consecutive_fail_ticks: consecutiveFailTicks
    }, 30);
  }
}

function normItemId(raw) {
  var s = String(raw || "").trim().toLowerCase();
  if (!s) return "";
  if (s.indexOf("#") === 0 || s.indexOf(":") >= 0 || s.indexOf("_") === 0 || s.indexOf("*") >= 0) return s;
  return "minecraft:" + s;
}

function matchPattern(pattern, candidate) {
  var p = String(pattern || "").trim().toLowerCase();
  var c = String(candidate || "").trim().toLowerCase();
  if (!p || !c) return false;
  if (p === "*" || p === c) return true;
  if (p.indexOf("*") >= 0) {
    var parts = p.split("*");
    if (parts.length === 2) {
      var pre = parts[0];
      var suf = parts[1];
      return (pre === "" || c.indexOf(pre) === 0)
          && (suf === "" || (c.length >= suf.length && c.indexOf(suf, c.length - suf.length) !== -1));
    }
  }
  return c.indexOf(p) >= 0;
}

function countMatching(ctx, itemOrChoices) {
  if (!itemOrChoices) return 0;
  if (typeof itemOrChoices === "string" && itemOrChoices.indexOf("#") === 0) {
    return inv.countByTag(ctx, itemOrChoices);
  }
  var slots = ctx.sensors.getInventorySlots();
  if (!slots || slots.length === 0) return 0;
  var total = 0;
  if (Array.isArray(itemOrChoices)) {
    for (var i = 0; i < slots.length; i++) {
      var sl = slots[i];
      var sid = String(sl.id || "").toLowerCase();
      for (var j = 0; j < itemOrChoices.length; j++) {
        var ch = normItemId(itemOrChoices[j]);
        if (ch.indexOf("#") === 0) {
          if (typeof sl.hasTag === "function" && sl.hasTag(ch)) {
            total += sl.count;
            break;
          }
        } else if (sid === ch || (ch.indexOf("_") === 0 && sid.indexOf(ch) >= 0)) {
          total += sl.count;
          break;
        }
      }
    }
    return total;
  }
  var target = normItemId(itemOrChoices);
  if (!target) return 0;
  if (target.indexOf("#") === 0) {
    return inv.countByTag(ctx, target);
  }
  for (var k = 0; k < slots.length; k++) {
    var id = String(slots[k].id || "").toLowerCase();
    if (target.indexOf("_") === 0) {
      if (id.indexOf(target) >= 0 && (target !== "_log" || id.indexOf("stripped_") < 0)) {
        total += slots[k].count;
      }
    } else if (id === target) {
      total += slots[k].count;
    }
  }
  return total;
}

function getPickaxeTier(ctx) {
  var slots = ctx.sensors.getInventorySlots();
  var best = 0;
  for (var i = 0; i < slots.length; i++) {
    var s = slots[i];
    if (s.maxDamage > 0 && s.durabilityLeft <= 1) continue;
    var isPick = (typeof s.hasTag === "function" && s.hasTag("#minecraft:pickaxes"))
        || String(s.id || "").toLowerCase().indexOf("_pickaxe") >= 0;
    if (!isPick) continue;
    var id = String(s.id || "").toLowerCase();
    if (id.indexOf("netherite") >= 0) best = Math.max(best, 5);
    else if (id.indexOf("diamond") >= 0) best = Math.max(best, 4);
    else if (id.indexOf("iron") >= 0) best = Math.max(best, 3);
    else if (id.indexOf("stone") >= 0) best = Math.max(best, 2);
    else best = Math.max(best, 1);
  }
  return best;
}

function refreshSkills(ctx) {
  if (discoveredSkills !== null && (tickNum - lastSkillScanTick) < 100) {
    return discoveredSkills;
  }
  lastSkillScanTick = tickNum;
  var list = [];
  var names = (typeof ctx.listSkills === "function") ? ctx.listSkills() : [];
  for (var i = 0; i < names.length; i++) {
    var modPath = String(names[i]);
    try {
      var mod = require(modPath);
      if (!mod) continue;
      var tickFn = (typeof mod === "function") ? mod : mod.tick;
      if (typeof tickFn !== "function") continue;
      var provides = null;
      if (Array.isArray(mod.provides)) provides = mod.provides;
      else if (mod.meta && Array.isArray(mod.meta.provides)) provides = mod.meta.provides;
      var hasHandler = (typeof mod.canHandle === "function") || (provides && provides.length > 0);
      if (hasHandler) {
        list.push({
          id: modPath,
          mod: mod,
          tickFn: tickFn,
          provides: provides || [],
          canHandle: (typeof mod.canHandle === "function") ? mod.canHandle : null
        });
      }
    } catch (e) {
      // Ignore non-compatible or broken custom scripts safely
    }
  }
  discoveredSkills = list;
  return list;
}

function findLearnedSkillFor(ctx, goalObj, capabilityTag) {
  var skills = refreshSkills(ctx);
  var item = goalObj && goalObj.item ? normItemId(goalObj.item) : "";
  var kind = goalObj && goalObj.kind ? String(goalObj.kind).toLowerCase() : "";
  var tag = capabilityTag ? String(capabilityTag).toLowerCase() : (kind + ":" + item);

  for (var i = 0; i < skills.length; i++) {
    var s = skills[i];
    if (isBlacklisted("skill:" + s.id + ":" + tag)) continue;
    if (s.canHandle) {
      try {
        if (s.canHandle(ctx, goalObj)) {
          return s;
        }
      } catch (e) {}
      continue;
    }
    for (var j = 0; j < s.provides.length; j++) {
      var pat = s.provides[j];
      if (matchPattern(pat, tag) || (item && matchPattern(pat, item))) {
        return s;
      }
    }
  }
  return null;
}

function isBlacklisted(key) {
  var exp = failBlacklistUntil[key];
  if (!exp) return false;
  if (Date.now() > exp) {
    delete failBlacklistUntil[key];
    delete failCounts[key];
    return false;
  }
  return true;
}

function recordStepFailure(key) {
  var c = (failCounts[key] || 0) + 1;
  failCounts[key] = c;
  if (c >= 3) {
    failBlacklistUntil[key] = Date.now() + FAIL_TTL_MS;
  }
}

function clearStepFailure(key) {
  delete failCounts[key];
}

function isDecompressionRecipe(rec, ctx) {
  var rid = String(rec.recipeId || "").toLowerCase();
  var ings = rec.ingredients || [];
  if (ings.length !== 1) return false;
  var choices = ings[0].choices || [];
  if (choices.length !== 1) return false;
  var only = String(choices[0] || "").toLowerCase();
  var looksPacked = (rid.indexOf("_from_nugget") >= 0)
      || (rid.indexOf("_from_") >= 0 && only.indexOf("_block") >= 0)
      || (only.indexOf("_nugget") >= 0 && String(rec.result || "").indexOf("_ingot") >= 0);
  if (!looksPacked) return false;
  return countMatching(ctx, only) < ings[0].count;
}

function isWoodPlankChoices(choices) {
  if (!choices || choices.length < 3) return false;
  var hits = 0;
  for (var i = 0; i < choices.length; i++) {
    if (String(choices[i]).indexOf("_planks") >= 0) hits++;
  }
  return hits >= 3;
}

function isWoodLogChoices(choices) {
  if (!choices || choices.length === 0) return false;
  var hits = 0;
  for (var i = 0; i < choices.length; i++) {
    var c = String(choices[i]);
    if (c.indexOf("_log") >= 0 || c.indexOf("_wood") >= 0 || c.indexOf("_stem") >= 0) hits++;
  }
  return hits >= Math.min(2, choices.length);
}

function chooseBestIngredientTarget(ctx, choices) {
  if (!choices || choices.length === 0) return "";
  if (isWoodPlankChoices(choices)) return "#minecraft:planks";
  if (isWoodLogChoices(choices)) return "#minecraft:logs";
  var best = choices[0];
  var bestCount = -1;
  for (var i = 0; i < choices.length; i++) {
    var c = countMatching(ctx, choices[i]);
    if (c > bestCount) {
      bestCount = c;
      best = choices[i];
    }
  }
  return best;
}

function scoreRecipe(ctx, rec) {
  if (isDecompressionRecipe(rec, ctx)) return -100;
  var rid = String(rec.recipeId || "").toLowerCase();
  var ings = rec.ingredients || [];
  if (ings.length === 0) return -50;
  var haveFrac = 0;
  var allReady = true;
  for (var i = 0; i < ings.length; i++) {
    var req = ings[i].count || 1;
    var have = countMatching(ctx, ings[i].choices || []);
    if (have < req) allReady = false;
    haveFrac += Math.min(1.0, have / req);
  }
  haveFrac = haveFrac / ings.length;
  var score = haveFrac * 20.0;
  if (allReady) score += 45.0;
  if (rec.kind === "crafting") score += 10.0;
  else if (rec.kind === "smelting") score += 6.0;
  else score += 2.0;
  if (rid.indexOf("bamboo") >= 0 && !allReady) score -= 8.0;
  if (rid === String(rec.result || "").toLowerCase()) score += 3.0;
  return score;
}

function pickBestRecipe(ctx, item) {
  var queryKey = (item === "#minecraft:planks") ? "_planks" : item;
  var recs = (ctx.recipes && typeof ctx.recipes.getFor === "function")
      ? ctx.recipes.getFor(queryKey)
      : [];
  if (!recs || recs.length === 0) return null;
  var best = null;
  var bestScore = -999;
  for (var i = 0; i < recs.length; i++) {
    var r = recs[i];
    if (isBlacklisted("recipe:" + r.recipeId)) continue;
    var sc = scoreRecipe(ctx, r);
    if (sc > bestScore) {
      bestScore = sc;
      best = r;
    }
  }
  return (bestScore > -50) ? best : null;
}

function copyVisitedWith(visited, key) {
  var out = {};
  if (visited) {
    for (var k in visited) {
      if (visited[k]) out[k] = true;
    }
  }
  out[key] = true;
  return out;
}

function scanExposedMiningTarget(ctx, norm) {
  if (norm === "minecraft:cobblestone" || norm === "minecraft:stone") {
    var stoneHits = ctx.sensors.scanVisibleBlocks("minecraft:stone", 16, 8, 12, 0);
    for (var i = 0; i < stoneHits.length; i++) {
      var sb = stoneHits[i];
      var sid = String(sb.id || "");
      if (sid === "minecraft:stone" || sid === "minecraft:cobblestone") {
        return { filter: sid, hit: sb };
      }
    }
    var deepHits = ctx.sensors.scanVisibleBlocks("minecraft:deepslate", 16, 8, 6, 0);
    for (var di = 0; di < deepHits.length; di++) {
      if (String(deepHits[di].id || "") === "minecraft:deepslate") {
        return { filter: "minecraft:deepslate", hit: deepHits[di] };
      }
    }
    return { filter: "minecraft:stone", hit: null };
  }
  var known = {
    "minecraft:coal": "coal_ore",
    "minecraft:raw_iron": "iron_ore",
    "minecraft:iron_ore": "iron_ore",
    "minecraft:raw_copper": "copper_ore",
    "minecraft:copper_ore": "copper_ore",
    "minecraft:raw_gold": "gold_ore",
    "minecraft:gold_ore": "gold_ore",
    "minecraft:diamond": "diamond_ore",
    "minecraft:diamond_ore": "diamond_ore",
    "minecraft:emerald": "emerald_ore",
    "minecraft:redstone": "redstone_ore",
    "minecraft:lapis_lazuli": "lapis_ore"
  };
  var filter = known[norm] || "";
  if (!filter) {
    var bare = norm.indexOf(":") >= 0 ? norm.substring(norm.indexOf(":") + 1) : norm;
    if (bare.indexOf("_ore") >= 0) {
      filter = norm;
    } else if (bare.indexOf("raw_") === 0) {
      filter = bare.substring(4) + "_ore";
    }
  }
  if (!filter) return null;
  var hits = ctx.sensors.scanVisibleBlocks(filter, 16, 8, 4, 0);
  return { filter: filter, hit: (hits && hits.length > 0) ? hits[0] : null };
}

function findKnownCraftingTable(ctx, maxDist) {
  var near = ctx.sensors.scanBlocks("crafting_table", 16, 6, 1);
  if (near && near.length > 0) {
    return { x: near[0].x, y: near[0].y, z: near[0].z, distance: near[0].distance };
  }
  if (ctx.map && typeof ctx.map.getPois === "function") {
    var stations = ctx.map.getPois("station", false) || [];
    var best = null;
    var bestDist = maxDist || 24.0;
    for (var i = 0; i < stations.length; i++) {
      var st = stations[i];
      if (!st || String(st.note || "").indexOf("crafting_table") < 0) continue;
      var dx = st.x - ctx.self.x;
      var dy = st.y - ctx.self.y;
      var dz = st.z - ctx.self.z;
      var dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
      if (dist <= bestDist) {
        var tid = ctx.sensors.isLoaded(st.x, st.z) ? String(ctx.sensors.getBlockId(st.x, st.y, st.z)) : "unloaded";
        if (tid === "unloaded" || tid === "occluded" || tid.indexOf("crafting_table") >= 0) {
          bestDist = dist;
          best = { x: Math.floor(st.x), y: Math.floor(st.y), z: Math.floor(st.z), distance: dist };
        }
      }
    }
    return best;
  }
  return null;
}

function resolveAcquire(ctx, item, count, depth, visited) {
  var norm = normItemId(item);
  var targetCount = Math.max(1, count || 1);
  if (!norm || depth > MAX_DEPTH) return null;

  var have = countMatching(ctx, norm);
  if (have >= targetCount) {
    return { type: "satisfied" };
  }
  if (visited[norm]) {
    return null;
  }
  var nextVisited = copyVisitedWith(visited, norm);

  // 1. Auto-discovered learned primitive in skills/*.js first
  var subGoal = { kind: "acquire", item: norm, count: targetCount };
  var directSkill = findLearnedSkillFor(ctx, subGoal, "acquire:" + norm);
  if (directSkill) {
    return { type: "learned_skill", skill: directSkill, goal: subGoal, key: "skill:" + directSkill.id + ":acquire:" + norm };
  }

  // 2. Built-in wood primitive (#minecraft:logs / stems / modded logs)
  if (norm === "#minecraft:logs" || norm === "_log" || norm.indexOf("_log") >= 0 || norm.indexOf("_stem") >= 0) {
    if (ctx.self.creative) {
      return {
        type: "missing_skill",
        capability: "creative_acquire:" + norm,
        item: norm,
        reason: "Blocks drop no items in Creative mode; use creativeSetSlot instead of survival chopping."
      };
    }
    if (!isBlacklisted("chop_tree")) {
      return { type: "chop_tree", key: "chop_tree", goal: subGoal };
    }
  }

  // 3. Exposed raw mining primitive driven by real engine canHarvestBlock()
  var mineSpec = scanExposedMiningTarget(ctx, norm);
  if (mineSpec && mineSpec.hit && !isBlacklisted("mine_ore:" + mineSpec.filter)) {
    if (ctx.self.creative) {
      return {
        type: "missing_skill",
        capability: "creative_acquire:" + norm,
        item: norm,
        reason: "Blocks drop no items in Creative mode; use creativeSetSlot instead of survival mining."
      };
    }
    var b = mineSpec.hit;
    if (!ctx.sensors.canHarvestBlock(b.x, b.y, b.z)) {
      var tier = getPickaxeTier(ctx);
      var upgradePick = tier < 1 ? "minecraft:wooden_pickaxe"
          : (tier < 2 ? "minecraft:stone_pickaxe" : (tier < 3 ? "minecraft:iron_pickaxe" : (tier < 4 ? "minecraft:diamond_pickaxe" : "")));
      if (upgradePick) {
        var pickStep = resolveAcquire(ctx, upgradePick, 1, depth + 1, nextVisited);
        if (pickStep && pickStep.type !== "satisfied") return pickStep;
      }
      return {
        type: "missing_skill",
        capability: "harvest:" + b.id,
        item: norm,
        reason: "Exposed " + b.id + " requires a stronger harvest tool than currently held."
      };
    }
    return { type: "mine_ore", block: mineSpec.filter, key: "mine_ore:" + mineSpec.filter, goal: subGoal };
  }

  // 4. Live RecipeManager expansion (vanilla + modded crafting, smelting, etc.)
  var rec = pickBestRecipe(ctx, norm);
  if (rec) {
    var craftsNeeded = Math.max(1, Math.ceil((targetCount - have) / Math.max(1, rec.resultCount || 1)));

    if (rec.kind === "crafting") {
      if (rec.needsTable) {
        var nearTable = findKnownCraftingTable(ctx, 24.0);
        if (!nearTable) {
          if (countMatching(ctx, "minecraft:crafting_table") > 0) {
            return { type: "place_table", key: "place_table" };
          }
          var tblStep = resolveAcquire(ctx, "minecraft:crafting_table", 1, depth + 1, nextVisited);
          if (tblStep && tblStep.type !== "satisfied") return tblStep;
        }
      }

      var ings = rec.ingredients || [];
      for (var i = 0; i < ings.length; i++) {
        var ing = ings[i];
        var reqTotal = (ing.count || 1) * craftsNeeded;
        var haveIng = countMatching(ctx, ing.choices || []);
        if (haveIng < reqTotal) {
          var chosen = chooseBestIngredientTarget(ctx, ing.choices || []);
          var depStep = resolveAcquire(ctx, chosen, reqTotal, depth + 1, nextVisited);
          if (depStep && depStep.type !== "satisfied") {
            return depStep;
          }
        }
      }

      return {
        type: "craft",
        recipeId: rec.recipeId,
        item: rec.result || norm,
        times: Math.min(16, craftsNeeded),
        needsTable: rec.needsTable,
        key: "craft:" + rec.recipeId
      };
    }

    var sIngs = rec.ingredients || [];
    var smeltInput = "";
    if (sIngs.length > 0) {
      var sReq = (sIngs[0].count || 1) * craftsNeeded;
      smeltInput = chooseBestIngredientTarget(ctx, sIngs[0].choices || []);
      if (countMatching(ctx, sIngs[0].choices || []) < sReq) {
        var rawStep = resolveAcquire(ctx, smeltInput, sReq, depth + 1, nextVisited);
        if (rawStep && rawStep.type !== "satisfied") return rawStep;
      }
    }
    var smeltGoal = { kind: "smelt", item: rec.result || norm, input: smeltInput, count: targetCount - have };
    var smeltSkill = findLearnedSkillFor(ctx, smeltGoal, "smelt:" + (rec.result || norm));
    if (smeltSkill) {
      return { type: "learned_skill", skill: smeltSkill, goal: smeltGoal, key: "skill:" + smeltSkill.id + ":smelt:" + (rec.result || norm) };
    }
    return {
      type: "missing_skill",
      capability: "smelt:" + (rec.result || norm),
      item: rec.result || norm,
      reason: "Have raw input (" + smeltInput + ") for " + (rec.result || norm) + ", but need a reusable smelting primitive in skills/ exporting provides=['smelt:*']."
    };
  }

  // 5. Fallback if item comes from a known mining target not currently exposed
  if (mineSpec) {
    var ugSkill = findLearnedSkillFor(ctx, { kind: "mine_underground", item: norm, block: mineSpec.filter, count: targetCount }, "mine_underground:" + norm);
    if (ugSkill) {
      return { type: "learned_skill", skill: ugSkill, goal: { kind: "mine_underground", item: norm, block: mineSpec.filter, count: targetCount }, key: "skill:" + ugSkill.id + ":mine_underground:" + norm };
    }
    return {
      type: "missing_skill",
      capability: "mine_underground:" + norm,
      item: norm,
      reason: "No exposed " + mineSpec.filter + " within 16m; need a compact reusable underground mining primitive in skills/ exporting provides=['mine_underground:*']."
    };
  }

  return {
    type: "missing_skill",
    capability: "acquire:" + norm,
    item: norm,
    reason: "No recipe or reusable primitive in skills/ knows how to acquire " + norm + "."
  };
}

function expandEquipTier(ctx, tierName) {
  var t = String(tierName || "stone").toLowerCase();
  var list;
  if (t === "wood" || t === "wooden") {
    list = ["minecraft:wooden_pickaxe", "minecraft:wooden_axe", "minecraft:wooden_sword"];
  } else if (t === "stone") {
    list = ["minecraft:stone_pickaxe", "minecraft:stone_axe", "minecraft:stone_sword"];
  } else if (t === "iron") {
    list = [
      "minecraft:iron_pickaxe", "minecraft:iron_sword", "minecraft:shield",
      "minecraft:iron_chestplate", "minecraft:iron_leggings", "minecraft:iron_helmet", "minecraft:iron_boots"
    ];
  } else if (t === "gold" || t === "golden") {
    list = [
      "minecraft:golden_pickaxe", "minecraft:golden_sword", "minecraft:shield",
      "minecraft:golden_chestplate", "minecraft:golden_leggings", "minecraft:golden_helmet", "minecraft:golden_boots"
    ];
  } else if (t === "diamond") {
    list = [
      "minecraft:diamond_pickaxe", "minecraft:diamond_sword", "minecraft:shield",
      "minecraft:diamond_chestplate", "minecraft:diamond_leggings", "minecraft:diamond_helmet", "minecraft:diamond_boots"
    ];
  } else if (t === "netherite") {
    list = [
      "minecraft:netherite_pickaxe", "minecraft:netherite_sword", "minecraft:shield",
      "minecraft:netherite_chestplate", "minecraft:netherite_leggings", "minecraft:netherite_helmet", "minecraft:netherite_boots"
    ];
  } else {
    list = ["minecraft:stone_pickaxe", "minecraft:stone_axe", "minecraft:stone_sword"];
  }
  for (var i = 0; i < list.length; i++) {
    if (countMatching(ctx, list[i]) < 1) {
      return { kind: "acquire", item: list[i], count: 1 };
    }
  }
  return null;
}

function findTablePlaceSpot(ctx) {
  var bx = Math.floor(ctx.self.x);
  var by = Math.floor(ctx.self.y);
  var bz = Math.floor(ctx.self.z);
  var offs = [[2, 0], [-2, 0], [0, 2], [0, -2], [1, 1], [-1, 1], [1, -1], [-1, -1]];
  for (var i = 0; i < offs.length; i++) {
    var tx = bx + offs[i][0];
    var tz = bz + offs[i][1];
    for (var dy = 0; dy >= -1; dy--) {
      var ty = by + dy;
      if (ctx.sensors.canBeReplaced(tx, ty, tz) && ctx.nav.isSolidSupport(tx, ty - 1, tz)) {
        return { x: tx, y: ty, z: tz };
      }
    }
  }
  return null;
}

function executeStep(ctx, step) {
  if (!step) return Status.FAILURE;
  if (step.type === "satisfied") return Status.SUCCESS;

  if (step.type === "missing_skill") {
    ctx.events.publishCognitive(
      "missing_skill",
      step.capability,
      "Missing reusable primitive (" + step.capability + "): " + step.reason,
      {
        capability: step.capability,
        missing_item: step.item || "",
        reason: step.reason,
        contract: "skills/<name>.js exporting provides=['" + step.capability + "'] and tick(ctx, goal)"
      },
      45
    );
    return Status.FAILURE;
  }

  if (step.type === "chop_tree") {
    return chopTree.tick(ctx, { radius: 48, deliverBatch: 0 });
  }

  if (step.type === "mine_ore") {
    return mineOre.tick(ctx, { block: step.block, radius: 16 });
  }

  if (step.type === "place_table") {
    var spot = findTablePlaceSpot(ctx);
    if (!spot) return Status.FAILURE;
    ctx.move.stop();
    var placed = ctx.motor.place.placeAt(ctx, spot.x, spot.y, spot.z, "crafting_table");
    if (placed) {
      ctx.events.logActivity("Placed crafting_table for goal planner");
      return Status.RUNNING;
    }
    return Status.FAILURE;
  }

  if (step.type === "craft") {
    if (step.needsTable) {
      var tbl = findKnownCraftingTable(ctx, 24.0);
      if (tbl && tbl.distance > 4.2) {
        var navSt = ctx.move.pathToStatus(tbl.x + 0.5, tbl.y, tbl.z + 0.5, false, 2.8);
        if (navSt === "STUCK") {
          ctx.motor.nav.resetStuck();
          return Status.FAILURE;
        }
        return Status.RUNNING;
      }
    }
    ctx.move.stop();
    var n = inv.craft(ctx, step.recipeId || step.item, step.times || 1);
    if (n > 0) {
      ctx.events.logActivity("Crafted " + n + "x " + step.item);
      return Status.RUNNING;
    }
    return Status.FAILURE;
  }

  if (step.type === "learned_skill" && step.skill) {
    return step.skill.tickFn(ctx, step.goal || {});
  }

  return Status.FAILURE;
}

function normalizeGoal(params) {
  if (!params) return null;
  if (params.goal && typeof params.goal === "object") return params.goal;
  if (typeof params.goal === "string" && params.goal) {
    return { kind: params.goal };
  }
  if (params.item) {
    return { kind: "acquire", item: params.item, count: params.count || 1 };
  }
  if (params.tier) {
    return { kind: "equip", tier: params.tier };
  }
  if (params.project) {
    return { kind: "project", module: params.project, params: params.projectParams || {} };
  }
  return null;
}

module.exports = {
  name: "cognition/goal_planner",
  tick: function(ctx, params) {
    tickNum++;
    var goal = normalizeGoal(params);
    if (!goal || !goal.kind || goal.kind === "idle" || goal.kind === "none") {
      return Status.FAILURE;
    }

    var curWm = null;
    var wmStartedAt = 0;
    try {
      curWm = ctx.state && typeof ctx.state.getWm === "function" ? ctx.state.getWm() : null;
      if (curWm && curWm.intention && curWm.intention.startedAtMs) {
        wmStartedAt = Number(curWm.intention.startedAtMs) || 0;
      }
    } catch (eReadWm) {}

    var sig = "";
    try { sig = JSON.stringify(goal); } catch (e) { sig = String(goal.kind); }
    var reissued = !!(curWm && curWm.intention && curWm.intention.status === "active"
        && wmStartedAt > 0 && wmStartedAt !== lastIntentStartedAtMs);
    if (sig !== lastGoalSig || reissued) {
      lastGoalSig = sig;
      lastIntentStartedAtMs = wmStartedAt;
      completedGoalSig = "";
      stickyStep = null;
      stickyUntilMs = 0;
      failCounts = {};
      failBlacklistUntil = {};
      consecutiveFailTicks = 0;
      emittedFailedGoalSig = "";
      ctx.events.logActivity("Universal goal -> " + sig);
    }
    if (completedGoalSig === sig || emittedFailedGoalSig === sig) {
      return Status.FAILURE;
    }
    try {
      if (curWm && curWm.intention && (curWm.intention.status === "completed" || curWm.intention.status === "failed")) {
        var wmGoal = normalizeGoal(curWm.intention.params || {});
        var wmSig = wmGoal ? JSON.stringify(wmGoal) : "";
        if (wmSig && wmSig === sig) {
          completedGoalSig = sig;
          return Status.FAILURE;
        }
      }
    } catch (eWm) {}

    var kind = String(goal.kind).toLowerCase();

    if (kind === "follow") {
      consecutiveFailTicks = 0;
      return followFriend.tick(ctx, { stopDist: goal.stopDist || 3.2, sprintDist: goal.sprintDist || 7.5 });
    }
    if (kind === "sleep") {
      var sres = String(sleepBed.tick(ctx, goal));
      if (sres === Status.SUCCESS) {
        consecutiveFailTicks = 0;
        completedGoalSig = sig;
        ctx.state.patchIntentionStatus("completed", "Completed sleep goal");
        ctx.events.publishCognitive("goal_completed", "done_sleep", "Goal completed: sleep", buildCompletionPayload(ctx, goal), 15);
        return Status.FAILURE;
      }
      if (sres === Status.RUNNING) {
        consecutiveFailTicks = 0;
      } else {
        recordGoalFailureTick(ctx, sig, goal, "sleep_failed");
      }
      return sres;
    }
    if (kind === "build_shelter") {
      var bres = String(buildShelter.tick(ctx, { minPlanks: goal.minPlanks || 16 }));
      if (bres === Status.RUNNING || bres === Status.SUCCESS) {
        consecutiveFailTicks = 0;
      } else {
        recordGoalFailureTick(ctx, sig, goal, "build_shelter_failed");
      }
      return bres;
    }
    if (kind === "project" || kind === "skill") {
      if (!goal.module) {
        recordGoalFailureTick(ctx, sig, goal, "missing_module");
        return Status.FAILURE;
      }
      try {
        var targetMod = require(String(goal.module));
        var fn = (typeof targetMod === "function") ? targetMod : targetMod.tick;
        if (typeof fn !== "function") {
          recordGoalFailureTick(ctx, sig, goal, "invalid_module_tick:" + goal.module);
          return Status.FAILURE;
        }
        var pres = String(fn(ctx, goal.params || {}));
        if (pres === Status.SUCCESS) {
          consecutiveFailTicks = 0;
          completedGoalSig = sig;
          ctx.state.patchIntentionStatus("completed", "Completed " + goal.module);
          ctx.events.publishCognitive("goal_completed", "done_" + goal.module, "Goal completed: " + goal.module, buildCompletionPayload(ctx, goal), 15);
          return Status.FAILURE;
        }
        if (pres === Status.RUNNING) {
          consecutiveFailTicks = 0;
        } else {
          recordGoalFailureTick(ctx, sig, goal, "module_failure:" + goal.module);
        }
        return pres;
      } catch (pe) {
        ctx.events.publishCognitive("script_error", "goal_mod_" + goal.module, "Goal module failed: " + pe, { module: goal.module, error: String(pe) }, 20);
        recordGoalFailureTick(ctx, sig, goal, "script_error:" + pe);
        return Status.FAILURE;
      }
    }

    var activeAcquire = null;
    if (kind === "equip") {
      activeAcquire = expandEquipTier(ctx, goal.tier || "stone");
      if (!activeAcquire) {
        consecutiveFailTicks = 0;
        completedGoalSig = sig;
        ctx.state.patchIntentionStatus("completed", "Equipped tier: " + (goal.tier || "stone"));
        ctx.events.publishCognitive("goal_completed", "equip_" + (goal.tier || "stone"), "Goal completed: equipped " + (goal.tier || "stone") + " gear!", buildCompletionPayload(ctx, goal), 15);
        return Status.FAILURE;
      }
    } else if (kind === "acquire" || kind === "gather" || kind === "craft") {
      activeAcquire = { kind: "acquire", item: goal.item, count: goal.count || 1 };
    } else {
      var customSkill = findLearnedSkillFor(ctx, goal, kind + ":" + (goal.item || "*"));
      if (customSkill) {
        var cres = String(customSkill.tickFn(ctx, goal));
        if (cres === Status.SUCCESS) {
          consecutiveFailTicks = 0;
          completedGoalSig = sig;
          ctx.state.patchIntentionStatus("completed", "Completed custom goal: " + kind);
          ctx.events.publishCognitive("goal_completed", "custom_" + kind, "Goal completed: " + kind, buildCompletionPayload(ctx, goal), 15);
          return Status.FAILURE;
        }
        if (cres === Status.RUNNING) {
          consecutiveFailTicks = 0;
        } else {
          recordGoalFailureTick(ctx, sig, goal, "custom_skill_failure:" + kind);
        }
        return cres;
      }
      ctx.events.publishCognitive("missing_skill", "goal:" + kind, "No primitive handles goal kind '" + kind + "' yet.", { capability: "goal:" + kind, goal: goal }, 45);
      recordGoalFailureTick(ctx, sig, goal, "missing_skill:" + kind);
      return Status.FAILURE;
    }

    var now = Date.now();
    var step = null;
    if (stickyStep && now < stickyUntilMs && stickyStep.type !== "craft" && stickyStep.type !== "place_table") {
      var stillNeedsTop = countMatching(ctx, normItemId(activeAcquire.item)) < (activeAcquire.count || 1);
      var stillNeedsSub = !(stickyStep.goal && stickyStep.goal.item)
          || (countMatching(ctx, normItemId(stickyStep.goal.item)) < (stickyStep.goal.count || 1));
      if (stillNeedsTop && stillNeedsSub && !isBlacklisted(stickyStep.key)) {
        step = stickyStep;
      }
    }

    if (!step) {
      step = resolveAcquire(ctx, activeAcquire.item, activeAcquire.count || 1, 0, {});
    }

    if (!step) {
      recordGoalFailureTick(ctx, sig, goal, "resolve_acquire_null:" + activeAcquire.item);
      return Status.FAILURE;
    }
    if (step.type === "satisfied") {
      consecutiveFailTicks = 0;
      if (kind === "equip") {
        stickyStep = null;
        return Status.RUNNING;
      }
      completedGoalSig = sig;
      var doneText = "Goal completed: " + (activeAcquire.count || 1) + "x " + activeAcquire.item;
      ctx.state.patchIntentionStatus("completed", doneText);
      ctx.events.publishCognitive("goal_completed", "done_" + activeAcquire.item, doneText, buildCompletionPayload(ctx, goal), 15);
      return Status.FAILURE;
    }

    var execRes = String(executeStep(ctx, step));
    if (execRes === Status.RUNNING) {
      consecutiveFailTicks = 0;
      if (step.key) clearStepFailure(step.key);
      if (step.type !== "craft" && step.type !== "place_table") {
        stickyStep = step;
        stickyUntilMs = now + STICKY_MS;
      } else {
        stickyStep = null;
      }
      return Status.RUNNING;
    }
    if (execRes === Status.SUCCESS) {
      consecutiveFailTicks = 0;
      if (step.key) clearStepFailure(step.key);
      stickyStep = null;
      return Status.RUNNING;
    }

    stickyStep = null;
    stickyUntilMs = 0;
    if (step.key) recordStepFailure(step.key);
    recordGoalFailureTick(ctx, sig, goal, "step_failed:" + (step.type || "step") + ":" + (step.key || activeAcquire.item));
    return Status.FAILURE;
  }
};
