package com.javadiag.probe.tools;

import com.javadiag.probe.config.DiagConfig;
import com.javadiag.probe.model.ErrorCode;
import com.javadiag.probe.model.ToolEnvelope;
import com.javadiag.probe.platform.JsonCodec;
import com.javadiag.probe.platform.PathGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogToolsTest {

    @TempDir
    Path tempDir;

    @Test
    void parseWindow() {
        assertEquals(Duration.ofMinutes(15), LogTools.parseWindow("15m"));
        assertEquals(Duration.ofHours(1), LogTools.parseWindow("1h"));
    }

    @Test
    void grepAndTailRespectWhitelistAndTruncate() throws Exception {
        Path logs = tempDir.resolve("logs");
        Files.createDirectories(logs);
        Path file = logs.resolve("app.log");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            sb.append("line-").append(i).append(" ERROR boom\n");
        }
        Files.writeString(file, sb.toString());

        Map<String, String> env = Map.of(
                DiagConfig.ENV_AUTH_TOKEN, "test-auth",
                DiagConfig.ENV_REGISTRY_REGISTER_TOKEN, "test-reg",
                DiagConfig.ENV_ALLOWED_LOG_DIRS, logs.toString(),
                DiagConfig.ENV_MAX_OUTPUT_BYTES, "2048",
                DiagConfig.ENV_AUDIT_PATH, tempDir.resolve("audit.log").toString());
        DiagConfig config = DiagConfig.fromEnvironment(env);
        JsonCodec codec = JsonCodec.createDefault();
        ToolSupport support = ToolSupport.create(config, codec);
        LogTools logTools = new LogTools(support);

        ToolEnvelope tail = logTools.tailLog(Map.of("path", file.toString(), "lines", 20)).envelope();
        assertTrue(tail.ok());
        assertEquals("diag.tail_log", tail.tool());
        @SuppressWarnings("unchecked")
        List<String> tailLines = (List<String>) ((Map<?, ?>) tail.data()).get("content");
        assertTrue(tailLines.get(tailLines.size() - 1).contains("line-99"));

        ToolEnvelope grep = logTools.grepLog(Map.of(
                "path", file.toString(),
                "pattern", "ERROR",
                "maxMatches", 5)).envelope();
        assertTrue(grep.ok());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) grep.data();
        assertEquals(5, data.get("matchCount"));
        assertTrue(grep.truncated());

        Path outside = tempDir.resolve("secret.log");
        Files.writeString(outside, "nope");
        ToolEnvelope denied = logTools.tailLog(Map.of("path", outside.toString(), "lines", 10)).envelope();
        assertFalse(denied.ok());
        assertEquals(ErrorCode.PATH_NOT_ALLOWED.name(), denied.error().code());
    }

    @Test
    void pathGuardUsedByConfigDefaults() {
        PathGuard guard = new PathGuard(List.of(tempDir));
        assertTrue(guard.isUnderAllowed(tempDir.resolve("a.log")));
    }

    @Test
    void grepSinceSkipsOlderLines() throws Exception {
        Path logs = tempDir.resolve("logs");
        Files.createDirectories(logs);
        Path file = logs.resolve("since.log");
        Files.writeString(
                file,
                """
                2026-11-07 08:00:00.000 OLD line
                2026-11-07 14:00:00.000 NEW ERROR hit
                """);

        Map<String, String> env = Map.of(
                DiagConfig.ENV_AUTH_TOKEN, "test-auth",
                DiagConfig.ENV_REGISTRY_REGISTER_TOKEN, "test-reg",
                DiagConfig.ENV_ALLOWED_LOG_DIRS, logs.toString(),
                DiagConfig.ENV_AUDIT_PATH, tempDir.resolve("audit.log").toString());
        DiagConfig config = DiagConfig.fromEnvironment(env);
        LogTools logTools = new LogTools(ToolSupport.create(config, JsonCodec.createDefault()));

        ToolEnvelope grep = logTools.grepLog(Map.of(
                "path", file.toString(),
                "pattern", "ERROR",
                "since", "2026-11-07 13:00:00")).envelope();
        assertTrue(grep.ok());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) grep.data();
        assertEquals(1, data.get("matchCount"));
        assertTrue((Boolean) data.get("sinceApplied"));
    }

    @Test
    void logPathsPrefersNewestNestedLogs() throws Exception {
        Path logs = tempDir.resolve("logs");
        Path nested = logs.resolve("order");
        Files.createDirectories(nested);
        Path older = logs.resolve("old.log");
        Path newer = nested.resolve("order-service.log");
        Files.writeString(older, "old\n");
        Files.writeString(newer, "new\n");
        Files.setLastModifiedTime(older, FileTime.fromMillis(1_000_000L));
        Files.setLastModifiedTime(newer, FileTime.fromMillis(5_000_000L));

        LogTools logTools = newTools(logs);
        ToolEnvelope listed = logTools.logPaths(Map.of()).envelope();
        assertTrue(listed.ok());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> paths = (List<Map<String, Object>>) ((Map<?, ?>) listed.data()).get("paths");
        assertEquals(newer.toString(), paths.get(0).get("path"));

        ToolEnvelope filtered = logTools.logPaths(Map.of("app", "order-service")).envelope();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> only = (List<Map<String, Object>>) ((Map<?, ?>) filtered.data()).get("paths");
        assertEquals(1, only.size());
        assertEquals(newer.toString(), only.get(0).get("path"));
    }

    @Test
    void queryServiceLogFiltersLevelWindowAndKeepsStack() throws Exception {
        Path logs = tempDir.resolve("logs");
        Path nested = logs.resolve("order");
        Files.createDirectories(nested);
        Path file = nested.resolve("order-service.log");
        String recent = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").format(LocalDateTime.now());
        Files.writeString(file, """
                2020-01-01 00:00:00.000 ERROR old boom
                    at com.example.Old.m(Old.java:1)
                %s INFO hello
                %s ERROR recent boom 余额不足
                    at com.example.OrderService.pay(OrderService.java:42)
                Caused by: java.io.IOException: disk
                """.formatted(recent, recent));

        LogTools logTools = newTools(logs);
        ToolEnvelope queried = logTools.queryServiceLog(Map.of(
                "app", "order-service",
                "level", "ERROR")).envelope();
        assertTrue(queried.ok(), String.valueOf(queried.error()));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) queried.data();
        assertEquals(1, data.get("matchCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> matches = (List<Map<String, Object>>) data.get("matches");
        assertTrue(matches.get(0).get("text").toString().contains("余额不足"));
        assertEquals("ERROR", matches.get(0).get("level"));
        @SuppressWarnings("unchecked")
        List<String> context = (List<String>) matches.get(0).get("context");
        String joined = String.join("\n", context);
        assertTrue(joined.contains("OrderService.pay"));
        assertTrue(joined.contains("disk"));
        assertFalse(joined.contains("Old.m"));

        ToolEnvelope missing = logTools.queryServiceLog(Map.of()).envelope();
        assertFalse(missing.ok());
        assertEquals(ErrorCode.INVALID_ARGUMENT.name(), missing.error().code());

        Path outside = tempDir.resolve("secret.log");
        Files.writeString(outside, "ERROR secret\n");
        ToolEnvelope denied = logTools.queryServiceLog(Map.of("path", outside.toString())).envelope();
        assertFalse(denied.ok());
        assertEquals(ErrorCode.PATH_NOT_ALLOWED.name(), denied.error().code());
    }

    @Test
    void queryServiceLogReadsRotatedAndGzipTail() throws Exception {
        Path logs = tempDir.resolve("logs");
        Files.createDirectories(logs);
        Path active = logs.resolve("pay.log");
        Path rotated = logs.resolve("pay.log.1");
        String recent = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").format(LocalDateTime.now());
        Files.writeString(active, recent + " INFO still up\n");
        Files.writeString(rotated, recent + " ERROR rotated boom\n");

        LogTools logTools = newTools(logs);
        ToolEnvelope queried = logTools.queryServiceLog(Map.of(
                "path", active.toString(),
                "level", "ERROR")).envelope();
        assertTrue(queried.ok(), String.valueOf(queried.error()));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) queried.data();
        assertEquals(1, data.get("matchCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> matches = (List<Map<String, Object>>) data.get("matches");
        assertTrue(matches.get(0).get("file").toString().endsWith("pay.log.1"));

        Path gz = logs.resolve("pay-extra.log.gz");
        try (OutputStream raw = Files.newOutputStream(gz);
                GZIPOutputStream gzip = new GZIPOutputStream(raw)) {
            gzip.write((recent + " ERROR gzip 余额不足\n").getBytes(StandardCharsets.UTF_8));
        }
        ToolEnvelope fromGz = logTools.queryServiceLog(Map.of(
                "path", gz.toString(),
                "level", "ERROR")).envelope();
        assertTrue(fromGz.ok(), String.valueOf(fromGz.error()));
        @SuppressWarnings("unchecked")
        Map<String, Object> gzData = (Map<String, Object>) fromGz.data();
        assertEquals(1, gzData.get("matchCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> gzMatches = (List<Map<String, Object>>) gzData.get("matches");
        assertTrue(gzMatches.get(0).get("text").toString().contains("余额不足"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> files = (List<Map<String, Object>>) gzData.get("files");
        assertEquals(Boolean.TRUE, files.get(0).get("gzip"));
    }

    @Test
    void readTailKeepsEndOfFile() throws Exception {
        Path file = tempDir.resolve("wide.log");
        byte[] head = "HEAD-MARKER\n".getBytes(StandardCharsets.UTF_8);
        byte[] mid = "x".repeat(400).getBytes(StandardCharsets.UTF_8);
        byte[] tail = "\nTAIL-MARKER\n".getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = Files.newOutputStream(file)) {
            out.write(head);
            out.write(mid);
            out.write(tail);
        }
        LogScan.TextChunk chunk = LogScan.readTail(file, 40, Long.MAX_VALUE);
        String joined = String.join("\n", chunk.lines());
        assertTrue(joined.contains("TAIL-MARKER"));
        assertFalse(joined.contains("HEAD-MARKER"));
        assertFalse(chunk.coveredWholeFile());
    }

    @Test
    void grepHonorsLevelContextAndTail() throws Exception {
        Path logs = tempDir.resolve("logs");
        Files.createDirectories(logs);
        Path file = logs.resolve("app.log");
        Files.writeString(file, """
                INFO noise
                ERROR boom
                stack-line
                INFO later
                """);

        LogTools logTools = newTools(logs);
        ToolEnvelope grep = logTools.grepLog(Map.of(
                "path", file.toString(),
                "pattern", "boom",
                "level", "ERROR",
                "contextLines", 1,
                "fromTail", true)).envelope();
        assertTrue(grep.ok(), String.valueOf(grep.error()));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) grep.data();
        assertEquals(1, data.get("matchCount"));
        assertEquals(Boolean.TRUE, data.get("scannedFromTail"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> matches = (List<Map<String, Object>>) data.get("matches");
        @SuppressWarnings("unchecked")
        List<String> context = (List<String>) matches.get(0).get("context");
        assertEquals(List.of("stack-line"), context);
    }

    @Test
    void clusterErrorsKeepsStackAndScansLargeFilesFromTail() throws Exception {
        Path logs = tempDir.resolve("logs");
        Files.createDirectories(logs);
        Path small = logs.resolve("small.log");
        Files.writeString(small, """
                java.lang.IllegalStateException: boom
                \tat com.app.Svc.m(Svc.java:10)
                """);
        LogTools logTools = newTools(logs);
        ToolEnvelope smallResult = logTools.clusterErrors(Map.of("path", small.toString(), "window", "24h")).envelope();
        assertTrue(smallResult.ok(), String.valueOf(smallResult.error()));
        @SuppressWarnings("unchecked")
        Map<String, Object> smallData = (Map<String, Object>) smallResult.data();
        assertEquals(Boolean.FALSE, smallData.get("scannedFromTail"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> clusters = (List<Map<String, Object>>) smallData.get("clusters");
        assertEquals("java.lang.IllegalStateException", clusters.get(0).get("exceptionClass"));
        @SuppressWarnings("unchecked")
        List<String> samples = (List<String>) clusters.get(0).get("samples");
        assertTrue(samples.get(0).contains("at com.app.Svc.m"));

        Path large = logs.resolve("large.log");
        String padding = "2020-01-01 00:00:00.000 INFO ok\n";
        String recent = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").format(LocalDateTime.now());
        try (var writer = Files.newBufferedWriter(large)) {
            int written = 0;
            while (written < 1_200_000) {
                writer.write(padding);
                written += padding.length();
            }
            writer.write(recent + " ERROR java.lang.IllegalStateException: tail-only\n");
            writer.write("\tat com.app.Tail.only(Tail.java:1)\n");
        }
        ToolEnvelope largeResult = logTools.clusterErrors(Map.of("path", large.toString())).envelope();
        assertTrue(largeResult.ok(), String.valueOf(largeResult.error()));
        @SuppressWarnings("unchecked")
        Map<String, Object> largeData = (Map<String, Object>) largeResult.data();
        assertEquals(Boolean.TRUE, largeData.get("scannedFromTail"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> largeClusters = (List<Map<String, Object>>) largeData.get("clusters");
        assertTrue(largeClusters.stream().anyMatch(item ->
                "java.lang.IllegalStateException".equals(item.get("exceptionClass"))
                        && item.get("samples").toString().contains("Tail.only")));
    }

    private LogTools newTools(Path logs) {
        Map<String, String> env = Map.of(
                DiagConfig.ENV_AUTH_TOKEN, "test-auth",
                DiagConfig.ENV_REGISTRY_REGISTER_TOKEN, "test-reg",
                DiagConfig.ENV_ALLOWED_LOG_DIRS, logs.toString(),
                DiagConfig.ENV_AUDIT_PATH, tempDir.resolve("audit.log").toString());
        return new LogTools(ToolSupport.create(DiagConfig.fromEnvironment(env), JsonCodec.createDefault()));
    }
}
