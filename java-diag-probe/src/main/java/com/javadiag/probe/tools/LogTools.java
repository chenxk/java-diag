package com.javadiag.probe.tools;

import com.javadiag.probe.model.ErrorCode;
import com.javadiag.probe.platform.DiagException;
import com.javadiag.probe.platform.LogTimestampParser;
import com.javadiag.probe.process.JavaProcessInfo;
import com.javadiag.probe.tools.ToolSupport.ToolResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class LogTools {

    public static final String LOG_PATHS = "diag.log_paths";
    public static final String TAIL_LOG = "diag.tail_log";
    public static final String GREP_LOG = "diag.grep_log";
    public static final String CLUSTER_ERRORS = "diag.cluster_errors";
    public static final String QUERY_SERVICE_LOG = "diag.query_service_log";

    private static final Pattern EXCEPTION_PATTERN = Pattern.compile(
            "([a-zA-Z_][\\w.$]*(?:Exception|Error|Throwable))(?::\\s*(.*))?");

    private final ToolSupport support;

    public LogTools(ToolSupport support) {
        this.support = support;
    }

    public ToolEnvelopeHolder logPaths(Map<String, Object> args) {
        return wrap(LOG_PATHS, args, a -> {
            String app = support.optString(a, "app");
            Long pid = null;
            if (a.get("pid") != null) {
                pid = support.requirePid(a);
            }

            List<Map<String, Object>> candidates = new ArrayList<>();
            for (LogScan.Discovered found : LogScan.discover(support.pathGuard(), app, 50)) {
                candidates.add(found.toMap());
            }

            List<Map<String, Object>> inferred = new ArrayList<>();
            if (pid != null) {
                support.processService().lookup(pid).ifPresent(info -> inferred.addAll(inferLogPathsFromCmdline(info)));
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("pid", pid);
            data.put("app", app);
            data.put("paths", candidates);
            data.put("inferredFromPid", inferred);
            data.put("note", "Newest logs within 3 directory levels under allowedLogDirs; inferredFromPid from JVM cmdline");
            return ToolResult.of(data);
        });
    }

    public ToolEnvelopeHolder tailLog(Map<String, Object> args) {
        return wrap(TAIL_LOG, args, a -> {
            String pathArg = support.optString(a, "path");
            int lines = support.optInt(a, "lines", 100, 1, 500);
            boolean follow = support.optBoolean(a, "follow", false);
            if (follow) {
                throw new DiagException(ErrorCode.INVALID_ARGUMENT, "follow=true is not supported in P0");
            }
            Path path = support.pathGuard().resolveAllowed(pathArg);
            if (!Files.isRegularFile(path)) {
                throw new DiagException(ErrorCode.INVALID_ARGUMENT, "path is not a regular file: " + path);
            }

            List<String> tail = readLastLines(path, lines, support.config().maxOutputBytes());
            boolean truncated = false;
            String joined = String.join("\n", tail);
            byte[] bytes = joined.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > support.config().maxOutputBytes()) {
                truncated = true;
                joined = com.javadiag.probe.platform.ProcessRunner.truncateUtf8(
                        joined, support.config().maxOutputBytes());
                tail = List.of(joined.split("\n", -1));
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("path", path.toString());
            data.put("lines", tail.size());
            data.put("content", tail);
            return ToolResult.of(data, truncated);
        });
    }

    public ToolEnvelopeHolder grepLog(Map<String, Object> args) {
        return wrap(GREP_LOG, args, a -> {
            String pathArg = support.optString(a, "path");
            String patternText = support.optString(a, "pattern");
            if (patternText == null || patternText.isBlank()) {
                throw new DiagException(ErrorCode.INVALID_ARGUMENT, "pattern is required");
            }
            int maxMatches = support.optInt(a, "maxMatches", 50, 1, 200);
            int contextLines = support.optInt(a, "contextLines", 0, 0, 20);
            boolean fromTail = support.optBoolean(a, "fromTail", false);
            String level = support.optString(a, "level");
            int minRank = LogScan.requiredMinRank(level);
            String since = support.optString(a, "since");
            Instant sinceInstant = LogTimestampParser.parseSince(since);

            Path path = support.pathGuard().resolveAllowed(pathArg);
            if (!Files.isRegularFile(path)) {
                throw new DiagException(ErrorCode.INVALID_ARGUMENT, "path is not a regular file: " + path);
            }

            Pattern pattern;
            try {
                pattern = Pattern.compile(patternText);
            } catch (Exception ex) {
                throw new DiagException(ErrorCode.INVALID_ARGUMENT, "invalid regex pattern: " + ex.getMessage());
            }

            long deadline = System.currentTimeMillis() + Math.min(10_000L, support.config().toolTimeoutMs());
            int maxBytes = support.config().maxOutputBytes();
            long budget = fromTail
                    ? Math.min(LogScan.QUERY_TAIL_CAP_BYTES, Math.max(512L * 1024L, maxBytes * 8L))
                    : maxBytes * 8L;
            LogScan.TextChunk chunk = fromTail
                    ? LogScan.readTail(path, budget, deadline)
                    : LogScan.readForward(path, budget, deadline);
            if (chunk.timedOut()) {
                throw new DiagException(ErrorCode.TIMEOUT, "grep_log timed out after 10s");
            }

            List<Map<String, Object>> matches = new ArrayList<>();
            boolean truncated = chunk.truncatedScan();
            Map<String, Object> open = null;
            int contextRemaining = 0;
            List<String> lines = chunk.lines();
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                boolean inContext = open != null && contextRemaining > 0;
                Instant lineTs = LogTimestampParser.parseLineTimestamp(line);
                if (sinceInstant != null && lineTs != null && lineTs.isBefore(sinceInstant)) {
                    if (inContext) {
                        open = null;
                        contextRemaining = 0;
                    }
                    continue;
                }
                boolean matched = pattern.matcher(line).find() && LogScan.levelAllows(line, minRank);
                if (matched) {
                    if (matches.size() >= maxMatches) {
                        truncated = true;
                        break;
                    }
                    Map<String, Object> hit = new LinkedHashMap<>();
                    hit.put("line", i + 1);
                    hit.put("text", truncateLine(line, 2000));
                    if (contextLines > 0) {
                        hit.put("context", new ArrayList<String>());
                    }
                    matches.add(hit);
                    open = hit;
                    contextRemaining = contextLines;
                } else if (inContext) {
                    @SuppressWarnings("unchecked")
                    List<String> ctx = (List<String>) open.get("context");
                    ctx.add(truncateLine(line, 2000));
                    contextRemaining--;
                }
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("path", path.toString());
            data.put("pattern", patternText);
            data.put("level", level);
            data.put("since", since);
            data.put("sinceApplied", sinceInstant != null);
            data.put("scannedFromTail", fromTail);
            data.put("lineNumbering", fromTail && !chunk.coveredWholeFile() ? "tail" : "file");
            data.put("matchCount", matches.size());
            data.put("matches", matches);
            return ToolResult.of(data, truncated);
        });
    }

    public ToolEnvelopeHolder clusterErrors(Map<String, Object> args) {
        return wrap(CLUSTER_ERRORS, args, a -> {
            String pathArg = support.optString(a, "path");
            String window = support.optString(a, "window");
            String since = support.optString(a, "since");
            Instant sinceInstant = LogTimestampParser.parseSince(since);
            Instant cutoff;
            boolean sinceApplied;
            if (sinceInstant != null) {
                cutoff = sinceInstant;
                sinceApplied = true;
                if (window == null || window.isBlank()) {
                    window = null;
                }
            } else {
                if (window == null || window.isBlank()) {
                    window = "15m";
                }
                cutoff = Instant.now().minus(parseWindow(window));
                sinceApplied = false;
            }

            Path path = support.pathGuard().resolveAllowed(pathArg);
            if (!Files.isRegularFile(path)) {
                throw new DiagException(ErrorCode.INVALID_ARGUMENT, "path is not a regular file: " + path);
            }

            long deadline = System.currentTimeMillis() + Math.min(10_000L, support.config().toolTimeoutMs());
            long size;
            try {
                size = Files.size(path);
            } catch (IOException ex) {
                throw new DiagException(ErrorCode.INTERNAL, "cannot stat file: " + ex.getMessage(), ex);
            }
            boolean scannedFromTail = LogScan.isGzip(path) || size > LogScan.CLUSTER_TAIL_MIN_BYTES;
            LogScan.TextChunk chunk = scannedFromTail
                    ? LogScan.readTail(path, LogScan.CLUSTER_TAIL_BYTES, deadline)
                    : LogScan.readForward(path, Math.max(size, 1L), deadline);
            boolean truncated = chunk.truncatedScan() || chunk.timedOut();
            List<String> lines = chunk.lines();
            Map<String, ClusterBucket> buckets = new HashMap<>();
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                Instant lineTs = LogTimestampParser.parseLineTimestamp(line);
                if (lineTs != null && lineTs.isBefore(cutoff)) {
                    continue;
                }
                Matcher matcher = EXCEPTION_PATTERN.matcher(line);
                if (matcher.find()) {
                    String type = matcher.group(1);
                    String message = matcher.group(2) == null ? "" : matcher.group(2).trim();
                    String key = type + "|" + normalizeMessage(message);
                    ClusterBucket bucket = buckets.computeIfAbsent(key, k -> new ClusterBucket(type, message));
                    bucket.count++;
                    if (bucket.samples.size() < 3) {
                        bucket.samples.add(exceptionSample(lines, i));
                    }
                }
            }

            List<Map<String, Object>> top = buckets.values().stream()
                    .sorted(Comparator.comparingInt((ClusterBucket b) -> b.count).reversed())
                    .limit(20)
                    .map(ClusterBucket::toMap)
                    .collect(Collectors.toList());

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("path", path.toString());
            data.put("window", window);
            data.put("since", since);
            data.put("sinceApplied", sinceApplied);
            data.put("scannedLines", lines.size());
            data.put("scannedFromTail", scannedFromTail);
            data.put("clusters", top);
            return ToolResult.of(data, truncated);
        });
    }

    static List<String> readLastLines(Path path, int lines, int maxBytes) {
        long budget = Math.min(
                LogScan.QUERY_TAIL_CAP_BYTES,
                Math.max((long) Math.max(maxBytes, 1), lines * 256L));
        LogScan.TextChunk chunk = LogScan.readTail(path, budget, Long.MAX_VALUE);
        List<String> all = chunk.lines();
        if (all.size() <= lines) {
            return new ArrayList<>(all);
        }
        return new ArrayList<>(all.subList(all.size() - lines, all.size()));
    }

    private static String exceptionSample(List<String> lines, int index) {
        StringBuilder sample = new StringBuilder(truncateLine(lines.get(index), 500));
        for (int j = 1; j <= 4 && index + j < lines.size(); j++) {
            String next = lines.get(index + j);
            if (!LogScan.isStackFrame(next)) {
                break;
            }
            if (sample.length() >= 800) {
                break;
            }
            sample.append('\n').append(truncateLine(next.stripTrailing(), 200));
        }
        String text = sample.toString();
        if (text.length() > 800) {
            return text.substring(0, 800) + "...";
        }
        return text;
    }

    static Duration parseWindow(String window) {
        String w = window.trim().toLowerCase(Locale.ROOT);
        try {
            if (w.endsWith("m")) {
                return Duration.ofMinutes(Long.parseLong(w.substring(0, w.length() - 1)));
            }
            if (w.endsWith("h")) {
                return Duration.ofHours(Long.parseLong(w.substring(0, w.length() - 1)));
            }
            if (w.endsWith("s")) {
                return Duration.ofSeconds(Long.parseLong(w.substring(0, w.length() - 1)));
            }
            return Duration.ofMinutes(Long.parseLong(w));
        } catch (NumberFormatException ex) {
            throw new DiagException(ErrorCode.INVALID_ARGUMENT, "invalid window: " + window);
        }
    }

    public ToolEnvelopeHolder queryServiceLog(Map<String, Object> args) {
        return wrap(QUERY_SERVICE_LOG, args, a -> {
            String app = blankToNull(support.optString(a, "app"));
            String pathArg = blankToNull(support.optString(a, "path"));
            boolean hasPid = a.get("pid") != null;
            if (app == null && pathArg == null && !hasPid) {
                throw new DiagException(ErrorCode.INVALID_ARGUMENT, "app, pid, or path is required");
            }
            Long pid = hasPid ? support.requirePid(a) : null;
            int maxMatches = support.optInt(a, "maxMatches", 30, 1, 100);
            int contextLines = support.optInt(a, "contextLines", 12, 0, 40);
            int maxFiles = support.optInt(a, "maxFiles", 3, 1, 8);
            boolean includeRotated = support.optBoolean(a, "includeRotated", true);
            String level = support.optString(a, "level");
            int minRank = LogScan.requiredMinRank(level);
            String patternText = blankToNull(support.optString(a, "pattern"));
            Pattern pattern = compileOptionalPattern(patternText);
            String since = support.optString(a, "since");
            String window = support.optString(a, "window");
            Instant sinceInstant = LogTimestampParser.parseSince(since);
            Instant cutoff;
            boolean sinceApplied;
            if (sinceInstant != null) {
                cutoff = sinceInstant;
                sinceApplied = true;
            } else if (window != null && "all".equalsIgnoreCase(window.trim())) {
                window = "all";
                cutoff = null;
                sinceApplied = false;
            } else {
                if (window == null || window.isBlank()) {
                    window = "15m";
                }
                cutoff = Instant.now().minus(parseWindow(window));
                sinceApplied = false;
            }

            String appFilter = app;
            if (appFilter == null && pathArg == null && pid != null) {
                appFilter = support.processService().lookup(pid)
                        .map(info -> simpleLogToken(info.mainClassOrJar()))
                        .orElse(null);
            }
            List<PickedLog> picked = selectLogFiles(pathArg, pid, appFilter, includeRotated, maxFiles);

            List<Path> scanOrder = new ArrayList<>();
            for (PickedLog item : picked) {
                scanOrder.add(item.path);
            }
            scanOrder.sort(Comparator.comparingLong(LogTools::mtime));

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("pid", pid);
            data.put("app", app);
            data.put("appFilter", appFilter);
            data.put("pattern", patternText);
            data.put("level", level);
            data.put("window", window);
            data.put("since", since);
            data.put("sinceApplied", sinceApplied);
            data.put("cutoffEpochMs", cutoff == null ? null : cutoff.toEpochMilli());
            data.put("includeRotated", includeRotated);

            if (scanOrder.isEmpty()) {
                data.put("files", List.of());
                data.put("matchCount", 0);
                data.put("matches", List.of());
                data.put("note", "No log files matched app/pid/path under allowedLogDirs");
                return ToolResult.of(data);
            }

            long deadline = System.currentTimeMillis() + Math.min(10_000L, support.config().toolTimeoutMs());
            long tailBytes = Math.min(
                    LogScan.QUERY_TAIL_CAP_BYTES,
                    Math.max(512L * 1024L, support.config().maxOutputBytes() * 16L));
            LogScan.SearchResult result = LogScan.search(
                    scanOrder,
                    cutoff,
                    pattern,
                    minRank,
                    contextLines,
                    maxMatches,
                    tailBytes,
                    deadline,
                    support.config().maxOutputBytes());

            List<Map<String, Object>> files = new ArrayList<>();
            for (LogScan.FileStat stat : result.files()) {
                files.add(stat.toMap());
            }
            List<Map<String, Object>> matches = new ArrayList<>();
            for (LogScan.MatchEvent event : result.matches()) {
                matches.add(event.toMap());
            }
            data.put("files", files);
            data.put("matchCount", matches.size());
            data.put("matches", matches);
            if (result.stoppedEarly() != null) {
                data.put("stoppedEarly", result.stoppedEarly());
            }
            data.put("note",
                    "Tail scan of the newest matching logs. line is 1-based in the scanned window; "
                            + "lineNumbering=file when that window covers the whole file. "
                            + "context holds the following stack or continuation lines.");
            return ToolResult.of(data, result.truncated());
        });
    }

    private List<PickedLog> selectLogFiles(
            String pathArg,
            Long pid,
            String app,
            boolean includeRotated,
            int maxFiles) {
        List<PickedLog> picked = new ArrayList<>();
        if (pathArg != null) {
            Path path = support.pathGuard().resolveAllowed(pathArg);
            if (Files.isDirectory(path)) {
                for (LogScan.Discovered found : LogScan.discoverUnder(support.pathGuard(), path, app, maxFiles)) {
                    picked.add(new PickedLog(found.path(), 0));
                }
            } else if (Files.isRegularFile(path)) {
                picked.add(new PickedLog(path, -1));
                if (includeRotated) {
                    for (Path sibling : LogScan.rotatedSiblings(path, support.pathGuard(), 3)) {
                        picked.add(new PickedLog(sibling, 0));
                    }
                }
            } else {
                throw new DiagException(ErrorCode.INVALID_ARGUMENT, "path is not a file or directory: " + path);
            }
        } else {
            if (pid != null) {
                support.processService().lookup(pid).ifPresent(info -> {
                    for (Map<String, Object> hint : inferLogPathsFromCmdline(info)) {
                        Object raw = hint.get("path");
                        if (raw == null) {
                            continue;
                        }
                        Path candidate = Paths.get(raw.toString());
                        if (Boolean.TRUE.equals(hint.get("isDirectory"))) {
                            for (LogScan.Discovered found : LogScan.discoverUnder(
                                    support.pathGuard(), candidate, app, maxFiles)) {
                                picked.add(new PickedLog(found.path(), 1));
                            }
                        } else if (Files.isRegularFile(candidate)) {
                            picked.add(new PickedLog(candidate, 1));
                            if (includeRotated) {
                                for (Path sibling : LogScan.rotatedSiblings(candidate, support.pathGuard(), 3)) {
                                    picked.add(new PickedLog(sibling, 1));
                                }
                            }
                        }
                    }
                });
            }
            if (picked.size() < maxFiles) {
                for (LogScan.Discovered found : LogScan.discover(support.pathGuard(), app, maxFiles)) {
                    picked.add(new PickedLog(found.path(), 2));
                }
            }
        }
        return limitPicked(picked, maxFiles);
    }

    private static List<PickedLog> limitPicked(List<PickedLog> picked, int maxFiles) {
        Map<String, PickedLog> unique = new LinkedHashMap<>();
        for (PickedLog item : picked) {
            String key = item.path.toString();
            PickedLog previous = unique.get(key);
            if (previous == null || item.priority < previous.priority) {
                unique.put(key, item);
            }
        }
        List<PickedLog> chosen = new ArrayList<>(unique.values());
        chosen.sort(Comparator
                .comparingInt((PickedLog item) -> item.priority)
                .thenComparing(Comparator.comparingLong((PickedLog item) -> mtime(item.path)).reversed()));
        if (chosen.size() > maxFiles) {
            return new ArrayList<>(chosen.subList(0, maxFiles));
        }
        return chosen;
    }

    private static long mtime(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException ex) {
            return 0L;
        }
    }

    private static String simpleLogToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String name = raw.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0 && slash < name.length() - 1) {
            name = name.substring(slash + 1);
        }
        if (name.length() > 4 && name.regionMatches(true, name.length() - 4, ".jar", 0, 4)) {
            name = name.substring(0, name.length() - 4);
        }
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            name = name.substring(dot + 1);
        }
        if (name.length() < 3) {
            return null;
        }
        return name;
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value;
    }

    private static Pattern compileOptionalPattern(String patternText) {
        if (patternText == null) {
            return null;
        }
        if (patternText.length() > 200) {
            throw new DiagException(ErrorCode.INVALID_ARGUMENT, "pattern is too long");
        }
        try {
            return Pattern.compile(patternText);
        } catch (Exception ex) {
            throw new DiagException(ErrorCode.INVALID_ARGUMENT, "invalid regex pattern: " + ex.getMessage());
        }
    }

    private List<Map<String, Object>> inferLogPathsFromCmdline(JavaProcessInfo info) {
        String cmd = info.commandLine();
        if (cmd == null || cmd.isBlank()) {
            return List.of();
        }
        List<String> tokens = extractPathHints(cmd);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String hint : tokens) {
            Path candidate = Paths.get(hint.trim()).toAbsolutePath().normalize();
            if (!support.pathGuard().isUnderAllowed(candidate)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", candidate.toString());
            item.put("source", "cmdline");
            item.put("exists", Files.exists(candidate));
            if (Files.isRegularFile(candidate)) {
                try {
                    item.put("sizeBytes", Files.size(candidate));
                } catch (IOException ignored) {
                    // skip
                }
            } else if (Files.isDirectory(candidate)) {
                item.put("isDirectory", true);
            }
            out.add(item);
        }
        return out;
    }

    private static List<String> extractPathHints(String cmdline) {
        List<String> hints = new ArrayList<>();
        String[] keys = {
                "-Dlogging.path=", "-Dlogging.file.name=", "-Dlogging.file.path=",
                "-DLOG_FILE=", "-Dcatalina.base=", "-Dcatalina.home=",
                "--logging.path=", "--logging.file.path="
        };
        for (String key : keys) {
            int idx = 0;
            while ((idx = cmdline.indexOf(key, idx)) >= 0) {
                idx += key.length();
                String rest = cmdline.substring(idx);
                String value = readPropValue(rest);
                if (!value.isBlank()) {
                    hints.add(value);
                }
            }
        }
        return hints;
    }

    private static String readPropValue(String rest) {
        if (rest.isEmpty()) {
            return "";
        }
        if (rest.charAt(0) == '"') {
            int end = rest.indexOf('"', 1);
            return end > 0 ? rest.substring(1, end) : rest.substring(1);
        }
        int space = rest.indexOf(' ');
        return space > 0 ? rest.substring(0, space) : rest;
    }

    private static String normalizeMessage(String message) {
        if (message == null) {
            return "";
        }
        return message
                .replaceAll("\\b\\d+\\b", "#")
                .replaceAll("0x[0-9a-fA-F]+", "0x#")
                .trim();
    }

    private static String truncateLine(String line, int maxChars) {
        if (line.length() <= maxChars) {
            return line;
        }
        return line.substring(0, maxChars) + "...";
    }

    private ToolEnvelopeHolder wrap(
            String tool,
            Map<String, Object> args,
            java.util.function.Function<Map<String, Object>, ToolResult> handler) {
        return new ToolEnvelopeHolder(support.invoke(tool, args, handler));
    }

    private static final class PickedLog {
        private final Path path;
        private final int priority;

        private PickedLog(Path path, int priority) {
            this.path = path;
            this.priority = priority;
        }
    }

    private static final class ClusterBucket {
        private final String type;
        private final String messageSample;
        private int count;
        private final List<String> samples = new ArrayList<>();

        private ClusterBucket(String type, String messageSample) {
            this.type = type;
            this.messageSample = messageSample;
        }

        private Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("exceptionClass", type);
            map.put("messageSample", messageSample);
            map.put("count", count);
            map.put("samples", samples);
            return map;
        }
    }
}
