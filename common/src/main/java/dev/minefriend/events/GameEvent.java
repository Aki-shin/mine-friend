package dev.minefriend.events;

import com.google.gson.JsonObject;

import java.time.Instant;

public final class GameEvent {
    private final long id;
    private final String type;
    private final String summary;
    private final String timestamp;
    private final JsonObject data;
    private final String audioBase64;
    private final String audioMimeType;

    public GameEvent(long id, String type, String summary, JsonObject data, String audioBase64, String audioMimeType) {
        this(id, type, summary, Instant.now().toString(), data, audioBase64, audioMimeType);
    }

    private GameEvent(long id, String type, String summary, String timestamp, JsonObject data, String audioBase64, String audioMimeType) {
        this.id = id;
        this.type = type;
        this.summary = summary;
        this.timestamp = timestamp;
        this.data = data != null ? data : new JsonObject();
        this.audioBase64 = audioBase64;
        this.audioMimeType = audioMimeType;
    }

    public GameEvent withoutInlineAudio() {
        if (!hasAudio()) return this;
        return new GameEvent(this.id, this.type, this.summary, this.timestamp, this.data, null, null);
    }

    public long getId() {
        return id;
    }

    public String getType() {
        return type;
    }

    public String getSummary() {
        return summary;
    }

    public String getTimestamp() {
        return timestamp;
    }

    public JsonObject getData() {
        return data;
    }

    public String getAudioBase64() {
        return audioBase64;
    }

    public String getAudioMimeType() {
        return audioMimeType;
    }

    public boolean hasAudio() {
        return audioBase64 != null && !audioBase64.isEmpty();
    }

    public JsonObject toJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("id", id);
        obj.addProperty("type", type);
        obj.addProperty("timestamp", timestamp);
        obj.addProperty("summary", summary);
        obj.add("data", data);
        obj.addProperty("has_audio", hasAudio());
        return obj;
    }
}
