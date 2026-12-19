package dev.minefriend.tts;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java WAV/PCM decoder, linear 48 kHz mono resampler (Simple Voice Chat format),
 * and sentence splitter for low-latency streaming playback.
 */
public final class WavAudioUtils {

    public static final int TARGET_SAMPLE_RATE = 48000;
    public static final int MIN_SAMPLE_RATE = 4_000;
    public static final int MAX_SAMPLE_RATE = 192_000;
    public static final int MIN_CHANNELS = 1;
    public static final int MAX_CHANNELS = 8;
    public static final int MAX_OUTPUT_SAMPLES = TARGET_SAMPLE_RATE * 120;

    private WavAudioUtils() {}

    /**
     * Splits text into natural sentences so sentence #1 begins playing in 3D while sentence #2 synthesizes.
     */
    public static List<String> splitSentences(String rawText) {
        List<String> out = new ArrayList<>();
        if (rawText == null || rawText.isBlank()) return out;
        String cleaned = rawText.replaceAll("\\s+", " ").trim();
        if (cleaned.isEmpty()) return out;

        StringBuilder cur = new StringBuilder();
        int n = cleaned.length();
        for (int i = 0; i < n; i++) {
            char c = cleaned.charAt(i);
            cur.append(c);
            boolean isTerm = (c == '.' || c == '!' || c == '?' || c == '…' || c == ';');
            boolean nextIsEndOrSpace = (i + 1 >= n) || Character.isWhitespace(cleaned.charAt(i + 1));
            if (isTerm && nextIsEndOrSpace && cur.length() >= 12) {
                String seg = cur.toString().trim();
                if (!seg.isEmpty()) out.add(seg);
                cur.setLength(0);
            } else if (cur.length() >= 220 && Character.isWhitespace(c)) {
                String seg = cur.toString().trim();
                if (!seg.isEmpty()) out.add(seg);
                cur.setLength(0);
            }
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) {
            out.add(tail);
        }
        return out;
    }

    /**
     * Decodes a standard RIFF/WAVE PCM buffer (8-bit or 16-bit, mono or stereo, any sample rate)
     * and resamples to 48 kHz signed 16-bit mono PCM for Simple Voice Chat.
     */
    public static short[] decodeWavToPcm48kMono(byte[] wavBytes, float volume) {
        if (wavBytes == null || wavBytes.length < 44) {
            throw new IllegalArgumentException("WAV data too short (" + (wavBytes == null ? 0 : wavBytes.length) + " bytes)");
        }
        String riff = new String(wavBytes, 0, 4, StandardCharsets.US_ASCII);
        String wave = new String(wavBytes, 8, 4, StandardCharsets.US_ASCII);
        if (!"RIFF".equals(riff) || !"WAVE".equals(wave)) {
            throw new IllegalArgumentException("Not a valid RIFF/WAVE stream");
        }

        ByteBuffer bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN);
        int audioFormat = -1;
        int channels = 1;
        int sampleRate = 0;
        int bitsPerSample = 16;
        int dataOffset = -1;
        int dataLength = 0;

        int pos = 12;
        while (pos + 8 <= wavBytes.length) {
            String chunkId = new String(wavBytes, pos, 4, StandardCharsets.US_ASCII);
            int chunkSize = bb.getInt(pos + 4);
            int chunkDataStart = pos + 8;

            if ("fmt ".equals(chunkId) && chunkDataStart + 16 <= wavBytes.length) {
                audioFormat = bb.getShort(chunkDataStart) & 0xFFFF;
                channels = bb.getShort(chunkDataStart + 2) & 0xFFFF;
                sampleRate = bb.getInt(chunkDataStart + 4);
                bitsPerSample = bb.getShort(chunkDataStart + 14) & 0xFFFF;
            } else if ("data".equals(chunkId)) {
                dataOffset = chunkDataStart;
                // Handle streaming WAVs where chunkSize is 0xFFFFFFFF or exceeds remaining bytes
                int remaining = wavBytes.length - chunkDataStart;
                dataLength = (chunkSize <= 0 || chunkSize > remaining) ? remaining : chunkSize;
                break;
            }

            if (chunkSize < 0) break;
            long nextPos = (long) pos + 8L + (long) chunkSize + (chunkSize & 1);
            if (nextPos <= pos || nextPos > wavBytes.length) break;
            pos = (int) nextPos;
        }

        if (audioFormat != 1) {
            throw new IllegalArgumentException("Unsupported WAV audioFormat=" + audioFormat + " (only uncompressed PCM=1 is supported)");
        }
        if (sampleRate < MIN_SAMPLE_RATE || sampleRate > MAX_SAMPLE_RATE) {
            throw new IllegalArgumentException("Unsupported WAV sampleRate=" + sampleRate + " (must be " + MIN_SAMPLE_RATE + ".." + MAX_SAMPLE_RATE + ")");
        }
        if (channels < MIN_CHANNELS || channels > MAX_CHANNELS) {
            throw new IllegalArgumentException("Unsupported WAV channels=" + channels + " (must be " + MIN_CHANNELS + ".." + MAX_CHANNELS + ")");
        }
        if (dataOffset < 0 || dataLength <= 0) {
            throw new IllegalArgumentException("Incomplete WAV header (rate=" + sampleRate + ", ch=" + channels + ", dataLen=" + dataLength + ")");
        }

        int bytesPerSample = bitsPerSample / 8;
        if (bytesPerSample != 1 && bytesPerSample != 2) {
            throw new IllegalArgumentException("Unsupported WAV bitsPerSample=" + bitsPerSample);
        }
        int frameBytes = bytesPerSample * channels;
        int frameCount = dataLength / frameBytes;
        long expectedOutLen = sampleRate == TARGET_SAMPLE_RATE
                ? frameCount
                : Math.max(1L, Math.round(frameCount / ((double) sampleRate / (double) TARGET_SAMPLE_RATE)));
        if (frameCount > 0 && expectedOutLen > MAX_OUTPUT_SAMPLES) {
            throw new IllegalArgumentException("WAV audio exceeds 120s limit (" + expectedOutLen + " samples)");
        }

        float[] mono = extractMonoFloats(wavBytes, dataOffset, dataLength, channels, bitsPerSample);
        return resampleFloatsTo48k(mono, sampleRate, volume);
    }

    /**
     * Converts raw little-endian 16-bit mono PCM (e.g. Piper `--output-raw`) to 48 kHz mono short[].
     */
    public static short[] resampleRawPcm16MonoTo48k(byte[] rawLe16, int srcSampleRate, float volume) {
        if (rawLe16 == null || rawLe16.length < 2) {
            return new short[0];
        }
        if (srcSampleRate < MIN_SAMPLE_RATE || srcSampleRate > MAX_SAMPLE_RATE) {
            throw new IllegalArgumentException("Unsupported PCM sampleRate=" + srcSampleRate + " (must be " + MIN_SAMPLE_RATE + ".." + MAX_SAMPLE_RATE + ")");
        }
        int frameCount = rawLe16.length / 2;
        long expectedOutLen = srcSampleRate == TARGET_SAMPLE_RATE
                ? frameCount
                : Math.max(1L, Math.round(frameCount / ((double) srcSampleRate / (double) TARGET_SAMPLE_RATE)));
        if (frameCount > 0 && expectedOutLen > MAX_OUTPUT_SAMPLES) {
            throw new IllegalArgumentException("PCM audio exceeds 120s limit (" + expectedOutLen + " samples)");
        }
        float[] mono = extractMonoFloats(rawLe16, 0, rawLe16.length, 1, 16);
        return resampleFloatsTo48k(mono, srcSampleRate, volume);
    }

    private static float[] extractMonoFloats(byte[] bytes, int offset, int length, int channels, int bitsPerSample) {
        int bytesPerSample = bitsPerSample / 8;
        if (bytesPerSample != 1 && bytesPerSample != 2) {
            throw new IllegalArgumentException("Unsupported WAV bitsPerSample=" + bitsPerSample);
        }
        int frameBytes = bytesPerSample * channels;
        int frameCount = length / frameBytes;
        float[] mono = new float[frameCount];

        for (int f = 0; f < frameCount; f++) {
            float sum = 0.0f;
            int framePos = offset + f * frameBytes;
            for (int c = 0; c < channels; c++) {
                int sPos = framePos + c * bytesPerSample;
                if (bytesPerSample == 2) {
                    int lo = bytes[sPos] & 0xFF;
                    int hi = bytes[sPos + 1];
                    short sample = (short) ((hi << 8) | lo);
                    sum += sample / 32768.0f;
                } else {
                    int u8 = bytes[sPos] & 0xFF;
                    sum += (u8 - 128) / 128.0f;
                }
            }
            mono[f] = sum / channels;
        }
        return mono;
    }

    private static short[] resampleFloatsTo48k(float[] src, int srcRate, float volume) {
        if (src.length == 0) return new short[0];
        if (srcRate < MIN_SAMPLE_RATE || srcRate > MAX_SAMPLE_RATE) {
            throw new IllegalArgumentException("Unsupported sampleRate=" + srcRate);
        }
        if (srcRate == TARGET_SAMPLE_RATE) {
            if (src.length > MAX_OUTPUT_SAMPLES) {
                throw new IllegalArgumentException("Audio exceeds 120s limit (" + src.length + " samples)");
            }
            short[] out = new short[src.length];
            for (int i = 0; i < src.length; i++) {
                out[i] = floatToPcm16(src[i] * volume);
            }
            return out;
        }

        double ratio = (double) srcRate / (double) TARGET_SAMPLE_RATE;
        long expectedOutLen = Math.max(1L, Math.round(src.length / ratio));
        if (expectedOutLen > MAX_OUTPUT_SAMPLES) {
            throw new IllegalArgumentException("Resampled audio exceeds 120s limit (" + expectedOutLen + " samples)");
        }
        int outLen = (int) expectedOutLen;
        short[] out = new short[outLen];
        int maxIdx = src.length - 1;
        for (int i = 0; i < outLen; i++) {
            double srcPos = i * ratio;
            int idx0 = (int) srcPos;
            if (idx0 >= maxIdx) {
                out[i] = floatToPcm16(src[maxIdx] * volume);
            } else {
                float frac = (float) (srcPos - idx0);
                float interpolated = src[idx0] + (src[idx0 + 1] - src[idx0]) * frac;
                out[i] = floatToPcm16(interpolated * volume);
            }
        }
        return out;
    }

    private static short floatToPcm16(float sample) {
        float clamped = Math.max(-1.0f, Math.min(1.0f, sample));
        int scaled = Math.round(clamped * 32767.0f);
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, scaled));
    }
}
