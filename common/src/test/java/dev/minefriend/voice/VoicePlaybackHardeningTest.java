package dev.minefriend.voice;

import dev.minefriend.config.MineFriendConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoicePlaybackHardeningTest {

    @Test
    void paddedFrameSupplierAppendsTailSilenceAndResumesOnQueuedSpeech() {
        ConcurrentLinkedQueue<short[]> queue = new ConcurrentLinkedQueue<>();
        AtomicInteger tail = new AtomicInteger(MineFriendVoicechatPlugin.PLAYBACK_TAIL_SILENCE_FRAMES);
        AtomicInteger activeCalls = new AtomicInteger(0);
        AtomicBoolean exhausted = new AtomicBoolean(false);

        short[] realFrame = new short[960];
        realFrame[0] = 1234;
        queue.add(realFrame);

        Supplier<short[]> supplier = MineFriendVoicechatPlugin.createPaddedFrameSupplier(
                queue, tail, activeCalls::incrementAndGet, () -> exhausted.set(true));

        // 1. Real frame arrives first
        short[] first = supplier.get();
        assertNotNull(first);
        assertEquals(1234, first[0]);
        assertFalse(exhausted.get());

        // 2. Partial silence tail, then sentence #2 arrives mid-tail without exhaustion
        for (int i = 0; i < 4; i++) {
            short[] pad = supplier.get();
            assertNotNull(pad);
            assertEquals(960, pad.length);
            assertEquals(0, pad[0]);
            assertFalse(exhausted.get());
        }

        short[] nextSentence = new short[960];
        nextSentence[0] = 4321;
        queue.add(nextSentence);
        tail.set(MineFriendVoicechatPlugin.PLAYBACK_TAIL_SILENCE_FRAMES);

        short[] resumed = supplier.get();
        assertNotNull(resumed);
        assertEquals(4321, resumed[0]);
        assertFalse(exhausted.get());

        // 3. Drain all 10 tail silence frames after sentence #2, then expect null + exhausted
        for (int i = 0; i < MineFriendVoicechatPlugin.PLAYBACK_TAIL_SILENCE_FRAMES; i++) {
            short[] pad = supplier.get();
            assertNotNull(pad);
            assertEquals(960, pad.length);
            assertEquals(0, pad[0]);
            assertFalse(exhausted.get());
        }
        assertNull(supplier.get());
        assertTrue(exhausted.get());
        assertEquals(1 + 4 + 1 + MineFriendVoicechatPlugin.PLAYBACK_TAIL_SILENCE_FRAMES, activeCalls.get());
    }

    @Test
    void voiceSilenceAndMaxUtteranceDefaultsSupportLongNaturalSentences(@TempDir Path tmp) {
        MineFriendConfig cfg = MineFriendConfig.load(tmp);
        assertEquals(1200, cfg.getVoiceSilenceMs());
        assertEquals(45, cfg.getMaxUtteranceSec());
    }
}
