// @skill: Modular 1Hz cognition pipeline — runs vanilla modules, installed addon/scratchpad cognition hooks, spatial recall, and alternating vision scanners.
var visionPhase = 0;

function runAddonHooks(ctx, wm, params) {
  var list = [];
  var seen = {};
  var packHooks = (ctx && typeof ctx.listCognitionHooks === "function") ? ctx.listCognitionHooks() : null;
  var i, h;
  if (packHooks && packHooks.length) {
    for (i = 0; i < packHooks.length; i++) {
      h = String(packHooks[i] || "");
      if (h && !seen[h]) {
        seen[h] = true;
        list.push(h);
      }
    }
  }
  var scratchHooks = (wm && wm.scratchpad && wm.scratchpad.cognition_hooks) ? wm.scratchpad.cognition_hooks : null;
  if (scratchHooks && scratchHooks.length) {
    for (i = 0; i < scratchHooks.length; i++) {
      h = String(scratchHooks[i] || "");
      if (h && !seen[h]) {
        seen[h] = true;
        list.push(h);
      }
    }
  }
  for (i = 0; i < list.length; i++) {
    var hName = list[i];
    try {
      var hMod = require(hName);
      if (typeof hMod === "function") hMod(ctx, params || {});
      else if (hMod && typeof hMod.tick === "function") hMod.tick(ctx, params || {});
    } catch (eHook) {
      if (ctx.events && typeof ctx.events.notifyOnce === "function") {
        ctx.events.notifyOnce("cog_hook_err_" + hName, "Cognition hook error in " + hName + ": " + eHook, 15);
      }
    }
  }
}

module.exports = {
  tick: function(ctx, params) {
    require("cognition/drives").tick(ctx);
    require("cognition/action_awareness").tick(ctx);
    require("cognition/social_awareness").tick(ctx);
    require("cognition/autonomy").tick(ctx);

    var wm = ctx.state.getWm();
    runAddonHooks(ctx, wm, params);

    var hints = String(ctx.self.biome || "") + " " + (wm && wm.intention && wm.intention.goal ? wm.intention.goal : "");
    var newlyEntered = ctx.state.triggerSpatialRecall(hints);
    if (newlyEntered && newlyEntered.length > 0) {
      var place = newlyEntered[0];
      var label = place.name || place.text || "remembered_place";
      ctx.events.publishCognitive("ltm_place_entered", label, "Entered remembered location: " + label, place, 120);
    }

    var step = visionPhase % 2;
    visionPhase++;
    if (step === 0) {
      try {
        require("cognition/world_mapper").tick(ctx);
      } catch (eMap) {
        // Never let optional spatial indexer break core cognition
      }
    } else {
      try {
        require("cognition/peripheral_vision").tick(ctx);
      } catch (eVis) {
        // Never let optional passive vision detector break core cognition
      }
    }
    return "SUCCESS";
  }
};
