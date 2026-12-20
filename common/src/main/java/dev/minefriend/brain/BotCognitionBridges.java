package dev.minefriend.brain;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.minefriend.events.EventBusQueue;
import dev.minefriend.memory.AgentStateService;
import dev.minefriend.memory.ModKnowledgeService;
import dev.minefriend.memory.WorldMapService;
import dev.minefriend.server.CompanionInstance;
import dev.minefriend.server.CompanionServerPlayer;
import dev.minefriend.server.ServerCompanionManager;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Container holding persistent cognitive, spatial map, peer coordination, and event bridges
 * exposed to Rhino scripts as {@code state}, {@code map}, {@code peers}, and {@code events}.
 */
public final class BotCognitionBridges {

    private BotCognitionBridges() {}

    static void syncOpenContainerToWorldMap(BridgeTickState state) {
        if (state.readOnlyView) return;
        WorldMapService wm = state.worldMap();
        if (wm == null || state.player == null || state.level == null) return;
        if (state.player.containerMenu == null || state.player.containerMenu == state.player.inventoryMenu) {
            state.lastIndexedContainerId = -1;
            state.lastIndexedContainerHash = 0;
            return;
        }
        if (BridgeTickState.isCrafting3x3Menu(state.player.containerMenu)) {
            return;
        }
        int containerSize = 0;
        for (Slot slot : state.player.containerMenu.slots) {
            if (!(slot.container instanceof Inventory)) {
                containerSize++;
            }
        }
        if (containerSize <= 0) {
            return;
        }
        long now = System.currentTimeMillis();
        BlockPos pos = state.lastInteractedBlockPos;
        if (pos == null || (now - state.lastInteractedBlockMs >= 120_000L
                && state.player.containerMenu.containerId != state.lastIndexedContainerId)) {
            return;
        }
        String kind = state.lastInteractedBlockKind != null && !state.lastInteractedBlockKind.isBlank()
                ? state.lastInteractedBlockKind
                : (state.level.isLoaded(pos) ? BridgeTickState.blockId(state.level.getBlockState(pos).getBlock()) : "container");

        LinkedHashMap<String, Integer> items = new LinkedHashMap<>();
        for (Slot slot : state.player.containerMenu.slots) {
            if (slot.container instanceof Inventory) continue;
            ItemStack st = slot.getItem();
            if (!st.isEmpty()) {
                items.merge(BridgeTickState.itemId(st), st.getCount(), Integer::sum);
            }
        }
        int hash = Objects.hash(pos, kind, items);
        if (state.player.containerMenu.containerId != state.lastIndexedContainerId || hash != state.lastIndexedContainerHash) {
            wm.recordContainer(state.currentDimension(), pos.getX(), pos.getY(), pos.getZ(), kind, items, true, true);
            state.lastIndexedContainerId = state.player.containerMenu.containerId;
            state.lastIndexedContainerHash = hash;
        }
    }

    public static final class StateBridgeApi {
        private final BridgeTickState state;

        StateBridgeApi(BridgeTickState state) {
            this.state = state;
        }

        public String getWmJson() {
            AgentStateService st = state.agentState();
            return st != null ? st.getWmJsonString() : "{}";
        }

        public long getWmVersion() {
            AgentStateService st = state.agentState();
            return st != null ? st.getWmVersion() : -1L;
        }

        public void setIntentionJson(String json) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.setIntentionFromJson(json);
        }

        public void patchIntentionStatus(String status, String reason) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.patchIntentionStatus(status, reason);
        }

        public void patchDrivesJson(String json) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.patchDrivesFromJson(json);
        }

        public void setFriendStateJson(String json) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.setFriendStateFromJson(json);
        }

        public void patchMoodJson(String json) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.patchMoodFromJson(json, false);
        }

        public void patchRelationshipJson(String json) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.patchRelationshipFromJson(json, false);
        }

        public void patchRelationshipForJson(String playerName, String json) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.patchRelationshipFromJson(json, playerName, false);
        }

        public void patchTemperamentJson(String json) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.patchTemperamentFromJson(json, false);
        }

        public String getTemperamentJson() {
            AgentStateService st = state.agentState();
            return st != null ? BridgeTickState.COMPACT_GSON.toJson(st.getTemperamentCopy()) : "{}";
        }

        public long getSeenBlocksTotal() {
            AgentStateService st = state.agentState();
            return st != null ? st.getSeenBlocksTotalCount() : 0L;
        }

        public String getLastNovelBlock() {
            AgentStateService st = state.agentState();
            return st != null ? st.getLastNovelBlockId() : "";
        }

        public long getLastNovelBlockAtMs() {
            AgentStateService st = state.agentState();
            return st != null ? st.getLastNovelBlockAtMs() : 0L;
        }

        public String getSkillStatsSummaryJson() {
            JsBrainEngine jb = state.jsBrain();
            return jb != null ? jb.getSkillStatsSummaryJson() : "{}";
        }

        public String getTaskSourceHistoryJson() {
            JsBrainEngine jb = state.jsBrain();
            return jb != null ? jb.getTaskSourceHistoryJson() : "{}";
        }

        public String getScratch(String key) {
            AgentStateService st = state.agentState();
            return st != null ? st.getScratchValue(key) : "null";
        }

        public void setScratch(String key, String jsonVal) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.setScratchValue(key, jsonVal);
        }

        public void setScratchWithTtl(String key, String jsonVal, int ttlSec) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.setScratchValue(key, jsonVal, ttlSec);
        }

        public void setDebug(String key, String jsonVal) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.setDebugValue(key, jsonVal);
        }

        public String getDebug(String key) {
            AgentStateService st = state.agentState();
            return st != null ? st.getDebugValue(key) : "null";
        }

        public void clearDebug() {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null) st.clearDebug();
        }

        public String dumpDebugJson() {
            AgentStateService st = state.agentState();
            return st != null ? st.dumpDebugJson() : "{}";
        }

        public String recallJson(String query, int limit) {
            double x = state.player != null ? state.player.getX() : Double.NaN;
            double y = state.player != null ? state.player.getY() : 64.0;
            double z = state.player != null ? state.player.getZ() : Double.NaN;
            String dim = state.currentDimension();
            JsBrainEngine jb = state.jsBrain();
            JsonObject res = dev.minefriend.memory.MemoryRecallService.recall(
                    query,
                    limit,
                    null,
                    dev.minefriend.memory.MemoryRecallService.JS_MAX_BYTES,
                    2L,
                    JsSandboxRuntime::isCurrentDeadlineExceeded,
                    dim, x, y, z,
                    state.agentState(),
                    state.worldMap(),
                    state.modKnowledge(),
                    jb != null ? jb.getSkillCatalogService() : null,
                    false // strictly non-blocking on 20Hz JS tick!
            );
            return BridgeTickState.COMPACT_GSON.toJson(res);
        }

        public void pushStm(String kind, String text) {
            if (state.readOnlyView) return;
            AgentStateService st = state.agentState();
            if (st != null && state.player != null) {
                st.pushStm(kind, text, state.player.getX(), state.player.getY(), state.player.getZ());
            }
        }

        public String triggerSpatialRecall(String hints) {
            if (state.readOnlyView) return "[]";
            AgentStateService st = state.agentState();
            if (st == null || state.player == null || state.level == null) return "[]";
            return st.updateSpatialAndContextRecallJson(
                    state.level.dimension().location().toString(),
                    state.player.getX(), state.player.getY(), state.player.getZ(),
                    hints
            );
        }

        public String getKnowledgeJson(String id) {
            ModKnowledgeService mk = state.modKnowledge();
            if (mk == null) return "null";
            JsonObject entry = mk.get(id);
            return entry != null ? BridgeTickState.COMPACT_GSON.toJson(entry) : "null";
        }

        public String queryKnowledgeJson(String query, String kindOrTag, int limit) {
            ModKnowledgeService mk = state.modKnowledge();
            if (mk == null) return "[]";
            return BridgeTickState.COMPACT_GSON.toJson(mk.query(query, kindOrTag, limit, JsSandboxRuntime::isCurrentDeadlineExceeded));
        }
    }

    public static final class MapBridgeApi {
        private final BridgeTickState state;

        MapBridgeApi(BridgeTickState state) {
            this.state = state;
        }

        public boolean isProtected(int x, int y, int z) {
            return isProtectedIn("", x, y, z);
        }

        public boolean isProtectedIn(String dim, int x, int y, int z) {
            WorldMapService wm = state.worldMap();
            if (wm == null) return false;
            String effDim = (dim == null || dim.isBlank()) ? state.currentDimension() : dim.trim();
            return wm.isProtected(effDim, x, y, z);
        }

        public String getZonesJson(String kind) {
            WorldMapService wm = state.worldMap();
            return wm != null ? wm.getZonesJson(state.currentDimension(), kind) : "[]";
        }

        public boolean upsertZoneJson(String json) {
            WorldMapService wm = state.worldMap();
            return wm != null && wm.upsertZoneFromJson(json, state.currentDimension());
        }

        public boolean removeZone(String id) {
            WorldMapService wm = state.worldMap();
            return wm != null && wm.removeZone(id);
        }

        public String getContainersJson(String kind) {
            WorldMapService wm = state.worldMap();
            return wm != null ? wm.getContainersJson(state.currentDimension(), kind) : "[]";
        }

        public String findItemInContainersJson(String itemSubstr) {
            WorldMapService wm = state.worldMap();
            return wm != null ? wm.findItemInContainersJson(itemSubstr, state.currentDimension()) : "[]";
        }

        public boolean recordContainerJson(String json) {
            WorldMapService wm = state.worldMap();
            return wm != null && wm.recordContainerFromJson(json, state.currentDimension());
        }

        public boolean removeContainer(String dim, int x, int y, int z) {
            WorldMapService wm = state.worldMap();
            if (wm == null) return false;
            String effDim = (dim == null || dim.isBlank()) ? state.currentDimension() : dim.trim();
            return wm.removeContainer(effDim, x, y, z);
        }

        public String getPoisJson(String kind, boolean includeDepleted) {
            WorldMapService wm = state.worldMap();
            return wm != null ? wm.getPoisJson(kind, state.currentDimension(), includeDepleted) : "[]";
        }

        public boolean upsertPoiJson(String json) {
            WorldMapService wm = state.worldMap();
            return wm != null && wm.upsertPoiFromJson(json, state.currentDimension());
        }

        public boolean removePoi(String id) {
            WorldMapService wm = state.worldMap();
            return wm != null && wm.removePoi(id);
        }

        public String getSummaryJson() {
            WorldMapService wm = state.worldMap();
            return wm != null ? BridgeTickState.COMPACT_GSON.toJson(wm.readSummaryJson()) : "{}";
        }
    }

    public static final class PeersApi {
        private final BridgeTickState state;

        PeersApi(BridgeTickState state) {
            this.state = state;
        }

        public BotHardwareBridge.PeerView[] list() {
            if (state.runtime == null) return new BotHardwareBridge.PeerView[0];
            ServerCompanionManager mgr = state.runtime.getServerCompanionManager();
            if (mgr == null) return new BotHardwareBridge.PeerView[0];

            CompanionInstance selfInst = state.player != null ? mgr.findByEntityUuid(state.player.getUUID()) : null;
            List<BotHardwareBridge.PeerView> views = new ArrayList<>();
            for (CompanionInstance other : mgr.getLoadedCompanions()) {
                if (selfInst != null && other.getKey().equals(selfInst.getKey())) continue;
                if (!other.isJoinedInSession()) continue;

                CompanionServerPlayer otherBot = other.getCompanion();
                boolean alive = other.hasLivingCompanion() && otherBot != null && !otherBot.isRemoved();
                String dim = alive ? otherBot.serverLevel().dimension().location().toString() : "unknown";
                boolean sameDim = alive && state.level != null && otherBot.serverLevel() == state.level;
                double dist = (sameDim && state.player != null) ? state.player.distanceTo(otherBot) : Double.MAX_VALUE;
                double px = alive ? otherBot.getX() : 0.0;
                double py = alive ? otherBot.getY() : 0.0;
                double pz = alive ? otherBot.getZ() : 0.0;
                float hp = alive ? otherBot.getHealth() : 0.0f;
                float maxHp = alive ? otherBot.getMaxHealth() : 20.0f;
                int food = alive ? otherBot.getFoodData().getFoodLevel() : 0;
                boolean sleeping = alive && otherBot.isSleeping();
                String mainHand = alive ? BridgeTickState.itemId(otherBot.getMainHandItem()) : "minecraft:air";

                views.add(new BotHardwareBridge.PeerView(
                        other.getKey(),
                        other.getCurrentIdentityName(),
                        dim,
                        sameDim,
                        alive,
                        sleeping,
                        dist == Double.MAX_VALUE ? -1.0 : Math.round(dist * 10.0) / 10.0,
                        px, py, pz,
                        hp, maxHp, food,
                        other.getJsBrain().getActiveBehaviorName(),
                        other.getJsBrain().getActiveBranchName(),
                        other.getAgentState().getActiveGoalText(),
                        mainHand
                ));
            }
            views.sort((a, b) -> {
                if (a.sameDimension != b.sameDimension) return a.sameDimension ? -1 : 1;
                double da = a.distance < 0 ? Double.MAX_VALUE : a.distance;
                double db = b.distance < 0 ? Double.MAX_VALUE : b.distance;
                return Double.compare(da, db);
            });
            return views.toArray(new BotHardwareBridge.PeerView[0]);
        }

        public BotHardwareBridge.PeerView get(String nameOrKey) {
            if (nameOrKey == null || nameOrKey.isBlank()) return null;
            String needle = nameOrKey.trim().toLowerCase(Locale.ROOT);
            for (BotHardwareBridge.PeerView pv : list()) {
                if (pv.key.equalsIgnoreCase(needle) || pv.name.equalsIgnoreCase(needle)) {
                    return pv;
                }
            }
            return null;
        }

        public boolean sendMessage(String toNameOrKey, String text, String payloadJson) {
            if (state.readOnlyView || state.runtime == null || state.player == null
                    || toNameOrKey == null || toNameOrKey.isBlank()) {
                return false;
            }
            String cleanTo = toNameOrKey.trim();
            String cleanText = text != null ? text.trim() : "";
            String cleanPayload = payloadJson != null ? payloadJson.trim() : "";
            if (cleanText.isEmpty() && cleanPayload.isEmpty()) {
                return false;
            }

            long now = System.currentTimeMillis();
            if (state.peerMsgCooldowns.size() > 64) {
                state.peerMsgCooldowns.clear();
            }
            String targetKey = "to:" + cleanTo.toLowerCase(Locale.ROOT);
            Long targetUntil = state.peerMsgCooldowns.get(targetKey);
            if (targetUntil != null && now < targetUntil) {
                return false;
            }
            String dupKey = "dup:" + cleanTo.toLowerCase(Locale.ROOT) + "|" + cleanText + "|" + cleanPayload;
            Long dupUntil = state.peerMsgCooldowns.get(dupKey);
            if (dupUntil != null && now < dupUntil) {
                return false;
            }

            CompanionInstance sender = state.runtime.getServerCompanionManager().findByEntityUuid(state.player.getUUID());
            if (sender == null) {
                return false;
            }
            JsonObject payloadObj = null;
            if (!cleanPayload.isEmpty()) {
                try {
                    var el = JsonParser.parseString(cleanPayload);
                    if (el.isJsonObject()) {
                        payloadObj = el.getAsJsonObject();
                    } else {
                        payloadObj = new JsonObject();
                        payloadObj.add("value", el);
                    }
                } catch (Exception e) {
                    payloadObj = new JsonObject();
                    payloadObj.addProperty("raw", cleanPayload);
                }
            }

            try {
                List<String> delivered = state.runtime.dispatchPeerMessage(sender, cleanTo, cleanText, payloadObj);
                if (!delivered.isEmpty()) {
                    state.peerMsgCooldowns.put(targetKey, now + 250L);
                    state.peerMsgCooldowns.put(dupKey, now + 2000L);
                    return true;
                }
                return false;
            } catch (Exception e) {
                return false;
            }
        }
    }

    public static final class EventsApi {
        private final BridgeTickState state;

        EventsApi(BridgeTickState state) {
            this.state = state;
        }

        public void logActivity(String message) {
            EventBusQueue eb = state.eventBus();
            if (eb != null) eb.logActivity(message);
        }

        public void logPassiveActivity(String message) {
            EventBusQueue eb = state.eventBus();
            if (eb != null) eb.logPassiveActivity(message);
        }

        public BotHardwareBridge.RepeatedActivityView getRepeatedActivity() {
            EventBusQueue eb = state.eventBus();
            if (eb == null) return new BotHardwareBridge.RepeatedActivityView("", 0, 0L);
            var snap = eb.getRepeatedActivitySnapshot();
            return new BotHardwareBridge.RepeatedActivityView(snap.text(), snap.count(), snap.ageMs());
        }

        public void clearRepeatedActivity() {
            EventBusQueue eb = state.eventBus();
            if (eb != null) eb.clearRepeatedActivity();
        }

        public boolean hasActiveWaiter() {
            EventBusQueue eb = state.eventBus();
            return eb != null && eb.hasActiveWaiter();
        }

        public boolean hadActiveWaiterWithin(int windowSec) {
            EventBusQueue eb = state.eventBus();
            return eb != null && eb.hadActiveWaiterWithin(Math.max(0, windowSec) * 1000L);
        }

        public void notifyOnce(String key, String summary, int cooldownSec) {
            publishCognitive("behavior_notice", key, summary, null, cooldownSec);
        }

        public boolean publishCognitive(String eventType, String key, String summary, String dataJson, int cooldownSec) {
            EventBusQueue eb = state.eventBus();
            if (eb == null) return false;
            long now = System.currentTimeMillis();
            String cooldownKey = eventType + ":" + key;
            Long until = state.notifyCooldowns.get(cooldownKey);
            if (until != null && now < until) return false;
            if (state.notifyCooldowns.size() > 256) {
                state.notifyCooldowns.entrySet().removeIf(e -> e.getValue() <= now);
                if (state.notifyCooldowns.size() > 256) {
                    state.notifyCooldowns.clear();
                }
            }
            state.notifyCooldowns.put(cooldownKey, now + Math.max(5, cooldownSec) * 1000L);

            JsonObject d = new JsonObject();
            if (dataJson != null && !dataJson.isBlank()) {
                try {
                    d = JsonParser.parseString(dataJson).getAsJsonObject();
                } catch (Exception e) {
                    d.addProperty("detail_raw", dataJson);
                }
            }
            if (!d.has("key") && key != null) d.addProperty("key", key);
            if (!d.has("detail") && summary != null) d.addProperty("detail", summary);
            eb.publish(eventType, summary, d);
            return true;
        }

        public void setLastOutcomeJson(String json) {
            if (json == null || json.isBlank()) {
                state.lastOutcomeJson = "";
                state.lastOutcomeAtMs = 0L;
                return;
            }
            String clean = json.trim();
            state.lastOutcomeJson = clean.length() > 2048 ? clean.substring(0, 2048) : clean;
            state.lastOutcomeAtMs = System.currentTimeMillis();
        }

        public String consumeLastOutcomeJson(long maxAgeMs) {
            String cur = state.lastOutcomeJson;
            long ts = state.lastOutcomeAtMs;
            if (cur == null || cur.isEmpty()) return "";
            long age = Math.max(0L, System.currentTimeMillis() - ts);
            state.lastOutcomeJson = "";
            state.lastOutcomeAtMs = 0L;
            return (maxAgeMs <= 0 || age <= maxAgeMs) ? cur : "";
        }

        public String getActionTelemetryJson() {
            BotHardwareBridge.ActionTelemetrySnapshot snap = state.snapshotActionTelemetry();
            JsonObject out = new JsonObject();
            JsonObject brokenObj = new JsonObject();
            for (Map.Entry<String, Long> e : snap.blocksBroken().entrySet()) {
                brokenObj.addProperty(e.getKey(), e.getValue());
            }
            JsonObject placedObj = new JsonObject();
            for (Map.Entry<String, Long> e : snap.blocksPlaced().entrySet()) {
                placedObj.addProperty(e.getKey(), e.getValue());
            }
            JsonArray notableArr = new JsonArray();
            long cutoff = System.currentTimeMillis() - 600_000L;
            List<BotHardwareBridge.PlacedNotableBlock> list = snap.recentNotablePlacements();
            int start = Math.max(0, list.size() - 12);
            for (int i = start; i < list.size(); i++) {
                BotHardwareBridge.PlacedNotableBlock nb = list.get(i);
                if (nb.timestampMs() < cutoff) continue;
                JsonObject o = new JsonObject();
                o.addProperty("id", nb.blockId());
                o.addProperty("x", nb.x());
                o.addProperty("y", nb.y());
                o.addProperty("z", nb.z());
                o.addProperty("timestampMs", nb.timestampMs());
                notableArr.add(o);
            }
            out.add("blocks_broken_total", brokenObj);
            out.add("blocks_placed_total", placedObj);
            out.add("recent_notable_placements", notableArr);
            out.addProperty("total_path_distance", Math.round(snap.totalPathDistance() * 10.0) / 10.0);
            out.addProperty("jump_events", snap.jumpEvents());
            out.addProperty("water_ticks", snap.waterTicks());
            out.addProperty("air_ticks", snap.airTicks());
            out.addProperty("active_task_age_sec", Math.round(snap.activeTaskAgeSec() * 10.0) / 10.0);
            return BridgeTickState.COMPACT_GSON.toJson(out);
        }
    }
}
