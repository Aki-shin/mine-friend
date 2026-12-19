package dev.minefriend.tts;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TtsHardeningTest {

    private static byte[] makeWav(int sampleRate, int channels, int bitsPerSample, int frames) {
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int blockAlign = channels * (bitsPerSample / 8);
        int dataSize = frames * blockAlign;
        ByteBuffer bb = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(36 + dataSize);
        bb.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        bb.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(16);
        bb.putShort((short) 1);
        bb.putShort((short) channels);
        bb.putInt(sampleRate);
        bb.putInt(byteRate);
        bb.putShort((short) blockAlign);
        bb.putShort((short) bitsPerSample);
        bb.put("data".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(dataSize);
        for (int i = 0; i < dataSize / 2; i++) {
            bb.putShort((short) (i % 1000));
        }
        return bb.array();
    }

    @Test
    void wavDecoderResamplesValidAndRejectsMaliciousHeaders() {
        byte[] valid16k = makeWav(16000, 1, 16, 1600); // 100ms
        short[] resampled = WavAudioUtils.decodeWavToPcm48kMono(valid16k, 1.0f);
        assertEquals(4800, resampled.length);

        assertThrows(IllegalArgumentException.class,
                () -> WavAudioUtils.decodeWavToPcm48kMono(makeWav(1, 1, 16, 100), 1.0f));
        assertThrows(IllegalArgumentException.class,
                () -> WavAudioUtils.decodeWavToPcm48kMono(makeWav(500000, 1, 16, 100), 1.0f));
        assertThrows(IllegalArgumentException.class,
                () -> WavAudioUtils.decodeWavToPcm48kMono(makeWav(16000, 16, 16, 10), 1.0f));

        byte[] tooLongPcm = new byte[48000 * 2 * 121];
        assertThrows(IllegalArgumentException.class,
                () -> WavAudioUtils.resampleRawPcm16MonoTo48k(tooLongPcm, 48000, 1.0f));
    }

    @Test
    void synthesizerSanitizesAndSplitterChunksSentences() {
        String dirty = "\u0000--exec\u0007\nhello   world!";
        String clean = TtsSynthesizer.sanitizeSpeechText(dirty);
        assertFalse(clean.contains("\0"));
        assertFalse(clean.contains("\u0007"));
        assertEquals("--exec hello world!", clean);

        String longInput = "a".repeat(5000);
        assertEquals(TtsSynthesizer.MAX_TEXT_CHARS, TtsSynthesizer.sanitizeSpeechText(longInput).length());

        List<String> parts = WavAudioUtils.splitSentences("First complete sentence! Second complete sentence?");
        assertEquals(2, parts.size());
    }

    @Test
    void wavDecoderRejectsLowRateOversizedBeforeFullAllocation() {
        // 484,000 samples @ 4000 Hz = 121 seconds -> >120s @ 48 kHz; rejected immediately with 0 OOM risk
        byte[] lowRateOversized = makeWav(4000, 1, 8, 4000 * 121);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> WavAudioUtils.decodeWavToPcm48kMono(lowRateOversized, 1.0f));
        assertTrue(ex.getMessage().contains("120s limit"));
    }

    @Test
    void overlayConfigMergeAnd64KbCapAndSecretRedaction(@TempDir Path rootWs) throws Exception {
        Files.createDirectories(rootWs.resolve("tts"));
        Files.writeString(rootWs.resolve("tts/config.json"),
                "{\"provider\":\"http_openai\",\"httpUrl\":\"http://127.0.0.1:8880/v1/audio/speech\",\"voice\":\"alloy\",\"distance\":64}",
                StandardCharsets.UTF_8);

        Path compWs = rootWs.resolve("companions/nova");
        Files.createDirectories(compWs.resolve("tts"));
        Files.writeString(compWs.resolve("tts/config.json"),
                "{\"voice\":\"onyx\"}",
                StandardCharsets.UTF_8);

        TtsConfig merged = TtsConfig.loadOrDefault(compWs);
        assertEquals("http_openai", merged.normalizedProvider());
        assertEquals("onyx", merged.voice);
        assertEquals(64.0f, merged.distance);

        // Secret redaction
        String rawErr = "HTTP 401 Authorization: Bearer sk-secret-12345 on https://api.example/x?key=mysecretkey";
        String redacted = MineFriendTtsAddon.redactSecrets(rawErr);
        assertFalse(redacted.contains("sk-secret-12345"));
        assertFalse(redacted.contains("mysecretkey"));

        // > 64 KB companion config is ignored safely
        Files.writeString(compWs.resolve("tts/config.json"), "{\"voice\":\"" + "x".repeat(70_000) + "\"}", StandardCharsets.UTF_8);
        TtsConfig afterOversized = TtsConfig.loadOrDefault(compWs);
        assertEquals("alloy", afterOversized.voice);
    }

    @Test
    void httpSynthesizerValidatesUrlsBlocksRedirectsAndBreaksOnOverflow(@TempDir Path tmp) throws Exception {
        TtsSynthesizer synth = new TtsSynthesizer();

        TtsConfig badScheme = new TtsConfig();
        badScheme.provider = "http_openai";
        badScheme.httpUrl = "file:///etc/passwd";
        assertThrows(IllegalArgumentException.class, () -> synth.synthesizeToPcm48k("hello", badScheme, tmp));

        TtsConfig badUserInfo = new TtsConfig();
        badUserInfo.provider = "http_openai";
        badUserInfo.httpUrl = "http://user:pass@127.0.0.1:8880/v1/audio/speech";
        assertThrows(IllegalArgumentException.class, () -> synth.synthesizeToPcm48k("hello", badUserInfo, tmp));

        AtomicInteger redirectHits = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/redirect", ex -> {
            ex.getResponseHeaders().set("Location", "/target");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/target", ex -> {
            redirectHits.incrementAndGet();
            ex.sendResponseHeaders(200, 0);
            ex.close();
        });
        server.createContext("/overflow", ex -> {
            ex.sendResponseHeaders(200, 0);
            byte[] chunk = new byte[64 * 1024];
            try (var os = ex.getResponseBody()) {
                for (int i = 0; i < 600; i++) { // up to ~38 MB if not broken early
                    os.write(chunk);
                }
            } catch (Exception ignored) {
                // Expected once client closes socket cleanly at 16 MB limit
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();

            TtsConfig redirCfg = new TtsConfig();
            redirCfg.provider = "http_openai";
            redirCfg.httpUrl = "http://127.0.0.1:" + port + "/redirect";
            assertThrows(IllegalStateException.class, () -> synth.synthesizeToPcm48k("hello", redirCfg, tmp));
            assertEquals(0, redirectHits.get(), "HttpClient must never follow redirects");

            TtsConfig ovCfg = new TtsConfig();
            ovCfg.provider = "http_openai";
            ovCfg.httpUrl = "http://127.0.0.1:" + port + "/overflow";
            IllegalStateException ovEx = assertThrows(IllegalStateException.class,
                    () -> synth.synthesizeToPcm48k("hello", ovCfg, tmp));
            assertTrue(ovEx.getMessage().contains("exceeded"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void wavChunkStepOverflowBreaksCleanlyAndConfigBaseDirAndRedactionWork(@TempDir Path tmp) throws Exception {
        // 1. Craft RIFF/WAVE stream with malicious chunkSize = Integer.MAX_VALUE - 9 right at pos=12
        ByteBuffer bogusWav = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        bogusWav.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        bogusWav.putInt(24);
        bogusWav.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        bogusWav.put("JUNK".getBytes(StandardCharsets.US_ASCII));
        bogusWav.putInt(Integer.MAX_VALUE - 9);
        bogusWav.putInt(0);
        // Must throw IllegalArgumentException (missing fmt), never StringIndexOutOfBoundsException from int overflow
        assertThrows(IllegalArgumentException.class,
                () -> WavAudioUtils.decodeWavToPcm48kMono(bogusWav.array(), 1.0f));

        // 2. Partial companion override inheriting shared command uses shared workspace as command base dir
        Path sharedTtsDir = tmp.resolve("tts");
        Path compWs = tmp.resolve("companions/vex");
        Path compTtsDir = compWs.resolve("tts");
        Files.createDirectories(sharedTtsDir);
        Files.createDirectories(compTtsDir);
        Files.writeString(sharedTtsDir.resolve("config.json"),
                "{\"provider\":\"command\",\"command\":[\"piper/piper.exe\",\"--output-raw\"]}",
                StandardCharsets.UTF_8);
        Files.writeString(compTtsDir.resolve("config.json"),
                "{\"volume\":1.5}",
                StandardCharsets.UTF_8);
        assertEquals(tmp.toAbsolutePath().normalize(), TtsConfig.resolveCommandBaseDir(compWs));

        // Explicit companion command override switches command base dir to the companion workspace
        Files.writeString(compTtsDir.resolve("config.json"),
                "{\"command\":[\"local-piper.exe\"]}",
                StandardCharsets.UTF_8);
        assertEquals(compWs.toAbsolutePath().normalize(), TtsConfig.resolveCommandBaseDir(compWs));

        // 3. Redaction strips x-api-key, case-insensitive query secrets, and literal resolved key
        String rawErr = "POST https://tts.local/v1?apiKey=qSecret99 failed with header x-api-key: hdrSec42 and literal My-Real-Key-01";
        String redacted = MineFriendTtsAddon.redactSecrets(rawErr, "My-Real-Key-01");
        assertFalse(redacted.contains("qSecret99"));
        assertFalse(redacted.contains("hdrSec42"));
        assertFalse(redacted.contains("My-Real-Key-01"));

        // 4. Default TtsConfig queues follow-up speech cleanly instead of cutting off previous sentences mid-word
        assertFalse(new TtsConfig().interruptOnNewSpeech);
        assertTrue(new TtsConfig().normalizeNumerals);
    }

    @Test
    void russianNumeralNormalizationHandlesNumbersAndSkipsTechnicalTokens(@TempDir Path tmp) throws Exception {
        assertEquals("ноль", RussianNumeralNormalizer.normalize("0"));
        assertEquals("один", RussianNumeralNormalizer.normalize("1"));
        assertEquals("два", RussianNumeralNormalizer.normalize("2"));
        assertEquals("одиннадцать", RussianNumeralNormalizer.normalize("11"));
        assertEquals("двадцать один", RussianNumeralNormalizer.normalize("21"));
        assertEquals("Осталось шестьдесят четыре.", RussianNumeralNormalizer.normalize("Осталось 64."));
        assertEquals("минус пятнадцать", RussianNumeralNormalizer.normalize("-15"));
        assertEquals("одна тысяча", RussianNumeralNormalizer.normalize("1000"));
        assertEquals("две тысячи один", RussianNumeralNormalizer.normalize("2001"));
        assertEquals("один миллион", RussianNumeralNormalizer.normalize("1000000"));

        assertEquals("три целых пять десятых", RussianNumeralNormalizer.normalize("3.5"));
        assertEquals("одна целая одна десятая", RussianNumeralNormalizer.normalize("1.1"));
        assertEquals("две целых пять сотых", RussianNumeralNormalizer.normalize("2.05"));
        assertEquals("ноль целых двадцать пять сотых", RussianNumeralNormalizer.normalize("0,25"));

        assertEquals("один процент", RussianNumeralNormalizer.normalize("1%"));
        assertEquals("два процента", RussianNumeralNormalizer.normalize("2%"));
        assertEquals("пятьдесят процентов", RussianNumeralNormalizer.normalize("50%"));
        assertEquals("одна целая пять десятых процента", RussianNumeralNormalizer.normalize("1.5%"));

        String tech = "Версия 1.21.1, v3.5.0, x64, pcm16_22050, 127.0.0.1, gpt-4, 07, 1000000000";
        assertEquals(tech, RussianNumeralNormalizer.normalize(tech));

        TtsConfig enCfg = new TtsConfig();
        enCfg.voice = "en_US-lessac-medium";
        assertEquals("Found 64 blocks at 12.5%", TtsSynthesizer.prepareSpeechText("Found 64 blocks at 12.5%", enCfg));

        TtsConfig ruCfg = new TtsConfig();
        ruCfg.voice = "ru_RU-ruslan-medium";
        assertEquals("Взяла шестьдесят четыре блока", TtsSynthesizer.prepareSpeechText("Взяла 64 блока", ruCfg));
        assertEquals("шестьдесят четыре", TtsSynthesizer.prepareSpeechText("64", ruCfg));

        ruCfg.normalizeNumerals = false;
        assertEquals("Взяла 64 блока", TtsSynthesizer.prepareSpeechText("Взяла 64 блока", ruCfg));

        Path cfgDir = tmp.resolve("tts");
        Files.createDirectories(cfgDir);
        Files.writeString(cfgDir.resolve("config.json"), "{\"provider\":\"command\",\"voice\":\"ru_RU-ruslan-medium\"}", StandardCharsets.UTF_8);
        TtsConfig loaded = TtsConfig.loadOrDefault(tmp);
        assertTrue(loaded.normalizeNumerals);
        assertFalse(loaded.allowRemoteHttp);
    }

    @Test
    void remoteHttpRestrictionAndSafeEnvExpansion(@TempDir Path tmp) throws Exception {
        TtsConfig.ensureDefaultsUnpacked(tmp);
        String readme = Files.readString(tmp.resolve("tts/README.md"), StandardCharsets.UTF_8);
        assertFalse(readme.contains("OPENAI_API_KEY"));
        assertFalse(readme.contains("gpt-4o-mini-tts"));

        // Non-loopback rejected when allowRemoteHttp=false
        assertThrows(IllegalArgumentException.class,
                () -> TtsSynthesizer.validateHttpUrl("https://api.example.com/v1/audio/speech", false));
        assertEquals("api.example.com",
                TtsSynthesizer.validateHttpUrl("https://api.example.com/v1/audio/speech", true).getHost());
        assertEquals("127.0.0.1",
                TtsSynthesizer.validateHttpUrl("http://127.0.0.1:8880/v1/audio/speech", false).getHost());

        // Non-MINEFRIEND_TTS_* env lookup blocked unless allowRemoteHttp=true
        TtsConfig restricted = new TtsConfig();
        restricted.allowRemoteHttp = false;
        restricted.apiKey = "env:PATH";
        assertEquals("", restricted.resolvedApiKey());

        TtsConfig optedIn = new TtsConfig();
        optedIn.allowRemoteHttp = true;
        optedIn.apiKey = "env:PATH";
        assertFalse(optedIn.resolvedApiKey().isEmpty());
    }
}
