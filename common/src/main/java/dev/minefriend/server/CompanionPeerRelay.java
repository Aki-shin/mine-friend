package dev.minefriend.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.minefriend.MineFriendRuntime;
import net.minecraft.core.registries.BuiltInRegistries;

import java.util.ArrayList;
import java.util.List;

/**
 * Coordinates peer status discovery, global chat fanout, 3D voice transcripts,
 * and structured direct {@code peer_message} routing across loaded companions.
 */
public final class CompanionPeerRelay {

    private CompanionPeerRelay() {}

    public static JsonArray buildNearbyCompanionsJson(
            MineFriendRuntime runtime,
            ServerCompanionManager serverCompanionManager,
            CompanionInstance selfTarget
    ) {
        JsonArray peers = new JsonArray();
        CompanionServerPlayer selfBot = (selfTarget != null && selfTarget.hasLivingCompanion())
                ? selfTarget.getCompanion() : null;
        for (CompanionInstance other : serverCompanionManager.getLoadedCompanions()) {
            if (selfTarget != null && other.getKey().equals(selfTarget.getKey())) continue;
            if (!other.isJoinedInSession()) continue;

            JsonObject p = new JsonObject();
            p.addProperty("companion_key", other.getKey());
            p.addProperty("name", other.getCurrentIdentityName());
            p.addProperty("alive", other.hasLivingCompanion());
            p.addProperty("awaiting_respawn", other.isAwaitingRespawn());
            p.addProperty("active_behavior", other.getJsBrain().getActiveBehaviorName());
            p.addProperty("active_branch", other.getJsBrain().getActiveBranchName());
            p.addProperty("active_goal", other.getAgentState().getActiveGoalText());
            p.addProperty("overhead_status", other.resolveOverheadStatus(runtime.isCompanionSpeaking(other)).text());

            CompanionServerPlayer otherBot = other.getCompanion();
            if (otherBot != null && !otherBot.isRemoved()) {
                boolean sameDim = selfBot == null || selfBot.serverLevel() == otherBot.serverLevel();
                p.addProperty("dimension", otherBot.serverLevel().dimension().location().toString());
                p.addProperty("same_dimension", sameDim);
                if (selfBot != null && sameDim) {
                    p.addProperty("distance", Math.round(selfBot.distanceTo(otherBot) * 10.0) / 10.0);
                }
                JsonObject pos = new JsonObject();
                pos.addProperty("x", Math.round(otherBot.getX() * 10.0) / 10.0);
                pos.addProperty("y", Math.round(otherBot.getY() * 10.0) / 10.0);
                pos.addProperty("z", Math.round(otherBot.getZ() * 10.0) / 10.0);
                p.add("pos", pos);
                p.addProperty("health", Math.round(otherBot.getHealth() * 10.0) / 10.0);
                p.addProperty("max_health", Math.round(otherBot.getMaxHealth() * 10.0) / 10.0);
                p.addProperty("food", otherBot.getFoodData().getFoodLevel());
                p.addProperty("sleeping", otherBot.isSleeping());
                p.addProperty("main_hand", BuiltInRegistries.ITEM.getKey(otherBot.getMainHandItem().getItem()).toString());
            } else {
                p.addProperty("same_dimension", false);
                p.addProperty("sleeping", false);
            }
            peers.add(p);
        }
        return peers;
    }

    public static void dispatchCompanionChatToPeers(
            ServerCompanionManager serverCompanionManager,
            CompanionInstance sender,
            CompanionServerPlayer senderBot,
            String text
    ) {
        if (text == null || text.isBlank()) return;
        String cleanText = text.trim();
        String speakerName = sender != null
                ? sender.getCurrentIdentityName()
                : (senderBot != null ? senderBot.getGameProfile().getName() : "Companion");
        String senderKey = sender != null ? sender.getKey() : "";
        String dim = (senderBot != null && !senderBot.isRemoved())
                ? senderBot.serverLevel().dimension().location().toString()
                : "minecraft:overworld";

        for (CompanionInstance peer : serverCompanionManager.getLoadedCompanions()) {
            if (sender != null && peer.getKey().equals(sender.getKey())) continue;
            if (!peer.isJoinedInSession()) continue;
            CompanionServerPlayer peerBot = peer.getCompanion();

            JsonObject data = new JsonObject();
            data.addProperty("sender", speakerName);
            data.addProperty("sender_key", senderKey);
            data.addProperty("sender_type", "companion");
            data.addProperty("text", cleanText);
            data.addProperty("dimension", dim);
            if (senderBot != null && !senderBot.isRemoved()
                    && peerBot != null && !peerBot.isRemoved()
                    && peerBot.serverLevel() == senderBot.serverLevel()) {
                data.addProperty("distance", Math.round(peerBot.distanceTo(senderBot) * 10.0) / 10.0);
            }
            peer.getEventBus().publish("chat_message", speakerName + ": " + cleanText, data);
            peer.getAgentState().pushStm("chat_in", speakerName + ": " + cleanText,
                    peerBot != null ? peerBot.getX() : 0.0,
                    peerBot != null ? peerBot.getY() : 0.0,
                    peerBot != null ? peerBot.getZ() : 0.0);
        }
    }

    public static List<String> dispatchPeerSpeechToNearbyPeers(
            ServerCompanionManager serverCompanionManager,
            CompanionInstance sender,
            CompanionServerPlayer senderBot,
            String voiceText,
            boolean voiceAudioPlayed
    ) {
        List<String> delivered = new ArrayList<>();
        if (sender == null || senderBot == null || senderBot.isRemoved() || voiceText == null || voiceText.isBlank()) {
            return delivered;
        }
        String cleanVoice = voiceText.trim();
        String speakerName = sender.getCurrentIdentityName();
        String dim = senderBot.serverLevel().dimension().location().toString();

        for (CompanionInstance peer : serverCompanionManager.getLoadedCompanions()) {
            if (peer.getKey().equals(sender.getKey())) continue;
            if (!peer.isJoinedInSession()) continue;

            CompanionServerPlayer peerBot = peer.getCompanion();
            double dist = 0.0;
            if (peerBot != null && !peerBot.isRemoved() && !peerBot.isDeadOrDying()) {
                if (peerBot.serverLevel() != senderBot.serverLevel()) continue;
                dist = peerBot.distanceTo(senderBot);
                double maxHear = Math.max(4.0, peer.getConfig().getVoiceHearDistance());
                if (dist > maxHear) continue;
            } else if (!peer.isAwaitingRespawn()) {
                continue;
            }

            JsonObject data = new JsonObject();
            data.addProperty("speaker", speakerName);
            data.addProperty("speaker_key", sender.getKey());
            data.addProperty("text", cleanVoice);
            data.addProperty("dimension", dim);
            if (peerBot != null && !peerBot.isRemoved()) {
                data.addProperty("distance", Math.round(dist * 10.0) / 10.0);
            }
            JsonObject pos = new JsonObject();
            pos.addProperty("x", Math.round(senderBot.getX() * 10.0) / 10.0);
            pos.addProperty("y", Math.round(senderBot.getY() * 10.0) / 10.0);
            pos.addProperty("z", Math.round(senderBot.getZ() * 10.0) / 10.0);
            data.add("pos", pos);
            data.addProperty("voice_audio_played", voiceAudioPlayed);

            peer.getEventBus().publish("peer_speech", speakerName + " said nearby: " + cleanVoice, data);
            peer.getAgentState().pushStm("peer_speech", speakerName + " (nearby): " + cleanVoice,
                    peerBot != null ? peerBot.getX() : 0.0,
                    peerBot != null ? peerBot.getY() : 0.0,
                    peerBot != null ? peerBot.getZ() : 0.0);
            delivered.add(peer.getCurrentIdentityName());
        }
        return delivered;
    }

    public static List<String> dispatchPeerMessage(
            ServerCompanionManager serverCompanionManager,
            CompanionInstance sender,
            String rawTo,
            String text,
            JsonObject payloadOrNull
    ) {
        if (sender == null) {
            throw new IllegalArgumentException("Sender companion is required for peer messaging.");
        }
        if (rawTo == null || rawTo.isBlank()) {
            throw new IllegalArgumentException("Target companion 'to' cannot be blank.");
        }
        String trimmedTo = rawTo.trim();
        String cleanText = text != null ? text.trim() : "";

        List<CompanionInstance> recipients = new ArrayList<>();
        if ("all".equalsIgnoreCase(trimmedTo)) {
            for (CompanionInstance inst : serverCompanionManager.getLoadedCompanions()) {
                if (!inst.getKey().equals(sender.getKey()) && inst.isJoinedInSession()) {
                    recipients.add(inst);
                }
            }
        } else {
            CompanionInstance resolved = serverCompanionManager.getExistingCompanion(trimmedTo);
            if (resolved == null) {
                String normalized = ServerCompanionManager.normalizeKey(trimmedTo);
                for (CompanionInstance inst : serverCompanionManager.getLoadedCompanions()) {
                    if (inst.getKey().equals(normalized) || inst.getCurrentIdentityName().equalsIgnoreCase(trimmedTo)) {
                        resolved = inst;
                        break;
                    }
                }
            }
            if (resolved == null) {
                throw new IllegalArgumentException("Unknown target companion: '" + trimmedTo + "'");
            }
            if (resolved.getKey().equals(sender.getKey())) {
                throw new IllegalArgumentException("Cannot send direct peer_message to self ('" + trimmedTo + "').");
            }
            recipients.add(resolved);
        }

        String senderName = sender.getCurrentIdentityName();
        CompanionServerPlayer senderBot = sender.hasLivingCompanion() ? sender.getCompanion() : null;
        String senderDim = (senderBot != null && !senderBot.isRemoved())
                ? senderBot.serverLevel().dimension().location().toString()
                : "minecraft:overworld";
        String summaryBody = !cleanText.isEmpty()
                ? cleanText
                : (payloadOrNull != null ? payloadOrNull.toString() : "(ping)");

        List<String> delivered = new ArrayList<>();
        for (CompanionInstance peer : recipients) {
            CompanionServerPlayer peerBot = peer.hasLivingCompanion() ? peer.getCompanion() : null;
            JsonObject data = new JsonObject();
            data.addProperty("sender", senderName);
            data.addProperty("sender_key", sender.getKey());
            data.addProperty("to", trimmedTo);
            data.addProperty("text", cleanText);
            data.addProperty("dimension", senderDim);
            if (senderBot != null && !senderBot.isRemoved()
                    && peerBot != null && !peerBot.isRemoved()
                    && peerBot.serverLevel() == senderBot.serverLevel()) {
                data.addProperty("distance", Math.round(peerBot.distanceTo(senderBot) * 10.0) / 10.0);
            }
            if (payloadOrNull != null) {
                data.add("payload", payloadOrNull.deepCopy());
            }

            peer.getEventBus().publish("peer_message", senderName + " -> " + peer.getCurrentIdentityName() + ": " + summaryBody, data);
            peer.getAgentState().pushStm("peer_msg_in", senderName + ": " + summaryBody,
                    peerBot != null ? peerBot.getX() : 0.0,
                    peerBot != null ? peerBot.getY() : 0.0,
                    peerBot != null ? peerBot.getZ() : 0.0);
            delivered.add(peer.getCurrentIdentityName());
        }

        double bx = senderBot != null ? senderBot.getX() : 0.0;
        double by = senderBot != null ? senderBot.getY() : 0.0;
        double bz = senderBot != null ? senderBot.getZ() : 0.0;
        sender.getEventBus().logActivity("Messaged " + trimmedTo + ": " + summaryBody);
        sender.getAgentState().pushStm("peer_msg_out", senderName + " -> " + trimmedTo + ": " + summaryBody, bx, by, bz);
        return delivered;
    }
}
