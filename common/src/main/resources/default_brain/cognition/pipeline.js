// @skill: Minimal 1Hz Tabula Rasa cognition dispatcher — runs installed pack cognition hooks + wm.scratchpad.cognition_hooks and spatial LTM recall.
var lastRecallMs = 0;

function collectHooks(ctx, wm) {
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
  return list;
}

module.exports = {
  tick: function(ctx, params) {
    var wm = ctx.state.getWm();
    var hooks = collectHooks(ctx, wm);
    for (var i = 0; i < hooks.length; i++) {
      var hName = hooks[i];
      try {
        var hMod = require(hName);
        if (typeof hMod === "function") hMod(ctx, params || {});
        else if (hMod && typeof hMod.tick === "function") hMod.tick(ctx, params || {});
      } catch (e) {
        ctx.events.notifyOnce("cog_hook_err_" + hName, "Cognition hook error in " + hName + ": " + e, 15);
      }
    }
    var now = Date.now();
    if (now - lastRecallMs >= 5000) {
      lastRecallMs = now;
      ctx.state.triggerSpatialRecall("");
    }
    return "SUCCESS";
  }
};
