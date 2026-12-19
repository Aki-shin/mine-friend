// @skill: Passive line-of-sight peripheral vision — detects visible valuable ores/blocks, hazards, entities, and nearby sounds without wall-hack X-ray, logging [vision] telemetry and publishing throttled peripheral_sight alerts.
var CONFIG = {
  scanRadius: 14,
  scanVert: 6,
  maxBlocks: 40,
  entityRadius: 18,
  maxEntities: 16,
  soundMaxAgeMs: 4000,
  soundMaxDist: 14,
  activityIntervalMs: 6000,
  seenTtlMs: 45000,
  pruneIntervalMs: 30000,
  goalEntityTtlMs: 35000,
  alertCooldownSec: 45,
  goalAlertCooldownSec: 35,
  lavaAlertMaxDist: 8,
  hostileAlertMaxDist: 14,
  creeperAlertMaxDist: 16,
  blockFilterCsv: "_ore,lava,spawner,chest,barrel,furnace,smoker,blast_furnace,crafting_table,anvil,enchanting_table,brewing_stand,_bed,fence_gate,_door,obsidian,ancient_debris,budding_amethyst"
};

var lastActivityMs = 0;
var lastActivityLine = "";
var lastPruneMs = 0;
var seenUrgent = {};
var seenCount = 0;

function shortName(rawId) {
  var s = String(rawId || "");
  var colon = s.indexOf(":");
  return colon >= 0 ? s.substring(colon + 1) : s;
}

function extractGoalTokens(ctx) {
  var tokens = [];
  if (!ctx) return tokens;
  var wm = (ctx.state && typeof ctx.state.getWm === "function") ? ctx.state.getWm() : ctx.wm;
  if (!wm || !wm.intention) return tokens;
  var paramsText = "";
  if (wm.intention.params) {
    try { paramsText = JSON.stringify(wm.intention.params); } catch (eP) {}
  }
  var raw = String(wm.intention.goal || "") + " " + String(wm.intention.target || "") + " " + paramsText;
  var lower = raw.toLowerCase();
  var parts = lower.split(/[\s.,!?;:()\[\]{}"'`\/\\|<>=+\-]+/);
  for (var i = 0; i < parts.length; i++) {
    var tok = parts[i];
    if (tok && tok.length >= 3) {
      tokens.push(tok);
    }
  }
  return tokens;
}

function matchesTokens(name, tokens) {
  if (!name || !tokens || tokens.length === 0) return false;
  var lower = name.toLowerCase();
  for (var i = 0; i < tokens.length; i++) {
    if (lower.indexOf(tokens[i]) >= 0) return true;
  }
  return false;
}

function isValuableOrDangerBlock(name) {
  if (name === "coal_ore" || name === "deepslate_coal_ore"
      || name === "copper_ore" || name === "deepslate_copper_ore") {
    return false;
  }
  return name.indexOf("_ore") >= 0
    || name.indexOf("ancient_debris") >= 0
    || name.indexOf("spawner") >= 0
    || name.indexOf("budding_amethyst") >= 0;
}

function isLavaBlock(name) {
  return name === "lava" || name.indexOf("flowing_lava") >= 0;
}

function isOpenProtectedGate(ctx, b, name) {
  if (name.indexOf("fence_gate") < 0 && name.indexOf("_door") < 0) return false;
  if (!ctx.map || typeof ctx.map.isProtected !== "function" || !ctx.map.isProtected(b.x, b.y, b.z)) {
    return false;
  }
  if (typeof ctx.sensors.getBlockStatePropsJson !== "function") return false;
  try {
    var raw = ctx.sensors.getBlockStatePropsJson(b.x, b.y, b.z);
    if (!raw || raw === "{}") return false;
    var props = JSON.parse(raw);
    return props && (props.open === "true" || props.open === true);
  } catch (e) {
    return false;
  }
}

function pruneSeen(now) {
  if (seenCount <= 128 && (now - lastPruneMs < CONFIG.pruneIntervalMs)) return;
  lastPruneMs = now;
  var next = {};
  var count = 0;
  for (var k in seenUrgent) {
    if (!Object.prototype.hasOwnProperty.call(seenUrgent, k)) continue;
    if (now - seenUrgent[k] <= CONFIG.seenTtlMs) {
      next[k] = seenUrgent[k];
      count++;
    }
  }
  seenUrgent = next;
  seenCount = count;
}

function markSeen(key, now) {
  if (!Object.prototype.hasOwnProperty.call(seenUrgent, key)) {
    seenCount++;
  }
  seenUrgent[key] = now;
  pruneSeen(now);
}

module.exports = {
  tick: function(ctx) {
    if (!ctx || !ctx.self || !ctx.sensors || !ctx.events) return "SUCCESS";
    var now = Date.now();
    pruneSeen(now);
    var tokens = extractGoalTokens(ctx);

    var blocks = [];
    if (typeof ctx.sensors.scanVisibleBlocks === "function") {
      blocks = ctx.sensors.scanVisibleBlocks(
        CONFIG.blockFilterCsv,
        CONFIG.scanRadius,
        CONFIG.scanVert,
        CONFIG.maxBlocks,
        0
      ) || [];
    }

    var clusterMap = {};
    var clusters = [];
    for (var bi = 0; bi < blocks.length; bi++) {
      var b = blocks[bi];
      if (!b || !b.id) continue;
      var bName = shortName(b.id);
      var gateOpen = isOpenProtectedGate(ctx, b, bName);
      if ((bName.indexOf("fence_gate") >= 0 || bName.indexOf("_door") >= 0) && !gateOpen) {
        continue;
      }
      var cx = Math.floor(b.x / 6);
      var cy = Math.floor(b.y / 4);
      var cz = Math.floor(b.z / 6);
      var cKey = "blk:" + bName + "@" + cx + "," + cy + "," + cz;
      var dist = typeof b.distance === "number"
        ? Math.round(b.distance * 10) / 10
        : Math.round(Math.sqrt(
            (b.x - ctx.self.x) * (b.x - ctx.self.x)
            + (b.y - ctx.self.y) * (b.y - ctx.self.y)
            + (b.z - ctx.self.z) * (b.z - ctx.self.z)
          ) * 10) / 10;

      var cl = clusterMap[cKey];
      if (!cl) {
        cl = {
          key: cKey,
          name: bName,
          count: 1,
          x: b.x,
          y: b.y,
          z: b.z,
          dist: dist,
          gateOpen: gateOpen,
          goalMatch: matchesTokens(bName, tokens)
        };
        clusterMap[cKey] = cl;
        clusters.push(cl);
      } else {
        cl.count++;
        if (gateOpen) cl.gateOpen = true;
        if (dist < cl.dist) {
          cl.dist = dist;
          cl.x = b.x;
          cl.y = b.y;
          cl.z = b.z;
        }
      }
    }

    clusters.sort(function(a, b) { return a.dist - b.dist; });

    var ents = [];
    if (typeof ctx.sensors.scanEntities === "function") {
      ents = ctx.sensors.scanEntities("", CONFIG.entityRadius, true, CONFIG.maxEntities) || [];
    }

    var entSummary = {};
    var entList = [];
    var urgentEnt = null;
    for (var ei = 0; ei < ents.length; ei++) {
      var ent = ents[ei];
      if (!ent) continue;
      var eType = shortName(ent.type || ent.id || ent.itemId || "");
      if (!eType) continue;
      var ed = typeof ent.distance === "number"
        ? ent.distance
        : Math.sqrt(
            (ent.x - ctx.self.x) * (ent.x - ctx.self.x)
            + (ent.y - ctx.self.y) * (ent.y - ctx.self.y)
            + (ent.z - ctx.self.z) * (ent.z - ctx.self.z)
          );
      var edRound = Math.round(ed * 10) / 10;
      var isHostile = !!(ent.isHostile || ent.isMonster || ent.isAggressive);

      if (!entSummary[eType]) {
        var rec = { type: eType, count: 1, minDist: edRound };
        entSummary[eType] = rec;
        entList.push(rec);
      } else {
        entSummary[eType].count++;
        if (edRound < entSummary[eType].minDist) {
          entSummary[eType].minDist = edRound;
        }
      }

      var isGoalEnt = matchesTokens(eType, tokens) || matchesTokens(String(ent.itemId || ""), tokens);
      if (isGoalEnt) {
        var eKey = "ent_goal:" + eType;
        var eTtl = CONFIG.goalEntityTtlMs;
        if (!seenUrgent[eKey] || (now - seenUrgent[eKey] > eTtl)) {
          if (!urgentEnt || edRound < urgentEnt.dist) {
            urgentEnt = {
              key: eKey,
              type: eType,
              dist: edRound,
              x: Math.round(ent.x),
              y: Math.round(ent.y),
              z: Math.round(ent.z),
              danger: false,
              goalMatch: true,
              cooldownSec: CONFIG.goalAlertCooldownSec
            };
          }
        }
      }
    }

    var urgentBlock = null;
    for (var ci = 0; ci < clusters.length; ci++) {
      var cand = clusters[ci];
      var urgent = cand.gateOpen
        || cand.goalMatch
        || (isLavaBlock(cand.name) && cand.dist <= CONFIG.lavaAlertMaxDist)
        || isValuableOrDangerBlock(cand.name);
      if (!urgent) continue;
      if (!seenUrgent[cand.key] || (now - seenUrgent[cand.key] > CONFIG.seenTtlMs)) {
        urgentBlock = cand;
        break;
      }
    }

    var blockParts = [];
    for (var bp = 0; bp < Math.min(5, clusters.length); bp++) {
      var bc = clusters[bp];
      blockParts.push(bc.name + (bc.count > 1 ? ("x" + bc.count) : "") + "(" + bc.dist + "m)");
    }
    entList.sort(function(a, b) { return a.minDist - b.minDist; });
    var entParts = [];
    for (var ep = 0; ep < Math.min(4, entList.length); ep++) {
      var er = entList[ep];
      entParts.push(er.type + (er.count > 1 ? ("x" + er.count) : "") + "(" + er.minDist + "m)");
    }

    var soundParts = [];
    if (typeof ctx.sensors.getRecentSounds === "function") {
      var sounds = ctx.sensors.getRecentSounds(CONFIG.soundMaxAgeMs, CONFIG.soundMaxDist) || [];
      for (var si = 0; si < sounds.length && soundParts.length < 2; si++) {
        var snd = sounds[si];
        var rawSndId = snd ? (snd.soundId || snd.id) : "";
        if (!rawSndId) continue;
        var sName = shortName(rawSndId);
        if (sName.indexOf(".step") >= 0 || sName.indexOf("ambient.") === 0) continue;
        var sDist = typeof snd.distance === "number" ? (Math.round(snd.distance * 10) / 10) : "?";
        soundParts.push(sName + "(" + sDist + "m)");
      }
    }

    if (blockParts.length > 0 || entParts.length > 0 || soundParts.length > 0) {
      var line = "[vision] "
        + (blockParts.length ? ("blocks: " + blockParts.join(", ")) : "blocks: -")
        + " | "
        + (entParts.length ? ("entities: " + entParts.join(", ")) : "entities: -")
        + (soundParts.length ? (" | sounds: " + soundParts.join(", ")) : "");
      if (line !== lastActivityLine && (now - lastActivityMs >= CONFIG.activityIntervalMs)) {
        if (typeof ctx.events.logPassiveActivity === "function") {
          ctx.events.logPassiveActivity(line);
        } else {
          ctx.events.logActivity(line);
        }
        lastActivityLine = line;
        lastActivityMs = now;
      }
    }

    if (urgentBlock) {
      markSeen(urgentBlock.key, now);
      var bMsg = urgentBlock.gateOpen
        ? ("Open gate in protected zone @(" + urgentBlock.x + "," + urgentBlock.y + "," + urgentBlock.z + ")")
        : ("Visible " + urgentBlock.name + " x" + urgentBlock.count + " @(" + urgentBlock.x + "," + urgentBlock.y + "," + urgentBlock.z + ", " + urgentBlock.dist + "m)");
      ctx.events.publishCognitive(
        "peripheral_sight",
        "sight_" + urgentBlock.key,
        bMsg,
        {
          kind: urgentBlock.gateOpen ? "open_gate" : "block_cluster",
          block: urgentBlock.name,
          count: urgentBlock.count,
          pos: { x: urgentBlock.x, y: urgentBlock.y, z: urgentBlock.z },
          dist: urgentBlock.dist,
          goal_match: urgentBlock.goalMatch
        },
        CONFIG.alertCooldownSec
      );
    } else if (urgentEnt) {
      markSeen(urgentEnt.key, now);
      ctx.events.publishCognitive(
        "peripheral_sight",
        "sight_" + urgentEnt.key,
        "Goal match in sight: " + urgentEnt.type + " (" + urgentEnt.dist + "m @ " + urgentEnt.x + "," + urgentEnt.y + "," + urgentEnt.z + ")",
        {
          kind: "entity",
          entity: urgentEnt.type,
          pos: { x: urgentEnt.x, y: urgentEnt.y, z: urgentEnt.z },
          dist: urgentEnt.dist,
          danger: false,
          goal_match: urgentEnt.goalMatch
        },
        urgentEnt.cooldownSec
      );
    }

    return "SUCCESS";
  }
};
