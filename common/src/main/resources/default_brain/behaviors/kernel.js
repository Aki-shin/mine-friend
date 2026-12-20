// @skill: Zero-hardcode Tabula Rasa 20Hz execution kernel — runs default or agent-registered reflexes, drains ctx.queue with active-tick timeouts, or runs one-shot params.module (auto-clears on SUCCESS/FAILURE unless moduleParams.repeat===true; returning "IDLE" marks passive standby) / params.fallback.
// @params: { reflexes?: string[], disableBodyReflexes?: boolean, module?: string, moduleParams?: object, fallback?: string, fallbackParams?: object }
var failCounts = {};
var taskActiveTicks = {};
var missingDefaultReflex = false;
var activeDirectKey = "";
var directActiveTicks = 0;

function runNode(modObj, ctx, nodeParams) {
  if (typeof modObj === "function") return String(modObj(ctx, nodeParams));
  if (modObj && typeof modObj.tick === "function") return String(modObj.tick(ctx, nodeParams));
  return "FAILURE";
}

function reportScriptError(ctx, key, modName, err) {
  if (!ctx || !ctx.events) return;
  var line = (err && typeof err.lineNumber === "number" && err.lineNumber > 0) ? err.lineNumber : 0;
  var file = (err && err.fileName) ? String(err.fileName) : modName;
  var msg = (err && err.message) ? String(err.message) : String(err);
  var loc = line > 0 ? (modName + ":" + line) : modName;
  if (typeof ctx.events.publishCognitive === "function") {
    ctx.events.publishCognitive("script_error", key, loc + " -> " + msg, {
      module: modName,
      file: file,
      line: line,
      error: msg
    }, 15);
  } else if (typeof ctx.events.notifyOnce === "function") {
    ctx.events.notifyOnce(key, loc + " -> " + msg, 15);
  }
}

module.exports = {
  tick: function(ctx, params) {
    var cfg = params || {};
    var i;
    var curTask = ctx.queue ? ctx.queue.peek() : null;
    var suppressTaskReflexes = !!(curTask && curTask.params && curTask.params.suppressReflexes);

    if (!suppressTaskReflexes) {
      if (cfg.reflexes && cfg.reflexes.length) {
        for (i = 0; i < cfg.reflexes.length; i++) {
          var rSpec = cfg.reflexes[i];
          var rName = "";
          var rParams = cfg;
          if (typeof rSpec === "string") {
            rName = rSpec;
          } else if (rSpec && typeof rSpec === "object" && rSpec.module) {
            rName = String(rSpec.module);
            rParams = rSpec.params || cfg;
          }
          if (!rName) continue;
          try {
            if (typeof __recordRunningReflex === "function") __recordRunningReflex(rName);
            var rMod = require(rName);
            var rRes = runNode(rMod, ctx, rParams);
            if (rRes === "RUNNING") {
              if (typeof __recordActiveBranch === "function") __recordActiveBranch(rName);
              return "RUNNING";
            }
          } catch (e) {
            if (typeof __recordSkillOutcome === "function") __recordSkillOutcome(rName, "code", String(e), 0);
            reportScriptError(ctx, "kernel_reflex_err_" + rName, rName, e);
          } finally {
            if (typeof __recordRunningReflex === "function") __recordRunningReflex(null);
          }
        }
      } else if (cfg.reflexes === undefined && cfg.disableBodyReflexes !== true && !missingDefaultReflex) {
        try {
          if (typeof __recordRunningReflex === "function") __recordRunningReflex("behaviors/body_reflexes");
          var defMod = require("behaviors/body_reflexes");
          var defRes = runNode(defMod, ctx, cfg);
          if (defRes === "RUNNING") {
            if (typeof __recordActiveBranch === "function") __recordActiveBranch("behaviors/body_reflexes");
            return "RUNNING";
          }
        } catch (defErr) {
          var errStr = String(defErr);
          if (errStr.indexOf("not found") >= 0 || errStr.indexOf("Failed reading") >= 0) {
            missingDefaultReflex = true;
          } else {
            reportScriptError(ctx, "kernel_reflex_err_body_reflexes", "behaviors/body_reflexes", defErr);
          }
        } finally {
          if (typeof __recordRunningReflex === "function") __recordRunningReflex(null);
        }
      }
    }

    var task = ctx.queue ? ctx.queue.peek() : null;
    if (task && task.module) {
      activeDirectKey = "";
      directActiveTicks = 0;
      var modPath = String(task.module);
      var label = task.label ? String(task.label) : modPath;
      if (typeof __recordActiveBranch === "function") __recordActiveBranch(label);

      var tTicks = (taskActiveTicks[task.id] || 0) + 1;
      taskActiveTicks[task.id] = tTicks;
      var tTimeoutSec = (task.params && Number(task.params.timeoutSec) > 0) ? Number(task.params.timeoutSec) : 0;
      if (tTimeoutSec > 0 && tTicks >= Math.round(tTimeoutSec * 20)) {
        if (typeof ctx.events.publishCognitive === "function") {
          ctx.events.publishCognitive("task_stalled", "task_timeout_" + task.id,
            "Task '" + label + "' exceeded active timeout (" + tTimeoutSec + "s)",
            { task_id: task.id, module: modPath, timeout_sec: tTimeoutSec, active_ticks: tTicks }, 15);
        }
        if (!task.params || task.params.failOnTimeout !== false) {
          delete taskActiveTicks[task.id];
          failCounts[task.id] = 0;
          ctx.queue.failCurrent("Timed out after " + tTimeoutSec + "s");
          return (ctx.queue.size() > 0) ? "RUNNING" : "FAILURE";
        }
      }

      var res = "FAILURE";
      try {
        var tMod = require(modPath);
        res = runNode(tMod, ctx, task.params || {});
      } catch (taskErr) {
        try {
          if (ctx.raw && typeof ctx.raw.clearControls === "function") ctx.raw.clearControls();
        } catch (ignoreClear) {}
        reportScriptError(ctx, "kernel_task_err_" + modPath, modPath, taskErr);
        delete taskActiveTicks[task.id];
        failCounts[task.id] = 0;
        ctx.queue.failCurrent("Exception in " + modPath + ": " + taskErr);
        return (ctx.queue.size() > 0) ? "RUNNING" : "FAILURE";
      }
      if (res === "SUCCESS") {
        delete taskActiveTicks[task.id];
        failCounts[task.id] = 0;
        var outcome = ctx.events.consumeOutcome(5000);
        ctx.queue.completeCurrent(outcome);
        return (ctx.queue.size() > 0) ? "RUNNING" : "SUCCESS";
      }
      if (res === "FAILURE") {
        var prev = failCounts[task.id] || 0;
        var next = prev + 1;
        failCounts[task.id] = next;
        var failFast = !!(task.params && task.params.failFast);
        if (failFast || next >= 3) {
          delete taskActiveTicks[task.id];
          failCounts[task.id] = 0;
          ctx.queue.failCurrent("Module returned FAILURE: " + modPath);
          return (ctx.queue.size() > 0) ? "RUNNING" : "FAILURE";
        }
        return "RUNNING";
      }
      return "RUNNING";
    }

    if (cfg.module) {
      var directMod = String(cfg.module);
      var modParams = cfg.moduleParams || cfg;
      var goalKey = directMod + "|" + String(cfg.goal || "");
      if (goalKey !== activeDirectKey) {
        activeDirectKey = goalKey;
        directActiveTicks = 0;
      }
      directActiveTicks++;
      var mTimeoutSec = (modParams && Number(modParams.timeoutSec) > 0) ? Number(modParams.timeoutSec) : 0;
      if (mTimeoutSec > 0 && directActiveTicks >= Math.round(mTimeoutSec * 20)) {
        if (typeof ctx.events.publishCognitive === "function") {
          ctx.events.publishCognitive("task_stalled", "mod_timeout_" + directMod,
            "Module '" + directMod + "' exceeded active timeout (" + mTimeoutSec + "s)",
            { module: directMod, timeout_sec: mTimeoutSec, active_ticks: directActiveTicks }, 15);
        }
        if (!modParams || modParams.failOnTimeout !== false) {
          var timeoutTicks = directActiveTicks;
          directActiveTicks = 0;
          activeDirectKey = "";
          try {
            if (ctx.raw && typeof ctx.raw.clearControls === "function") ctx.raw.clearControls();
          } catch (ignoreTimeoutClear) {}
          if (typeof __clearDirectModule === "function") __clearDirectModule(directMod, "timeout", "Timed out after " + mTimeoutSec + "s", Math.round(timeoutTicks * 50));
          return "FAILURE";
        }
      }
      if (typeof __recordActiveBranch === "function") __recordActiveBranch(directMod);
      try {
        var directRes = runNode(require(directMod), ctx, modParams);
        if (directRes === "IDLE") {
          if (typeof __recordActiveBranch === "function") __recordActiveBranch(directMod, true);
          return "RUNNING";
        }
        if (directRes === "SUCCESS" || directRes === "FAILURE") {
          var doneTicks = directActiveTicks;
          directActiveTicks = 0;
          activeDirectKey = "";
          if (!(modParams && modParams.repeat === true)) {
            try {
              if (ctx.raw && typeof ctx.raw.clearControls === "function") ctx.raw.clearControls();
            } catch (ignoreDoneClear) {}
            if (typeof __clearDirectModule === "function") __clearDirectModule(directMod, directRes === "SUCCESS" ? "ok" : "env", directRes === "FAILURE" ? "returned FAILURE" : "", Math.round(doneTicks * 50));
          } else if (typeof __recordSkillOutcome === "function") {
            __recordSkillOutcome(directMod, directRes === "SUCCESS" ? "ok" : "env", directRes === "FAILURE" ? "returned FAILURE" : "", Math.round(doneTicks * 50));
          }
        }
        return directRes;
      } catch (modErr) {
        try {
          if (ctx.raw && typeof ctx.raw.clearControls === "function") ctx.raw.clearControls();
        } catch (ignoreModClear) {}
        directActiveTicks = 0;
        activeDirectKey = "";
        reportScriptError(ctx, "kernel_mod_err_" + directMod, directMod, modErr);
        if (!(modParams && modParams.repeat === true)) {
          if (typeof __clearDirectModule === "function") __clearDirectModule(directMod, "code", String(modErr), 0);
        } else if (typeof __recordSkillOutcome === "function") {
          __recordSkillOutcome(directMod, "code", String(modErr), 0);
        }
        return "FAILURE";
      }
    }
    activeDirectKey = "";
    directActiveTicks = 0;
    if (cfg.fallback) {
      var fbMod = String(cfg.fallback);
      try {
        var fbLoaded = require(fbMod);
        if (typeof __recordActiveBranch === "function") __recordActiveBranch(fbMod, true);
        return runNode(fbLoaded, ctx, cfg.fallbackParams || {});
      } catch (fbErr) {
        try {
          if (ctx.raw && typeof ctx.raw.clearControls === "function") ctx.raw.clearControls();
        } catch (ignoreFbClear) {}
        if (typeof __recordActiveBranch === "function") __recordActiveBranch("kernel/idle", true);
        if (typeof __recordSkillOutcome === "function") __recordSkillOutcome(fbMod, "code", String(fbErr), 0);
        reportScriptError(ctx, "kernel_fb_err_" + fbMod, fbMod, fbErr);
        return "RUNNING";
      }
    }

    ctx.raw.clearControls();
    if (typeof __recordActiveBranch === "function") __recordActiveBranch("kernel/idle", true);
    return "RUNNING";
  }
};
