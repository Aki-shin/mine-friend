package dev.minefriend.brain;

/**
 * Embedded Rhino CommonJS core shims for 20Hz live execution ({@code core/bt}, {@code core/context})
 * and read-only on-demand spatial queries ({@code core/query_context}).
 */
final class JsCoreShims {

    private JsCoreShims() {}

    static final String CORE_BT_JS = """
            const Status = { SUCCESS: "SUCCESS", FAILURE: "FAILURE", RUNNING: "RUNNING" };

            function mergeParams(a, b) {
                const out = {};
                if (a) {
                    const ka = Object.keys(a);
                    for (let i = 0; i < ka.length; i++) out[ka[i]] = a[ka[i]];
                }
                if (b) {
                    const kb = Object.keys(b);
                    for (let i = 0; i < kb.length; i++) out[kb[i]] = b[kb[i]];
                }
                return out;
            }

            function normalizeNode(node) {
                if (typeof node === "function") {
                    return { name: node.name || "fn", tick: node };
                }
                return node;
            }

            function selector(name, rawBranches) {
                const list = Array.isArray(name) ? name : (rawBranches || []);
                const selName = Array.isArray(name) ? "selector" : String(name);
                const branches = [];
                for (let i = 0; i < list.length; i++) {
                    branches.push(normalizeNode(list[i]));
                }
                return {
                    name: selName,
                    tick: function(ctx, params) {
                        for (let i = 0; i < branches.length; i++) {
                            const b = branches[i];
                            if (!b || typeof b.tick !== "function") continue;
                            const res = String(b.tick(ctx, params || {}));
                            if (res === Status.RUNNING || res === Status.SUCCESS) {
                                if (b.name) __recordActiveBranch(b.name);
                                return res;
                            }
                        }
                        return Status.FAILURE;
                    }
                };
            }

            function sequence(name, rawSteps) {
                const list = Array.isArray(name) ? name : (rawSteps || []);
                const seqName = Array.isArray(name) ? "sequence" : String(name);
                const steps = [];
                for (let i = 0; i < list.length; i++) {
                    steps.push(normalizeNode(list[i]));
                }
                return {
                    name: seqName,
                    tick: function(ctx, params) {
                        for (let i = 0; i < steps.length; i++) {
                            const s = steps[i];
                            if (!s || typeof s.tick !== "function") continue;
                            const res = String(s.tick(ctx, params || {}));
                            if (res !== Status.SUCCESS) {
                                if (res === Status.RUNNING && s.name) __recordActiveBranch(s.name);
                                return res;
                            }
                        }
                        return Status.SUCCESS;
                    }
                };
            }

            function parallel(name, rawBranches) {
                const list = Array.isArray(name) ? name : (rawBranches || []);
                const parName = Array.isArray(name) ? "parallel" : String(name);
                const branches = [];
                for (let i = 0; i < list.length; i++) {
                    branches.push(normalizeNode(list[i]));
                }
                return {
                    name: parName,
                    tick: function(ctx, params) {
                        let anyRunning = false;
                        for (let i = 0; i < branches.length; i++) {
                            const res = String(branches[i].tick(ctx, params || {}));
                            if (res === Status.FAILURE) return Status.FAILURE;
                            if (res === Status.RUNNING) anyRunning = true;
                        }
                        return anyRunning ? Status.RUNNING : Status.SUCCESS;
                    }
                };
            }

            function when(predicateFn, childNode) {
                const child = normalizeNode(childNode);
                return {
                    name: child && child.name ? child.name : "when",
                    tick: function(ctx, params) {
                        if (!predicateFn(ctx, params || {})) return Status.FAILURE;
                        const res = String(child.tick(ctx, params || {}));
                        if ((res === Status.RUNNING || res === Status.SUCCESS) && child.name) {
                            __recordActiveBranch(child.name);
                        }
                        return res;
                    }
                };
            }

            function use(modulePath, fixedParams) {
                return {
                    name: modulePath,
                    tick: function(ctx, parentParams) {
                        const mod = require(modulePath);
                        const merged = mergeParams(fixedParams, parentParams);
                        const res = String((typeof mod === "function") ? mod(ctx, merged) : mod.tick(ctx, merged));
                        if (res === Status.RUNNING || res === Status.SUCCESS) {
                            __recordActiveBranch(modulePath);
                        }
                        return res;
                    }
                };
            }

            module.exports = { Status, selector, sequence, parallel, when, use };
            """;

    static final String CORE_CORO_JS = """
            var CANCEL_SENTINEL = Object.freeze({ __mfCancel: true });

            function isCancel(err) {
                return err === CANCEL_SENTINEL || !!(err && typeof err === "object" && err.__mfCancel === true);
            }

            function* sleepTicks(n) {
                var left = Math.floor(Number(n) || 0);
                while (left > 0) {
                    var chunk = left > 600 ? 600 : left;
                    yield { waitTicks: chunk };
                    left -= chunk;
                }
            }

            function* until(predFn, maxTicks) {
                var limit = Math.max(1, Math.floor(Number(maxTicks) || 200));
                for (var i = 0; i < limit; i++) {
                    if (predFn()) return true;
                    yield;
                }
                return !!predFn();
            }

            function* runTickModule(mod, ctx, params, maxTicks) {
                var limit = Math.max(1, Math.floor(Number(maxTicks) || 600));
                var fn = (typeof mod === "function") ? mod : (mod && typeof mod.tick === "function" ? function(c, p) { return mod.tick(c, p); } : null);
                if (!fn) return "FAILURE";
                for (var i = 0; i < limit; i++) {
                    var res = String(fn(ctx, params || {}));
                    if (res === "SUCCESS" || res === "FAILURE") return res;
                    yield;
                }
                return "FAILURE";
            }

            function* retry(genFactory, maxAttempts, delayTicks) {
                var attempts = Math.max(1, Math.floor(Number(maxAttempts) || 2));
                var delay = Math.max(0, Math.floor(Number(delayTicks) || 0));
                var lastErr = null;
                for (var a = 0; a < attempts; a++) {
                    try {
                        var res = yield* genFactory(a);
                        if (res !== "FAILURE" && res !== false) return res;
                    } catch (e) {
                        if (isCancel(e)) throw e;
                        lastErr = e;
                    }
                    if (a + 1 < attempts && delay > 0) {
                        yield* sleepTicks(delay);
                    }
                }
                if (lastErr !== null) throw lastErr;
                return "FAILURE";
            }

            module.exports = {
                CANCEL_SENTINEL: CANCEL_SENTINEL,
                isCancel: isCancel,
                sleepTicks: sleepTicks,
                until: until,
                runTickModule: runTickModule,
                retry: retry
            };
            """;

    static final String CORE_CONTEXT_JS = """
            function safeJsonParse(raw, fallback) {
                if (raw === null || raw === undefined) return fallback;
                var s = String(raw);
                if (!s || s === "null" || s === "undefined") return fallback;
                try { return JSON.parse(s); } catch (e) { return fallback; }
            }

            function tryRequire(id) {
                try { return require(id); } catch (e) { return null; }
            }

            function wrap(bridge) {
                var navMod = tryRequire("motor/navigator");
                var placeMod = tryRequire("motor/place_block");
                var combatMod = tryRequire("motor/combat");
                var invMod = tryRequire("motor/inventory_ops");

                var cachedWm = null;
                var cachedWmVersion = -1;
                function invalidateWmCache() {
                    cachedWm = null;
                    cachedWmVersion = -1;
                }
                var stateApi = {
                    getWm: function() {
                        var ver = (bridge.state && typeof bridge.state.getWmVersion === "function")
                            ? Number(bridge.state.getWmVersion())
                            : -1;
                        if (isFinite(ver) && ver >= 0 && ver === cachedWmVersion && cachedWm !== null) {
                            return cachedWm;
                        }
                        var parsed = safeJsonParse(bridge.state.getWmJson(), {});
                        if (isFinite(ver) && ver >= 0) {
                            cachedWmVersion = ver;
                            cachedWm = parsed;
                        }
                        return parsed;
                    },
                    setIntention: function(obj) {
                        invalidateWmCache();
                        bridge.state.setIntentionJson(JSON.stringify(obj || {}));
                    },
                    patchIntentionStatus: function(status, reason) {
                        invalidateWmCache();
                        bridge.state.patchIntentionStatus(String(status || "active"), reason ? String(reason) : "");
                    },
                    patchDrives: function(obj) {
                        invalidateWmCache();
                        bridge.state.patchDrivesJson(JSON.stringify(obj || {}));
                    },
                    setFriendState: function(obj) {
                        invalidateWmCache();
                        bridge.state.setFriendStateJson(JSON.stringify(obj || {}));
                    },
                    patchMood: function(objOrJson) {
                        invalidateWmCache();
                        var payload = typeof objOrJson === "string" ? objOrJson : JSON.stringify(objOrJson || {});
                        bridge.state.patchMoodJson(payload);
                    },
                    patchRelationship: function(objOrJson, playerName) {
                        invalidateWmCache();
                        var payload = typeof objOrJson === "string" ? objOrJson : JSON.stringify(objOrJson || {});
                        if (playerName !== undefined && playerName !== null && String(playerName).trim() !== ""
                                && typeof bridge.state.patchRelationshipForJson === "function") {
                            bridge.state.patchRelationshipForJson(String(playerName).trim(), payload);
                        } else {
                            bridge.state.patchRelationshipJson(payload);
                        }
                    },
                    patchTemperament: function(objOrJson) {
                        invalidateWmCache();
                        if (typeof bridge.state.patchTemperamentJson === "function") {
                            var payload = typeof objOrJson === "string" ? objOrJson : JSON.stringify(objOrJson || {});
                            bridge.state.patchTemperamentJson(payload);
                        }
                    },
                    getTemperament: function() {
                        if (typeof bridge.state.getTemperamentJson === "function") {
                            return safeJsonParse(bridge.state.getTemperamentJson(), {});
                        }
                        return {};
                    },
                    getSeenBlocksTotal: function() {
                        return (bridge.state && typeof bridge.state.getSeenBlocksTotal === "function")
                            ? Number(bridge.state.getSeenBlocksTotal())
                            : 0;
                    },
                    getLastNovelBlock: function() {
                        return (bridge.state && typeof bridge.state.getLastNovelBlock === "function")
                            ? String(bridge.state.getLastNovelBlock() || "")
                            : "";
                    },
                    getLastNovelBlockAtMs: function() {
                        return (bridge.state && typeof bridge.state.getLastNovelBlockAtMs === "function")
                            ? Number(bridge.state.getLastNovelBlockAtMs())
                            : 0;
                    },
                    getSkillStatsSummary: function() {
                        return (bridge.state && typeof bridge.state.getSkillStatsSummaryJson === "function")
                            ? safeJsonParse(bridge.state.getSkillStatsSummaryJson(), {})
                            : {};
                    },
                    getTaskSourceHistory: function() {
                        return (bridge.state && typeof bridge.state.getTaskSourceHistoryJson === "function")
                            ? safeJsonParse(bridge.state.getTaskSourceHistoryJson(), {})
                            : {};
                    },
                    getScratch: function(key, fallback) {
                        var parsed = safeJsonParse(bridge.state.getScratch(String(key)), null);
                        return parsed === null ? fallback : parsed;
                    },
                    setScratch: function(key, val, ttlSec) {
                        var k = String(key);
                        var isDbg = k.slice(-4) === "_dbg" || k.slice(0, 4) === "dbg_";
                        if (!isDbg) invalidateWmCache();
                        var encoded = val === undefined ? "null" : JSON.stringify(val);
                        if (typeof ttlSec === "number" && ttlSec > 0 && typeof bridge.state.setScratchWithTtl === "function") {
                            bridge.state.setScratchWithTtl(k, encoded, Math.floor(ttlSec));
                        } else {
                            bridge.state.setScratch(k, encoded);
                        }
                    },
                    ns: function(prefix) {
                        var pfx = String(prefix || "");
                        if (pfx && pfx.charAt(pfx.length - 1) !== ":" && pfx.charAt(pfx.length - 1) !== "_") pfx += ":";
                        return {
                            get: function(k, fb) { return stateApi.getScratch(pfx + String(k), fb); },
                            set: function(k, v, ttl) { stateApi.setScratch(pfx + String(k), v, ttl); },
                            del: function(k) { stateApi.setScratch(pfx + String(k), null); }
                        };
                    },
                    recall: function(query, limit) {
                        if (!bridge.state || typeof bridge.state.recallJson !== "function") return { ok: false, results: [] };
                        return safeJsonParse(bridge.state.recallJson(String(query || ""), typeof limit === "number" ? Math.floor(limit) : 8), { ok: false, results: [] });
                    },
                    pushStm: function(kind, text) {
                        invalidateWmCache();
                        bridge.state.pushStm(String(kind || "note"), String(text || ""));
                    },
                    triggerSpatialRecall: function(hints) {
                        invalidateWmCache();
                        return safeJsonParse(bridge.state.triggerSpatialRecall(hints ? String(hints) : ""), []);
                    }
                };

                var eventsApi = {
                    logActivity: function(msg) {
                        bridge.events.logActivity(String(msg));
                    },
                    logPassiveActivity: function(msg) {
                        bridge.events.logPassiveActivity(String(msg));
                    },
                    getRepeatedActivity: function() {
                        return bridge.events.getRepeatedActivity();
                    },
                    clearRepeatedActivity: function() {
                        bridge.events.clearRepeatedActivity();
                    },
                    notifyOnce: function(key, summary, cooldownSec) {
                        bridge.events.notifyOnce(String(key), String(summary), cooldownSec || 30);
                    },
                    publishCognitive: function(eventType, key, summary, dataObjOrJson, cooldownSec) {
                        var payload = typeof dataObjOrJson === "string"
                            ? dataObjOrJson
                            : JSON.stringify(dataObjOrJson || {});
                        return !!bridge.events.publishCognitive(
                            String(eventType),
                            String(key || "cog"),
                            String(summary || ""),
                            payload,
                            cooldownSec || 30
                        );
                    },
                    reportOutcome: function(dataObjOrJson) {
                        var payload = typeof dataObjOrJson === "string"
                            ? dataObjOrJson
                            : JSON.stringify(dataObjOrJson || {});
                        bridge.events.setLastOutcomeJson(payload);
                    },
                    consumeOutcome: function(maxAgeMs) {
                        var limit = (maxAgeMs === undefined || maxAgeMs === null) ? 15000 : maxAgeMs;
                        var raw = String(bridge.events.consumeLastOutcomeJson(limit) || "");
                        if (!raw) return null;
                        try { return JSON.parse(raw); } catch (e) { return { raw: raw }; }
                    },
                    getActionTelemetry: function() {
                        var raw = String(bridge.events.getActionTelemetryJson() || "");
                        if (!raw) return {};
                        try { return JSON.parse(raw); } catch (e) { return {}; }
                    },
                    hasActiveWaiter: function() {
                        return !!(bridge.events && typeof bridge.events.hasActiveWaiter === "function" && bridge.events.hasActiveWaiter());
                    },
                    hadActiveWaiterWithin: function(windowSec) {
                        if (bridge.events && typeof bridge.events.hadActiveWaiterWithin === "function") {
                            return !!bridge.events.hadActiveWaiterWithin(Number(windowSec || 0));
                        }
                        return !!(bridge.events && typeof bridge.events.hasActiveWaiter === "function" && bridge.events.hasActiveWaiter());
                    }
                };

                var recipeCache = {};
                var lastRecipeEpoch = -1;
                function syncRecipeEpoch() {
                    if (bridge.sensors && typeof bridge.sensors.getRecipeEpoch === "function") {
                        var epoch = Number(bridge.sensors.getRecipeEpoch());
                        if (epoch !== lastRecipeEpoch) {
                            recipeCache = {};
                            lastRecipeEpoch = epoch;
                        }
                    }
                }
                var recipesApi = {
                    getFor: function(itemId) {
                        var key = String(itemId || "").trim().toLowerCase();
                        if (!key) return [];
                        syncRecipeEpoch();
                        var now = Date.now();
                        var hit = recipeCache[key];
                        if (hit && (now - hit.t) < 60000) return hit.v;
                        var rawJson = (bridge.sensors && typeof bridge.sensors.getRecipesForJson === "function")
                            ? bridge.sensors.getRecipesForJson(key)
                            : "[]";
                        var parsed = safeJsonParse(rawJson, []);
                        recipeCache[key] = { t: now, v: parsed };
                        return parsed;
                    },
                    using: function(itemId, maxResults) {
                        var key = String(itemId || "").trim().toLowerCase();
                        if (!key) return [];
                        syncRecipeEpoch();
                        var rawJson = (bridge.sensors && typeof bridge.sensors.getRecipesUsingJson === "function")
                            ? bridge.sensors.getRecipesUsingJson(key, maxResults || 24)
                            : "[]";
                        return safeJsonParse(rawJson, []);
                    },
                    byType: function(recipeType, query, maxResults) {
                        var rt = String(recipeType || "").trim().toLowerCase();
                        var q = String(query || "").trim().toLowerCase();
                        if (!rt && !q) return [];
                        syncRecipeEpoch();
                        var rawJson = (bridge.sensors && typeof bridge.sensors.getRecipesByTypeJson === "function")
                            ? bridge.sensors.getRecipesByTypeJson(rt, q, maxResults || 24)
                            : "[]";
                        return safeJsonParse(rawJson, []);
                    },
                    clearCache: function() {
                        recipeCache = {};
                    }
                };

                var mapApi = {
                    isProtected: function(x, y, z) {
                        return !!(bridge.map && bridge.map.isProtected(Math.floor(x), Math.floor(y), Math.floor(z)));
                    },
                    isProtectedIn: function(dim, x, y, z) {
                        return !!(bridge.map && bridge.map.isProtectedIn(String(dim || ""), Math.floor(x), Math.floor(y), Math.floor(z)));
                    },
                    getZones: function(kind) {
                        return safeJsonParse(bridge.map ? bridge.map.getZonesJson(kind ? String(kind) : "") : "[]", []);
                    },
                    upsertZone: function(obj) {
                        return !!(bridge.map && bridge.map.upsertZoneJson(JSON.stringify(obj || {})));
                    },
                    removeZone: function(id) {
                        return !!(bridge.map && bridge.map.removeZone(String(id || "")));
                    },
                    getContainers: function(kind) {
                        return safeJsonParse(bridge.map ? bridge.map.getContainersJson(kind ? String(kind) : "") : "[]", []);
                    },
                    findItemInContainers: function(sub) {
                        return safeJsonParse(bridge.map ? bridge.map.findItemInContainersJson(String(sub || "")) : "[]", []);
                    },
                    recordContainer: function(obj) {
                        return !!(bridge.map && bridge.map.recordContainerJson(JSON.stringify(obj || {})));
                    },
                    removeContainer: function(x, y, z, dim) {
                        return !!(bridge.map && bridge.map.removeContainer(dim ? String(dim) : "", Math.floor(x), Math.floor(y), Math.floor(z)));
                    },
                    getPois: function(kind, includeDepleted) {
                        return safeJsonParse(bridge.map ? bridge.map.getPoisJson(kind ? String(kind) : "", !!includeDepleted) : "[]", []);
                    },
                    upsertPoi: function(obj) {
                        return !!(bridge.map && bridge.map.upsertPoiJson(JSON.stringify(obj || {})));
                    },
                    removePoi: function(id) {
                        return !!(bridge.map && bridge.map.removePoi(String(id || "")));
                    },
                    getSummary: function() {
                        return safeJsonParse(bridge.map ? bridge.map.getSummaryJson() : "{}", {});
                    }
                };

                var peersApi = {
                    list: function() {
                        return bridge.peers ? bridge.peers.list() : [];
                    },
                    get: function(nameOrKey) {
                        return bridge.peers ? bridge.peers.get(String(nameOrKey || "")) : null;
                    },
                    sendMessage: function(toNameOrKey, text, payloadObjOrJson) {
                        if (!bridge.peers) return false;
                        var payloadStr = "";
                        if (payloadObjOrJson !== undefined && payloadObjOrJson !== null) {
                            payloadStr = (typeof payloadObjOrJson === "string")
                                ? payloadObjOrJson
                                : JSON.stringify(payloadObjOrJson);
                        }
                        return !!bridge.peers.sendMessage(
                            String(toNameOrKey || ""),
                            text ? String(text) : "",
                            payloadStr
                        );
                    }
                };

                var queueApi = {
                    peek: function() {
                        return (typeof __queuePeek === "function") ? safeJsonParse(__queuePeek(), null) : null;
                    },
                    list: function() {
                        return (typeof __queueList === "function") ? safeJsonParse(__queueList(), []) : [];
                    },
                    size: function() {
                        return (typeof __queueSize === "function") ? Number(__queueSize()) : 0;
                    },
                    completeCurrent: function(outcomeObjOrJson) {
                        invalidateWmCache();
                        if (typeof __queueComplete !== "function") return false;
                        var p = (outcomeObjOrJson === undefined || outcomeObjOrJson === null)
                            ? ""
                            : ((typeof outcomeObjOrJson === "string") ? outcomeObjOrJson : JSON.stringify(outcomeObjOrJson));
                        return !!__queueComplete(p);
                    },
                    failCurrent: function(reason) {
                        invalidateWmCache();
                        return (typeof __queueFail === "function") ? !!__queueFail(reason ? String(reason) : "failed") : false;
                    },
                    push: function(taskObj) {
                        invalidateWmCache();
                        if (typeof __queuePush !== "function" || !taskObj) return false;
                        return !!__queuePush(JSON.stringify(taskObj));
                    }
                };

                var knowledgeApi = {
                    get: function(id) {
                        if (!bridge.state || typeof bridge.state.getKnowledgeJson !== "function") return null;
                        return safeJsonParse(bridge.state.getKnowledgeJson(String(id || "")), null);
                    },
                    query: function(q, kindOrTagOrLimit, limit) {
                        if (!bridge.state || typeof bridge.state.queryKnowledgeJson !== "function") return [];
                        var filter = "";
                        var max = 8;
                        if (typeof kindOrTagOrLimit === "number") {
                            max = kindOrTagOrLimit;
                        } else if (kindOrTagOrLimit !== undefined && kindOrTagOrLimit !== null) {
                            filter = String(kindOrTagOrLimit);
                            if (typeof limit === "number") max = limit;
                        }
                        return safeJsonParse(bridge.state.queryKnowledgeJson(String(q || ""), filter, max), []);
                    }
                };

                var debugApi = {
                    get: function(key, fallback) {
                        if (!bridge.state || typeof bridge.state.getDebug !== "function") return fallback;
                        var parsed = safeJsonParse(bridge.state.getDebug(String(key)), null);
                        return parsed === null ? fallback : parsed;
                    },
                    set: function(key, val) {
                        if (!bridge.state || typeof bridge.state.setDebug !== "function") return;
                        bridge.state.setDebug(String(key), val === undefined ? "null" : JSON.stringify(val));
                    },
                    del: function(key) {
                        if (!bridge.state || typeof bridge.state.setDebug !== "function") return;
                        bridge.state.setDebug(String(key), "null");
                    },
                    clear: function() {
                        if (bridge.state && typeof bridge.state.clearDebug === "function") bridge.state.clearDebug();
                    },
                    dump: function() {
                        if (!bridge.state || typeof bridge.state.dumpDebugJson !== "function") return {};
                        return safeJsonParse(bridge.state.dumpDebugJson(), {});
                    }
                };

                var ctx = {
                    self: bridge.self,
                    friend: bridge.friend,
                    peers: peersApi,
                    queue: queueApi,
                    raw: bridge.raw,
                    nav: bridge.nav,
                    sensors: bridge.sensors,
                    recipes: recipesApi,
                    knowledge: knowledgeApi,
                    state: stateApi,
                    debug: debugApi,
                    map: mapApi,
                    events: eventsApi,
                    listSkills: function() {
                        return (typeof __listSkillModules === "function") ? safeJsonParse(__listSkillModules(), []) : [];
                    },
                    listQueries: function() {
                        return (typeof __listQueryModules === "function") ? safeJsonParse(__listQueryModules(), []) : [];
                    },
                    listCognitionHooks: function() {
                        if (!bridge || typeof bridge.listCognitionHooks !== "function") return [];
                        var raw = bridge.listCognitionHooks();
                        var out = [];
                        for (var i = 0; i < raw.length; i++) out.push(String(raw[i]));
                        return out;
                    },
                    motor: {
                        nav: navMod,
                        place: placeMod,
                        combat: combatMod,
                        inv: invMod
                    }
                };

                Object.defineProperty(ctx, "wm", {
                    enumerable: true,
                    get: function() { return stateApi.getWm(); }
                });

                function requireMotor(mod, name) {
                    if (!mod) throw new Error(name + " is not installed (tabula_rasa profile — write it or install vanilla-survival pack)");
                    return mod;
                }

                // 100% backward-compatible facades delegating to optional `motor/*.js` (with safe native fallbacks)!
                ctx.move = {
                    stop: function() { if (navMod) navMod.stop(ctx); else bridge.raw.clearControls(); },
                    swimUp: function() { if (navMod) navMod.swimUp(ctx); else bridge.raw.setControls(0.0, 0.0, true, false, false); },
                    pathTo: function(x, y, z, sprint, stopDist) { return requireMotor(navMod, "motor/navigator").pathTo(ctx, x, y, z, sprint, stopDist); },
                    pathToStatus: function(x, y, z, sprint, stopDist) { return requireMotor(navMod, "motor/navigator").pathToStatus(ctx, x, y, z, sprint, stopDist); },
                    isStuck: function() { return navMod ? navMod.isStuck() : false; },
                    resetStuck: function() { if (navMod) navMod.resetStuck(); },
                    toward: function(x, y, z, sprint) { requireMotor(navMod, "motor/navigator").toward(ctx, x, y, z, sprint); },
                    awayFrom: function(x, y, z, sprint) { requireMotor(navMod, "motor/navigator").awayFrom(ctx, x, y, z, sprint); },
                    orbit: function(cx, cy, cz, r, fast) { requireMotor(navMod, "motor/navigator").orbit(ctx, cx, cy, cz, r, fast); }
                };

                ctx.look = {
                    at: function(x, y, z, deg) { bridge.raw.lookAt(x, y, z, deg || 30.0); },
                    atEntity: function(target, deg) {
                        if (combatMod) combatMod.lookAtEntity(ctx, target, deg || 35.0);
                        else if (target) bridge.raw.lookAt(target.x, target.y + (target.bbHeight || 1.0) * 0.7, target.z, deg || 35.0);
                    },
                    atFriend: function(deg) {
                        if (navMod) navMod.lookAtFriend(ctx, deg || 28.0);
                        else if (bridge.friend && bridge.friend.present) bridge.raw.lookAt(bridge.friend.x, bridge.friend.y + 1.5, bridge.friend.z, deg || 28.0);
                    },
                    aimProjectile: function(target, vel, grav) { requireMotor(combatMod, "motor/combat").aimBallistic(ctx, target, vel, grav); }
                };

                ctx.hands = {
                    holdUse: function() { bridge.raw.startUse("main"); },
                    releaseUse: function() { bridge.raw.releaseUse(); },
                    attack: function(target) {
                        if (combatMod) return combatMod.attackTarget(ctx, target);
                        return target ? bridge.raw.attackEntity(target.id) : false;
                    },
                    mineBlock: function(x, y, z) {
                        if (placeMod) return placeMod.mineAt(ctx, x, y, z);
                        return bridge.raw.mineBlockFace(x, y, z, "up");
                    },
                    interactBlock: function(x, y, z) {
                        bridge.raw.lookAt(x + 0.5, y + 0.5, z + 0.5, 45.0);
                        return bridge.raw.interactBlockFace(x, y, z, "up", x + 0.5, y + 0.5, z + 0.5, "main", false);
                    },
                    gesture: function(name) { bridge.raw.gesture(String(name)); },
                    say: function(msg) { bridge.raw.say(String(msg)); }
                };

                ctx.inventory = {
                    hasItem: function(f) { return requireMotor(invMod, "motor/inventory_ops").hasItem(ctx, f); },
                    countItem: function(f) { return requireMotor(invMod, "motor/inventory_ops").countItem(ctx, f); },
                    equipItem: function(f) { return requireMotor(invMod, "motor/inventory_ops").equipItem(ctx, f); },
                    equipBestFood: function() { return requireMotor(invMod, "motor/inventory_ops").equipBestFood(ctx, false); },
                    equipRangedWithAmmo: function() { return requireMotor(invMod, "motor/inventory_ops").equipRangedWithAmmo(ctx); },
                    equipBestMeleeWeapon: function() { return requireMotor(invMod, "motor/inventory_ops").equipBestMelee(ctx, false); },
                    equipBestToolFor: function(x, y, z) { return requireMotor(invMod, "motor/inventory_ops").equipBestToolFor(ctx, x, y, z, 0); },
                    equipShieldOffhand: function() { return requireMotor(invMod, "motor/inventory_ops").equipShieldOffhand(ctx); }
                };

                ctx.threats = {
                    nearest: function(maxDist) { return combatMod ? combatMod.nearestThreat(ctx, maxDist, false, null) : null; },
                    nearestVisible: function(maxDist) { return combatMod ? combatMod.nearestThreat(ctx, maxDist, true, null) : null; },
                    byType: function(sub, maxDist) { return combatMod ? combatMod.nearestThreat(ctx, maxDist, false, sub) : null; }
                };

                var worldObj = {
                    getBlockId: function(x, y, z) { return bridge.sensors.getBlockId(x, y, z); },
                    getRecipesFor: function(itemId) { return recipesApi.getFor(itemId); },
                    findNearestBlock: function(sub, radius) {
                        var arr = bridge.sensors.scanBlocks(String(sub), radius || 14, 8, 1);
                        return (arr && arr.length > 0) ? arr[0] : null;
                    },
                    findDroppedItem: function(maxDist) {
                        var rad = maxDist || 6.0;
                        var arr = bridge.sensors.scanEntities("item", rad, true, 6);
                        if (arr && arr.length > 0) {
                            for (var i = 0; i < arr.length; i++) {
                                if (Math.abs(arr[i].y - bridge.self.y) <= 2.0) return arr[i];
                            }
                        }
                        var nearArr = bridge.sensors.scanEntities("item", Math.min(rad, 4.0), false, 6);
                        if (!nearArr || nearArr.length === 0) return null;
                        for (var j = 0; j < nearArr.length; j++) {
                            if (Math.abs(nearArr[j].y - bridge.self.y) <= 2.0) return nearArr[j];
                        }
                        return null;
                    }
                };
                Object.defineProperty(worldObj, "dayTime", { enumerable: true, get: function() { return bridge.sensors.getDayTime(); } });
                Object.defineProperty(worldObj, "night", { enumerable: true, get: function() { return bridge.sensors.isNight(); } });
                Object.defineProperty(worldObj, "blockLight", {
                    enumerable: true,
                    get: function() { return bridge.sensors.getBlockLight(Math.floor(bridge.self.x), Math.floor(bridge.self.y), Math.floor(bridge.self.z)); }
                });
                ctx.world = worldObj;

                return ctx;
            }

            module.exports = { wrap: wrap };
            """;

    static final String CORE_QUERY_CONTEXT_JS = """
            function safeJsonParse(raw, fallback) {
                if (raw === null || raw === undefined) return fallback;
                var s = String(raw);
                if (!s || s === "null" || s === "undefined") return fallback;
                try { return JSON.parse(s); } catch (e) { return fallback; }
            }

            function wrap(bridge) {
                var recipesApi = {
                    getFor: function(itemId) {
                        var key = String(itemId || "").trim().toLowerCase();
                        if (!key) return [];
                        var rawJson = (bridge.sensors && typeof bridge.sensors.getRecipesForJson === "function")
                            ? bridge.sensors.getRecipesForJson(key)
                            : "[]";
                        return safeJsonParse(rawJson, []);
                    },
                    using: function(itemId, maxResults) {
                        var key = String(itemId || "").trim().toLowerCase();
                        if (!key) return [];
                        var rawJson = (bridge.sensors && typeof bridge.sensors.getRecipesUsingJson === "function")
                            ? bridge.sensors.getRecipesUsingJson(key, maxResults || 24)
                            : "[]";
                        return safeJsonParse(rawJson, []);
                    },
                    byType: function(recipeType, query, maxResults) {
                        var rt = String(recipeType || "").trim().toLowerCase();
                        var q = String(query || "").trim().toLowerCase();
                        if (!rt && !q) return [];
                        var rawJson = (bridge.sensors && typeof bridge.sensors.getRecipesByTypeJson === "function")
                            ? bridge.sensors.getRecipesByTypeJson(rt, q, maxResults || 24)
                            : "[]";
                        return safeJsonParse(rawJson, []);
                    }
                };

                var readOnlyMapApi = {
                    isProtected: function(x, y, z) {
                        return !!(bridge.map && bridge.map.isProtected(Math.floor(x), Math.floor(y), Math.floor(z)));
                    },
                    isProtectedIn: function(dim, x, y, z) {
                        return !!(bridge.map && bridge.map.isProtectedIn(String(dim || ""), Math.floor(x), Math.floor(y), Math.floor(z)));
                    },
                    getZones: function(kind) {
                        return safeJsonParse(bridge.map ? bridge.map.getZonesJson(kind ? String(kind) : "") : "[]", []);
                    },
                    getContainers: function(kind) {
                        return safeJsonParse(bridge.map ? bridge.map.getContainersJson(kind ? String(kind) : "") : "[]", []);
                    },
                    findItemInContainers: function(sub) {
                        return safeJsonParse(bridge.map ? bridge.map.findItemInContainersJson(String(sub || "")) : "[]", []);
                    },
                    getPois: function(kind, includeDepleted) {
                        return safeJsonParse(bridge.map ? bridge.map.getPoisJson(kind ? String(kind) : "", !!includeDepleted) : "[]", []);
                    },
                    getSummary: function() {
                        return safeJsonParse(bridge.map ? bridge.map.getSummaryJson() : "{}", {});
                    }
                };

                var readOnlyPeersApi = {
                    list: function() {
                        return bridge.peers ? bridge.peers.list() : [];
                    },
                    get: function(nameOrKey) {
                        return bridge.peers ? bridge.peers.get(String(nameOrKey || "")) : null;
                    }
                };

                var readOnlyQueueApi = {
                    peek: function() {
                        return (typeof __queuePeek === "function") ? safeJsonParse(__queuePeek(), null) : null;
                    },
                    list: function() {
                        return (typeof __queueList === "function") ? safeJsonParse(__queueList(), []) : [];
                    },
                    size: function() {
                        return (typeof __queueSize === "function") ? Number(__queueSize()) : 0;
                    }
                };

                var readOnlyKnowledgeApi = {
                    get: function(id) {
                        if (!bridge.state || typeof bridge.state.getKnowledgeJson !== "function") return null;
                        return safeJsonParse(bridge.state.getKnowledgeJson(String(id || "")), null);
                    },
                    query: function(q, kindOrTagOrLimit, limit) {
                        if (!bridge.state || typeof bridge.state.queryKnowledgeJson !== "function") return [];
                        var filter = "";
                        var max = 8;
                        if (typeof kindOrTagOrLimit === "number") {
                            max = kindOrTagOrLimit;
                        } else if (kindOrTagOrLimit !== undefined && kindOrTagOrLimit !== null) {
                            filter = String(kindOrTagOrLimit);
                            if (typeof limit === "number") max = limit;
                        }
                        return safeJsonParse(bridge.state.queryKnowledgeJson(String(q || ""), filter, max), []);
                    }
                };

                var readOnlyDebugApi = {
                    get: function(key, fallback) {
                        if (!bridge.state || typeof bridge.state.getDebug !== "function") return fallback;
                        var parsed = safeJsonParse(bridge.state.getDebug(String(key)), null);
                        return parsed === null ? fallback : parsed;
                    },
                    dump: function() {
                        if (!bridge.state || typeof bridge.state.dumpDebugJson !== "function") return {};
                        return safeJsonParse(bridge.state.dumpDebugJson(), {});
                    }
                };

                var readOnlyStateApi = {
                    recall: function(query, limit) {
                        if (!bridge.state || typeof bridge.state.recallJson !== "function") return { ok: false, results: [] };
                        return safeJsonParse(bridge.state.recallJson(String(query || ""), typeof limit === "number" ? Math.floor(limit) : 8), { ok: false, results: [] });
                    }
                };

                var ctx = {
                    self: bridge.self,
                    friend: bridge.friend,
                    peers: readOnlyPeersApi,
                    queue: readOnlyQueueApi,
                    sensors: bridge.sensors,
                    nav: bridge.nav,
                    recipes: recipesApi,
                    knowledge: readOnlyKnowledgeApi,
                    debug: readOnlyDebugApi,
                    map: readOnlyMapApi,
                    recall: readOnlyStateApi.recall,
                    listSkills: function() {
                        return (typeof __listSkillModules === "function") ? safeJsonParse(__listSkillModules(), []) : [];
                    },
                    listQueries: function() {
                        return (typeof __listQueryModules === "function") ? safeJsonParse(__listQueryModules(), []) : [];
                    }
                };

                Object.defineProperty(ctx, "wm", {
                    enumerable: true,
                    get: function() {
                        return safeJsonParse(bridge.state ? bridge.state.getWmJson() : "{}", {});
                    }
                });

                return ctx;
            }

            module.exports = { wrap: wrap };
            """;
}
