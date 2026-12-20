// @skill: Zero-hardcode Tabula Rasa 20Hz execution kernel — runs default or agent-registered reflexes, executes queued or direct legacy tick(ctx, params, state) and ES6 coroutine function*(ctx, params, state) tasks with suspend-on-front, bounded finally cancellation via gen.throw(CANCEL_SENTINEL), per-task state isolation, and active-tick timeouts.
// @params: { reflexes?: string[], disableBodyReflexes?: boolean, module?: string, moduleParams?: object, fallback?: string, fallbackParams?: object, cancelBudgetTicks?: number }
var coro = require("core/coro");
var CANCEL_SENTINEL = coro.CANCEL_SENTINEL;

var failCounts = {};
var taskSlots = {};
var activeTaskId = "";
var cancellingSlot = null;
var directSlot = null;
var missingDefaultReflex = false;
var lastResetEpoch = 0;
var lastCancelAbortEpoch = 0;

function clearControlsSafe(ctx) {
  try {
    if (ctx && ctx.raw && typeof ctx.raw.clearControls === "function") {
      ctx.raw.clearControls();
    }
  } catch (ignoreClear) {}
}

function clampInt(val, lo, hi, def) {
  var n = Number(val);
  if (!isFinite(n)) return def;
  n = Math.floor(n);
  if (n < lo) return lo;
  if (n > hi) return hi;
  return n;
}

function isGeneratorObj(obj) {
  return !!(obj && typeof obj === "object" && typeof obj.next === "function" && typeof obj.throw === "function");
}

function runLegacyNode(modObj, ctx, nodeParams, stateObj) {
  if (typeof modObj === "function") return String(modObj(ctx, nodeParams, stateObj));
  if (modObj && typeof modObj.tick === "function") return String(modObj.tick(ctx, nodeParams, stateObj));
  return "FAILURE";
}

function invokeEntry(modObj, ctx, nodeParams, stateObj) {
  if (typeof modObj === "function") return modObj(ctx, nodeParams, stateObj);
  if (modObj && typeof modObj.run === "function") return modObj.run(ctx, nodeParams, stateObj);
  if (modObj && typeof modObj.tick === "function") return modObj.tick(ctx, nodeParams, stateObj);
  return "FAILURE";
}

function invokeLegacyOnCancel(modObj, ctx, nodeParams, stateObj) {
  if (!modObj || typeof modObj.onCancel !== "function") return;
  try {
    modObj.onCancel(ctx, nodeParams || {}, stateObj || {});
  } catch (ignoreCancelErr) {
    reportScriptError(ctx, "kernel_oncancel_err", "onCancel", ignoreCancelErr);
  }
}

function modRevision(modPath) {
  return (typeof __getModuleRevision === "function") ? Number(__getModuleRevision(modPath)) : 0;
}

function resetAllSlots(ctx) {
  taskSlots = {};
  activeTaskId = "";
  cancellingSlot = null;
  directSlot = null;
  failCounts = {};
  clearControlsSafe(ctx);
}

function startCancellingSlot(slot, budgetTicks, fromTimeout, onDoneReason, ctx) {
  if (!slot || !slot.isCoro || !slot.gen || slot.stepping) {
    if (slot && !slot.isCoro) {
      invokeLegacyOnCancel(slot.modRef, ctx, slot.params, slot.state);
    }
    clearControlsSafe(ctx);
    return null;
  }
  var b = clampInt(budgetTicks, 1, 100, 60);
  clearControlsSafe(ctx);
  return {
    id: slot.id || "",
    modPath: slot.modPath || "",
    gen: slot.gen,
    state: slot.state || {},
    stepping: false,
    activeTicks: 0,
    wallTicks: 0,
    budgetTicks: b,
    waitLeft: 0,
    fromTimeout: !!fromTimeout,
    onDoneReason: onDoneReason || "Timed out"
  };
}

function stepCancellingSlot(ctx) {
  if (!cancellingSlot) return false;
  var c = cancellingSlot;
  c.wallTicks++;
  var timedOutHeadStillMatches = function() {
    if (!c.fromTimeout || !ctx.queue || typeof ctx.queue.peek !== "function") return false;
    var head = ctx.queue.peek();
    return !!(head && head.id === c.id);
  };
  var pendingTimeoutFail = null;
  var finishCancel = function() {
    var shouldFail = timedOutHeadStillMatches();
    var reason = c.onDoneReason;
    cancellingSlot = null;
    clearControlsSafe(ctx);
    if (shouldFail) {
      pendingTimeoutFail = reason;
    }
  };
  var flushPendingFail = function() {
    if (pendingTimeoutFail !== null && ctx.queue && typeof ctx.queue.failCurrent === "function") {
      ctx.queue.failCurrent(pendingTimeoutFail);
    }
  };

  if (c.stepping || c.activeTicks >= c.budgetTicks || c.wallTicks >= c.budgetTicks * 2) {
    finishCancel();
    flushPendingFail();
    return false;
  }
  if (c.waitLeft > 0) {
    c.waitLeft--;
    return true;
  }

  c.activeTicks++;
  var stillRunning = false;
  if (typeof __recordCancellingTask === "function") __recordCancellingTask(true, c.fromTimeout ? c.id : "");
  try {
    c.stepping = true;
    var step = (c.activeTicks === 1) ? c.gen.throw(CANCEL_SENTINEL) : c.gen.next(ctx);
    c.stepping = false;
    if (!step || step.done) {
      finishCancel();
    } else {
      if (step.value && typeof step.value === "object" && typeof step.value.waitTicks === "number") {
        c.waitLeft = clampInt(step.value.waitTicks, 1, 10, 1) - 1;
      }
      stillRunning = true;
    }
  } catch (cancelErr) {
    c.stepping = false;
    if (!coro.isCancel(cancelErr)) {
      reportScriptError(ctx, "kernel_cancel_err_" + c.modPath, c.modPath, cancelErr);
    }
    finishCancel();
  } finally {
    if (typeof __recordCancellingTask === "function") __recordCancellingTask(false);
  }
  // Run trusted timeout failCurrent strictly AFTER clearing __recordCancellingTask.
  flushPendingFail();
  return stillRunning;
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

function queueContainsId(ctx, targetId) {
  if (!targetId || !ctx.queue || typeof ctx.queue.list !== "function") return false;
  var list = ctx.queue.list() || [];
  for (var i = 0; i < list.length; i++) {
    if (list[i] && list[i].id === targetId) return true;
  }
  return false;
}

function pruneParkedSlots(ctx) {
  var keys = Object.keys(taskSlots);
  if (keys.length <= 1) return;
  var list = (ctx.queue && typeof ctx.queue.list === "function") ? (ctx.queue.list() || []) : [];
  var present = {};
  for (var i = 0; i < list.length; i++) {
    if (list[i] && list[i].id) present[list[i].id] = true;
  }
  for (var k = 0; k < keys.length; k++) {
    var tid = keys[k];
    if (!present[tid] && tid !== activeTaskId) {
      delete taskSlots[tid];
    }
  }
}

module.exports = {
  tick: function(ctx, params) {
    var cfg = params || {};
    var i;

    var curResetEpoch = (typeof __getKernelResetEpoch === "function") ? Number(__getKernelResetEpoch()) : 0;
    if (curResetEpoch !== lastResetEpoch) {
      lastResetEpoch = curResetEpoch;
      resetAllSlots(ctx);
    }
    var curCancelAbortEpoch = (typeof __getCancelAbortEpoch === "function") ? Number(__getCancelAbortEpoch()) : 0;
    if (curCancelAbortEpoch !== lastCancelAbortEpoch) {
      lastCancelAbortEpoch = curCancelAbortEpoch;
      if (cancellingSlot && cancellingSlot.fromTimeout && ctx.queue && typeof ctx.queue.peek === "function") {
        var abortHead = ctx.queue.peek();
        if (abortHead && abortHead.id === cancellingSlot.id && typeof ctx.queue.failCurrent === "function") {
          ctx.queue.failCurrent(cancellingSlot.onDoneReason + " (finally aborted)");
        }
      }
      cancellingSlot = null;
      clearControlsSafe(ctx);
    }

    var curTask = ctx.queue ? ctx.queue.peek() : null;
    // Never suppress safety reflexes while draining a cancelling coroutine.
    var suppressTaskReflexes = !cancellingSlot && !!(curTask && curTask.params && curTask.params.suppressReflexes);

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
            var rRes = runLegacyNode(rMod, ctx, rParams, {});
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
          var defRes = runLegacyNode(defMod, ctx, cfg, {});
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

    // Drain any bounded CANCELLING coroutine before starting next queued/direct work.
    if (cancellingSlot) {
      if (typeof __recordActiveBranch === "function") __recordActiveBranch("cancelling:" + cancellingSlot.modPath);
      if (stepCancellingSlot(ctx)) {
        return "RUNNING";
      }
    }

    var task = ctx.queue ? ctx.queue.peek() : null;
    var defaultCancelBudget = clampInt(cfg.cancelBudgetTicks, 1, 100, 60);

    // Handle active task head change: SUSPEND if still in queue (front=true), CANCEL if removed.
    if (activeTaskId && (!task || task.id !== activeTaskId)) {
      var prevSlot = taskSlots[activeTaskId];
      if (prevSlot && queueContainsId(ctx, activeTaskId)) {
        // SUSPEND: keep generator + per-task state parked, start urgent head immediately (0-tick latency).
        clearControlsSafe(ctx);
        activeTaskId = "";
      } else if (prevSlot) {
        // CANCEL: removed via replace_queue / clear_queue / eviction.
        delete taskSlots[activeTaskId];
        delete failCounts[activeTaskId];
        activeTaskId = "";
        var budget = defaultCancelBudget;
        if (task && String(task.priority || "") === "high" && budget > 10) {
          budget = 10;
        }
        var nextCancel = startCancellingSlot(prevSlot, budget, false, "", ctx);
        if (nextCancel) {
          cancellingSlot = nextCancel;
          if (typeof __recordActiveBranch === "function") __recordActiveBranch("cancelling:" + cancellingSlot.modPath);
          if (stepCancellingSlot(ctx)) {
            return "RUNNING";
          }
        }
      } else {
        activeTaskId = "";
      }
    }
    pruneParkedSlots(ctx);

    if (task && task.module) {
      // Preempt any direct module cleanly when a queued task arrives.
      if (directSlot) {
        var oldDirect = directSlot;
        directSlot = null;
        if (typeof __recordDirectModuleHistory === "function") {
          __recordDirectModuleHistory(oldDirect.modPath, "preempted", Math.round(oldDirect.activeTicks * 50), !!oldDirect.isRepeat);
        }
        var dCancel = startCancellingSlot(oldDirect, Math.min(defaultCancelBudget, 10), false, "", ctx);
        if (dCancel) {
          cancellingSlot = dCancel;
          if (stepCancellingSlot(ctx)) return "RUNNING";
        }
      }

      var modPath = String(task.module);
      var label = task.label ? String(task.label) : modPath;
      if (typeof __recordActiveBranch === "function") __recordActiveBranch(label);

      var tMod = null;
      try {
        tMod = require(modPath);
      } catch (reqErr) {
        clearControlsSafe(ctx);
        reportScriptError(ctx, "kernel_task_err_" + modPath, modPath, reqErr);
        delete taskSlots[task.id];
        delete failCounts[task.id];
        activeTaskId = "";
        ctx.queue.failCurrent("Exception loading " + modPath + ": " + reqErr);
        return (ctx.queue.size() > 0) ? "RUNNING" : "FAILURE";
      }

      var curRev = modRevision(modPath);
      var slot = taskSlots[task.id];
      if (!slot) {
        slot = {
          id: task.id,
          modPath: modPath,
          modRef: tMod,
          modRev: curRev,
          params: task.params || {},
          state: {},
          started: false,
          isCoro: false,
          gen: null,
          waitLeft: 0,
          activeTicks: 0,
          stepping: false
        };
        taskSlots[task.id] = slot;
      } else if (slot.modRef !== tMod || slot.modRev !== curRev) {
        slot = {
          id: task.id,
          modPath: modPath,
          modRef: tMod,
          modRev: curRev,
          params: task.params || {},
          state: {},
          started: false,
          isCoro: false,
          gen: null,
          waitLeft: 0,
          activeTicks: 0,
          stepping: false
        };
        taskSlots[task.id] = slot;
        if (ctx.events && typeof ctx.events.logActivity === "function") {
          ctx.events.logActivity("Hot-reloaded running task '" + modPath + "'; restarted cleanly");
        }
      } else if (slot.stepping) {
        // Prior tick aborted mid-step by QueryTimeoutError (Rhino leaves generator unsafe).
        clearControlsSafe(ctx);
        delete taskSlots[task.id];
        delete failCounts[task.id];
        activeTaskId = "";
        ctx.queue.failCurrent("Coroutine aborted mid-step by tick timeout: " + modPath);
        return (ctx.queue.size() > 0) ? "RUNNING" : "FAILURE";
      }

      activeTaskId = task.id;
      slot.params = task.params || {};
      // Always advance activeTicks even while sleeping on waitTicks so timeoutSec cannot be bypassed.
      slot.activeTicks++;
      var tTimeoutSec = (slot.params && Number(slot.params.timeoutSec) > 0) ? Number(slot.params.timeoutSec) : 0;
      if (tTimeoutSec > 0 && slot.activeTicks >= Math.round(tTimeoutSec * 20)) {
        if (typeof ctx.events.publishCognitive === "function") {
          ctx.events.publishCognitive("task_stalled", "task_timeout_" + task.id,
            "Task '" + label + "' exceeded active timeout (" + tTimeoutSec + "s)",
            { task_id: task.id, module: modPath, timeout_sec: tTimeoutSec, active_ticks: slot.activeTicks }, 15);
        }
        if (!slot.params || slot.params.failOnTimeout !== false) {
          var timeoutReason = "Timed out after " + tTimeoutSec + "s";
          delete taskSlots[task.id];
          delete failCounts[task.id];
          activeTaskId = "";
          var tBudget = clampInt(slot.params.cancelBudgetTicks, 1, 100, defaultCancelBudget);
          var tCancel = startCancellingSlot(slot, tBudget, true, timeoutReason, ctx);
          if (tCancel) {
            cancellingSlot = tCancel;
            if (stepCancellingSlot(ctx)) return "RUNNING";
            return (ctx.queue.size() > 0) ? "RUNNING" : "FAILURE";
          }
          ctx.queue.failCurrent(timeoutReason);
          return (ctx.queue.size() > 0) ? "RUNNING" : "FAILURE";
        }
      }

      if (slot.waitLeft > 0) {
        slot.waitLeft--;
        return "RUNNING";
      }

      var res = "FAILURE";
      var step = null;
      try {
        if (!slot.started) {
          slot.started = true;
          var firstOut = invokeEntry(tMod, ctx, slot.params, slot.state);
          if (isGeneratorObj(firstOut)) {
            slot.isCoro = true;
            slot.gen = firstOut;
            slot.stepping = true;
            step = slot.gen.next(ctx);
            slot.stepping = false;
          } else {
            res = String(firstOut);
          }
        } else if (slot.isCoro) {
          slot.stepping = true;
          step = slot.gen.next(ctx);
          slot.stepping = false;
        } else {
          res = runLegacyNode(tMod, ctx, slot.params, slot.state);
        }
      } catch (taskErr) {
        slot.stepping = false;
        clearControlsSafe(ctx);
        reportScriptError(ctx, "kernel_task_err_" + modPath, modPath, taskErr);
        delete taskSlots[task.id];
        delete failCounts[task.id];
        activeTaskId = "";
        ctx.queue.failCurrent("Exception in " + modPath + ": " + taskErr);
        return (ctx.queue.size() > 0) ? "RUNNING" : "FAILURE";
      }

      if (slot.isCoro) {
        if (!step || step.done) {
          delete taskSlots[task.id];
          delete failCounts[task.id];
          activeTaskId = "";
          var val = step ? step.value : "SUCCESS";
          if (val === "FAILURE" || val === false) {
            ctx.queue.failCurrent("Coroutine returned FAILURE: " + modPath);
            return (ctx.queue.size() > 0) ? "RUNNING" : "FAILURE";
          }
          var cOutcome = ctx.events.consumeOutcome(5000);
          ctx.queue.completeCurrent(cOutcome);
          return (ctx.queue.size() > 0) ? "RUNNING" : "SUCCESS";
        }
        if (step.value && typeof step.value === "object" && typeof step.value.waitTicks === "number") {
          slot.waitLeft = clampInt(step.value.waitTicks, 1, 600, 1) - 1;
        }
        return "RUNNING";
      }

      if (res === "SUCCESS") {
        delete taskSlots[task.id];
        delete failCounts[task.id];
        activeTaskId = "";
        var outcome = ctx.events.consumeOutcome(5000);
        ctx.queue.completeCurrent(outcome);
        return (ctx.queue.size() > 0) ? "RUNNING" : "SUCCESS";
      }
      if (res === "FAILURE") {
        var prev = failCounts[task.id] || 0;
        var next = prev + 1;
        failCounts[task.id] = next;
        var failFast = !!(slot.params && slot.params.failFast);
        if (failFast || next >= 3) {
          delete taskSlots[task.id];
          delete failCounts[task.id];
          activeTaskId = "";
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
      var isRepeat = !!(modParams && modParams.repeat === true);
      var goalKey = directMod + "|" + String(cfg.goal || "");
      if (typeof __recordActiveBranch === "function") __recordActiveBranch(directMod);

      var dMod = null;
      try {
        dMod = require(directMod);
      } catch (dReqErr) {
        clearControlsSafe(ctx);
        directSlot = null;
        reportScriptError(ctx, "kernel_mod_err_" + directMod, directMod, dReqErr);
        if (!isRepeat) {
          if (typeof __clearDirectModule === "function") __clearDirectModule(directMod, "code", String(dReqErr), 0);
        } else if (typeof __recordSkillOutcome === "function") {
          __recordSkillOutcome(directMod, "code", String(dReqErr), 0);
        }
        return "FAILURE";
      }

      var dRev = modRevision(directMod);
      if (directSlot && (directSlot.goalKey !== goalKey || directSlot.modRef !== dMod || directSlot.modRev !== dRev)) {
        var prevDirect = directSlot;
        directSlot = null;
        if (prevDirect.goalKey !== goalKey && typeof __recordDirectModuleHistory === "function") {
          __recordDirectModuleHistory(prevDirect.modPath, "preempted", Math.round(prevDirect.activeTicks * 50), !!prevDirect.isRepeat);
        }
        var oldDCancel = startCancellingSlot(prevDirect, Math.min(defaultCancelBudget, 10), false, "", ctx);
        if (oldDCancel) {
          cancellingSlot = oldDCancel;
          if (stepCancellingSlot(ctx)) return "RUNNING";
        }
      }
      if (!directSlot) {
        directSlot = {
          id: "direct:" + goalKey,
          goalKey: goalKey,
          modPath: directMod,
          modRef: dMod,
          modRev: dRev,
          params: modParams,
          isRepeat: isRepeat,
          state: {},
          started: false,
          isCoro: false,
          gen: null,
          waitLeft: 0,
          activeTicks: 0,
          stepping: false
        };
      } else if (directSlot.stepping) {
        clearControlsSafe(ctx);
        directSlot = null;
        if (typeof __clearDirectModule === "function") __clearDirectModule(directMod, "timeout", "Coroutine aborted mid-step", 0);
        return "FAILURE";
      }

      directSlot.params = modParams;
      directSlot.isRepeat = isRepeat;
      directSlot.activeTicks++;
      var mTimeoutSec = (modParams && Number(modParams.timeoutSec) > 0) ? Number(modParams.timeoutSec) : 0;
      if (mTimeoutSec > 0 && directSlot.activeTicks >= Math.round(mTimeoutSec * 20)) {
        if (typeof ctx.events.publishCognitive === "function") {
          ctx.events.publishCognitive("task_stalled", "mod_timeout_" + directMod,
            "Module '" + directMod + "' exceeded active timeout (" + mTimeoutSec + "s)",
            { module: directMod, timeout_sec: mTimeoutSec, active_ticks: directSlot.activeTicks }, 15);
        }
        if (!modParams || modParams.failOnTimeout !== false) {
          var timeoutTicks = directSlot.activeTicks;
          var timedOutDirect = directSlot;
          directSlot = null;
          clearControlsSafe(ctx);
          var mBudget = clampInt(modParams.cancelBudgetTicks, 1, 100, defaultCancelBudget);
          var mCancel = startCancellingSlot(timedOutDirect, mBudget, false, "", ctx);
          if (mCancel) cancellingSlot = mCancel;
          if (typeof __clearDirectModule === "function") {
            __clearDirectModule(directMod, "timeout", "Timed out after " + mTimeoutSec + "s", Math.round(timeoutTicks * 50));
          }
          return "FAILURE";
        }
      }

      if (directSlot.waitLeft > 0) {
        directSlot.waitLeft--;
        return "RUNNING";
      }

      try {
        var directRes = "RUNNING";
        var dStep = null;
        if (!directSlot.started) {
          directSlot.started = true;
          var dFirst = invokeEntry(dMod, ctx, modParams, directSlot.state);
          if (isGeneratorObj(dFirst)) {
            directSlot.isCoro = true;
            directSlot.gen = dFirst;
            directSlot.stepping = true;
            dStep = directSlot.gen.next(ctx);
            directSlot.stepping = false;
          } else {
            directRes = String(dFirst);
          }
        } else if (directSlot.isCoro) {
          directSlot.stepping = true;
          dStep = directSlot.gen.next(ctx);
          directSlot.stepping = false;
        } else {
          directRes = runLegacyNode(dMod, ctx, modParams, directSlot.state);
        }

        if (directSlot.isCoro) {
          if (!dStep || dStep.done) {
            directRes = (dStep && (dStep.value === "FAILURE" || dStep.value === false)) ? "FAILURE" : "SUCCESS";
            // Always discard exhausted generator so repeat:true restarts cleanly next tick.
            directSlot.gen = null;
            directSlot.started = false;
            directSlot.isCoro = false;
            directSlot.state = {};
          } else {
            if (dStep.value && typeof dStep.value === "object" && typeof dStep.value.waitTicks === "number") {
              directSlot.waitLeft = clampInt(dStep.value.waitTicks, 1, 600, 1) - 1;
            }
            return "RUNNING";
          }
        }

        if (directRes === "IDLE") {
          if (typeof __recordActiveBranch === "function") __recordActiveBranch(directMod, true);
          return "RUNNING";
        }
        if (directRes === "SUCCESS" || directRes === "FAILURE") {
          var doneTicks = directSlot.activeTicks;
          var dOutcomeKind = directRes === "SUCCESS" ? "ok" : "env";
          if (!isRepeat) {
            directSlot = null;
            clearControlsSafe(ctx);
            if (typeof __clearDirectModule === "function") {
              __clearDirectModule(directMod, dOutcomeKind, directRes === "FAILURE" ? "returned FAILURE" : "", Math.round(doneTicks * 50));
            }
          } else {
            directSlot.activeTicks = 0;
            if (typeof __recordSkillOutcome === "function") {
              __recordSkillOutcome(directMod, dOutcomeKind, directRes === "FAILURE" ? "returned FAILURE" : "", Math.round(doneTicks * 50));
            }
            if (typeof __recordDirectModuleHistory === "function") {
              __recordDirectModuleHistory(directMod, dOutcomeKind, Math.round(doneTicks * 50), true);
            }
          }
        }
        return directRes;
      } catch (modErr) {
        if (directSlot) directSlot.stepping = false;
        directSlot = null;
        clearControlsSafe(ctx);
        reportScriptError(ctx, "kernel_mod_err_" + directMod, directMod, modErr);
        if (!isRepeat) {
          if (typeof __clearDirectModule === "function") __clearDirectModule(directMod, "code", String(modErr), 0);
        } else if (typeof __recordSkillOutcome === "function") {
          __recordSkillOutcome(directMod, "code", String(modErr), 0);
        }
        return "FAILURE";
      }
    }

    if (directSlot) {
      var clearedDirect = directSlot;
      directSlot = null;
      var cDirect = startCancellingSlot(clearedDirect, Math.min(defaultCancelBudget, 10), false, "", ctx);
      if (cDirect) cancellingSlot = cDirect;
    }
    if (cfg.fallback) {
      var fbMod = String(cfg.fallback);
      try {
        var fbLoaded = require(fbMod);
        if (typeof __recordActiveBranch === "function") __recordActiveBranch(fbMod, true);
        return runLegacyNode(fbLoaded, ctx, cfg.fallbackParams || {}, {});
      } catch (fbErr) {
        clearControlsSafe(ctx);
        if (typeof __recordActiveBranch === "function") __recordActiveBranch("kernel/idle", true);
        if (typeof __recordSkillOutcome === "function") __recordSkillOutcome(fbMod, "code", String(fbErr), 0);
        reportScriptError(ctx, "kernel_fb_err_" + fbMod, fbMod, fbErr);
        return "RUNNING";
      }
    }

    clearControlsSafe(ctx);
    if (typeof __recordActiveBranch === "function") __recordActiveBranch("kernel/idle", true);
    return "RUNNING";
  }
};
