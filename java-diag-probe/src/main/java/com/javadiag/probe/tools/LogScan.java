package com.javadiag.probe.tools;

import com.javadiag.probe.model.ErrorCode;
import com.javadiag.probe.platform.DiagException;
import com.javadiag.probe.platform.LogTimestampParser;
import com.javadiag.probe.platform.PathGuard;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/**
 * Bounded log discovery and tail reads for service-log tools.
 * Directory walks stay inside {@link PathGuard} and do not follow directory symlinks.
 */
final class LogScan {

    static final int MAX_DEPTH = 3;
    static final long CLUSTER_TAIL_MIN_BYTES = 1024L * 1024L;
    static final long CLUSTER_TAIL_BYTES = 2L * 1024L * 1024L;
    static final long QUERY_TAIL_CAP_BYTES = 4L * 1024L * 1024L;

    private static final int MAX_VISITS = 4000;
    private static final int MAX_CANDIDATES = 300;
    private static final long GZIP_HARD_CAP_BYTES = 8L * 1024L * 1024L;

    private static final Pattern LEVEL = Pattern.compile(
            "\\b(FATAL|SEVERE|ERROR|WARN(?:ING)?|INFO|DEBUG|TRACE)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ROTATED_NUMERIC = Pattern.compile("(?i).+\\.\\d{1,6}(?:\\.gz)?");

    private LogScan() {
    }

    record Discovered(Path path, long sizeBytes, long lastModifiedEpochMs) {
        Map<String, Object> toMap() {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", path.toString());
            item.put("sizeBytes", sizeBytes >= 0 ? sizeBytes : null);
            item.put("lastModifiedEpochMs", lastModifiedEpochMs >= 0 ? lastModifiedEpochMs : null);
            return item;
        }
    }

    record TextChunk(List<String> lines, boolean truncatedScan, boolean timedOut, boolean gzip, boolean coveredWholeFile) {
    }

    record MatchEvent(String file, int line, String timestamp, String level, String text, List<String> context) {
        Map<String, Object> toMap() {
            Map<String, Object> hit = new LinkedHashMap<>();
            hit.put("file", file);
            hit.put("line", line);
            hit.put("timestamp", timestamp);
            hit.put("level", level);
            hit.put("text", text);
            hit.put("context", context);
            return hit;
        }
    }

    static final class FileStat {
        private final String path;
        private final long sizeBytes;
        private final long lastModifiedEpochMs;
        private final int linesScanned;
        private final boolean gzip;
        private final boolean scannedFromTail;
        private final boolean coveredWholeFile;
        private final boolean truncatedScan;
        private final String error;
        private int matchCount;

        private FileStat(
                String path,
                long sizeBytes,
                long lastModifiedEpochMs,
                int linesScanned,
                boolean gzip,
                boolean scannedFromTail,
                boolean coveredWholeFile,
                boolean truncatedScan,
                String error) {
            this.path = path;
            this.sizeBytes = sizeBytes;
            this.lastModifiedEpochMs = lastModifiedEpochMs;
            this.linesScanned = linesScanned;
            this.gzip = gzip;
            this.scannedFromTail = scannedFromTail;
            this.coveredWholeFile = coveredWholeFile;
            this.truncatedScan = truncatedScan;
            this.error = error;
        }

        Map<String, Object> toMap() {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", path);
            item.put("sizeBytes", sizeBytes >= 0 ? sizeBytes : null);
            item.put("lastModifiedEpochMs", lastModifiedEpochMs >= 0 ? lastModifiedEpochMs : null);
            item.put("linesScanned", linesScanned);
            item.put("matchCount", matchCount);
            item.put("gzip", gzip);
            item.put("scannedFromTail", scannedFromTail);
            item.put("coveredWholeFile", coveredWholeFile);
            item.put("truncatedScan", truncatedScan);
            item.put("lineNumbering", coveredWholeFile ? "file" : "tail");
            if (error != null) {
                item.put("error", error);
            }
            return item;
        }
    }

    record SearchResult(List<MatchEvent> matches, List<FileStat> files, boolean truncated, String stoppedEarly) {
    }

    static boolean looksLikeLog(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".gz")) {
            lower = lower.substring(0, lower.length() - 3);
        } else if (lower.endsWith(".zip")) {
            lower = lower.substring(0, lower.length() - 4);
        }
        lower = lower.replaceFirst("\\.\\d{1,6}$", "");
        lower = lower.replaceFirst("\\.\\d{4}-\\d{2}-\\d{2}(?:\\.\\d{1,6})?$", "");
        return lower.endsWith(".log")
                || lower.endsWith(".out")
                || lower.endsWith(".err")
                || lower.contains("gc.log");
    }

    static boolean isGzip(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gz");
    }

    static boolean isStackFrame(String line) {
        if (line == null) {
            return false;
        }
        String trimmed = line.stripLeading();
        return trimmed.startsWith("at ")
                || trimmed.startsWith("...")
                || trimmed.startsWith("... ");
    }

    static int levelRank(String token) {
        if (token == null || token.isBlank()) {
            return -1;
        }
        return switch (token.trim().toUpperCase(Locale.ROOT)) {
            case "FATAL", "SEVERE", "ERROR" -> 50;
            case "WARN", "WARNING" -> 40;
            case "INFO" -> 30;
            case "DEBUG" -> 20;
            case "TRACE" -> 10;
            default -> -1;
        };
    }

    /** @return minimum rank, or {@code -1} when no level filter is requested */
    static int requiredMinRank(String level) {
        if (level == null || level.isBlank() || "all".equalsIgnoreCase(level.trim())) {
            return -1;
        }
        int rank = levelRank(level);
        if (rank < 0) {
            throw new DiagException(
                    ErrorCode.INVALID_ARGUMENT,
                    "invalid level: " + level + " (use FATAL, ERROR, WARN, INFO, DEBUG, TRACE)");
        }
        return rank;
    }

    static String firstLevel(String line) {
        if (line == null || line.isEmpty()) {
            return null;
        }
        Matcher matcher = LEVEL.matcher(line);
        if (!matcher.find()) {
            return null;
        }
        return matcher.group(1);
    }

    static boolean levelAllows(String line, int minRank) {
        if (minRank < 0) {
            return true;
        }
        return levelRank(firstLevel(line)) >= minRank;
    }

    static List<Discovered> discover(PathGuard guard, String app, int limit) {
        List<Discovered> found = new ArrayList<>();
        int[] visited = {0};
        Set<Path> dirs = new HashSet<>();
        for (Path root : guard.allowedDirs()) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            walk(guard, root, root, 0, app, found, visited, dirs);
        }
        return newest(found, limit);
    }

    static List<Discovered> discoverUnder(PathGuard guard, Path dir, String app, int limit) {
        List<Discovered> found = new ArrayList<>();
        if (dir != null && Files.isDirectory(dir)) {
            walk(guard, dir, dir, 0, app, found, new int[] {0}, new HashSet<>());
        }
        return newest(found, limit);
    }

    static List<Path> rotatedSiblings(Path file, PathGuard guard, int limit) {
        Path parent = file.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return List.of();
        }
        String name = file.getFileName().toString();
        List<Discovered> found = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(parent)) {
            for (Path child : stream) {
                if (!Files.isRegularFile(child)) {
                    continue;
                }
                String childName = child.getFileName().toString();
                if (!isRotatedSibling(name, childName)) {
                    continue;
                }
                Path real;
                try {
                    real = child.toRealPath();
                } catch (IOException ex) {
                    continue;
                }
                if (!guard.isUnderAllowed(real)) {
                    continue;
                }
                found.add(stat(real));
            }
        } catch (IOException ex) {
            return List.of();
        }
        List<Path> out = new ArrayList<>();
        for (Discovered item : newest(found, limit)) {
            out.add(item.path());
        }
        return out;
    }

    static TextChunk readTail(Path path, long maxBytes, long deadlineEpochMs) {
        long budget = Math.max(1L, maxBytes);
        try {
            if (isGzip(path)) {
                return readGzip(path, budget, deadlineEpochMs, true);
            }
            return readPlainTail(path, budget, deadlineEpochMs);
        } catch (DiagException ex) {
            throw ex;
        } catch (ZipException ex) {
            throw new DiagException(ErrorCode.INVALID_ARGUMENT, "invalid gzip log: " + ex.getMessage(), ex);
        } catch (IOException ex) {
            throw new DiagException(ErrorCode.INTERNAL, "failed to read log: " + ex.getMessage(), ex);
        }
    }

    static TextChunk readForward(Path path, long maxBytes, long deadlineEpochMs) {
        long budget = Math.max(1L, maxBytes);
        try {
            if (isGzip(path)) {
                return readGzip(path, budget, deadlineEpochMs, false);
            }
            return readPlainForward(path, budget, deadlineEpochMs);
        } catch (DiagException ex) {
            throw ex;
        } catch (ZipException ex) {
            throw new DiagException(ErrorCode.INVALID_ARGUMENT, "invalid gzip log: " + ex.getMessage(), ex);
        } catch (IOException ex) {
            throw new DiagException(ErrorCode.INTERNAL, "failed to read log: " + ex.getMessage(), ex);
        }
    }

    static SearchResult search(
            List<Path> filesOldestFirst,
            Instant cutoff,
            Pattern pattern,
            int minRank,
            int contextLines,
            int maxMatches,
            long tailBytes,
            long deadlineEpochMs,
            int maxOutputBytes) {
        ArrayDeque<MatchEvent> kept = new ArrayDeque<>();
        List<FileStat> stats = new ArrayList<>();
        boolean truncated = false;
        String stoppedEarly = null;

        for (Path path : filesOldestFirst) {
            if (System.currentTimeMillis() > deadlineEpochMs) {
                truncated = true;
                stoppedEarly = "timeout";
                break;
            }
            long size = -1L;
            long mtime = -1L;
            try {
                size = Files.size(path);
                mtime = Files.getLastModifiedTime(path).toMillis();
            } catch (IOException ignored) {
                // stat is best-effort
            }
            TextChunk chunk;
            try {
                chunk = readTail(path, tailBytes, deadlineEpochMs);
            } catch (DiagException ex) {
                stats.add(new FileStat(
                        path.toString(), size, mtime, 0, isGzip(path), true, false, true, ex.getMessage()));
                continue;
            }
            if (chunk.timedOut()) {
                truncated = true;
                stoppedEarly = "timeout";
            }
            if (chunk.truncatedScan()) {
                truncated = true;
            }
            truncated |= collectEvents(
                    path.toString(),
                    chunk.lines(),
                    cutoff,
                    pattern,
                    minRank,
                    contextLines,
                    maxMatches,
                    kept,
                    deadlineEpochMs);
            FileStat stat = new FileStat(
                    path.toString(),
                    size,
                    mtime,
                    chunk.lines().size(),
                    chunk.gzip(),
                    true,
                    chunk.coveredWholeFile(),
                    chunk.truncatedScan() || chunk.timedOut(),
                    null);
            stats.add(stat);
            if (chunk.timedOut() || System.currentTimeMillis() > deadlineEpochMs) {
                truncated = true;
                stoppedEarly = "timeout";
                break;
            }
        }

        List<MatchEvent> matches = trimToOutputBudget(kept, maxOutputBytes);
        if (matches.size() < kept.size()) {
            truncated = true;
        }
        recount(stats, matches);
        return new SearchResult(matches, stats, truncated, stoppedEarly);
    }

    private static void recount(List<FileStat> stats, List<MatchEvent> matches) {
        for (FileStat stat : stats) {
            stat.matchCount = 0;
        }
        for (MatchEvent event : matches) {
            for (FileStat stat : stats) {
                if (stat.path.equals(event.file())) {
                    stat.matchCount++;
                    break;
                }
            }
        }
    }

    private static List<MatchEvent> trimToOutputBudget(ArrayDeque<MatchEvent> kept, int maxOutputBytes) {
        if (maxOutputBytes <= 0) {
            return new ArrayList<>(kept);
        }
        ArrayDeque<MatchEvent> fitted = new ArrayDeque<>();
        int used = 0;
        var it = kept.descendingIterator();
        while (it.hasNext()) {
            MatchEvent event = it.next();
            int cost = utf8Length(event.text());
            for (String line : event.context()) {
                cost += utf8Length(line);
            }
            if (!fitted.isEmpty() && used + cost > maxOutputBytes) {
                break;
            }
            if (fitted.isEmpty() && cost > maxOutputBytes) {
                String text = truncateUtf8(event.text(), Math.max(64, maxOutputBytes));
                fitted.addFirst(new MatchEvent(event.file(), event.line(), event.timestamp(), event.level(), text, List.of()));
                break;
            }
            fitted.addFirst(event);
            used += cost;
        }
        return new ArrayList<>(fitted);
    }

    private static boolean collectEvents(
            String file,
            List<String> lines,
            Instant cutoff,
            Pattern pattern,
            int minRank,
            int contextLines,
            int maxMatches,
            ArrayDeque<MatchEvent> kept,
            long deadlineEpochMs) {
        boolean truncated = false;
        OpenEvent current = null;
        for (int i = 0; i < lines.size(); i++) {
            if ((i & 127) == 0 && System.currentTimeMillis() > deadlineEpochMs) {
                flush(current, cutoff, pattern, minRank, maxMatches, kept);
                return true;
            }
            String line = lines.get(i);
            if (isEventStart(line)) {
                truncated |= flush(current, cutoff, pattern, minRank, maxMatches, kept);
                current = OpenEvent.start(file, i + 1, line, pattern);
            } else if (current != null && current.context.size() < contextLines && isContinuation(line)) {
                current.context.add(truncateChars(line, 2000));
                if (pattern != null && pattern.matcher(line).find()) {
                    current.patternHit = true;
                }
            } else {
                truncated |= flush(current, cutoff, pattern, minRank, maxMatches, kept);
                current = null;
                if (pattern != null && pattern.matcher(line).find() && acceptsLine(line, cutoff, minRank)) {
                    truncated |= offer(kept, maxMatches, single(file, i + 1, line));
                }
            }
        }
        truncated |= flush(current, cutoff, pattern, minRank, maxMatches, kept);
        return truncated;
    }

    private static boolean flush(
            OpenEvent current,
            Instant cutoff,
            Pattern pattern,
            int minRank,
            int maxMatches,
            ArrayDeque<MatchEvent> kept) {
        if (current == null || !current.accepts(cutoff, pattern, minRank)) {
            return false;
        }
        return offer(kept, maxMatches, current.toEvent());
    }

    private static boolean offer(ArrayDeque<MatchEvent> kept, int maxMatches, MatchEvent event) {
        kept.addLast(event);
        if (kept.size() > maxMatches) {
            kept.removeFirst();
            return true;
        }
        return false;
    }

    private static MatchEvent single(String file, int line, String text) {
        Instant ts = LogTimestampParser.parseLineTimestamp(text);
        String level = firstLevel(text);
        return new MatchEvent(
                file,
                line,
                ts == null ? null : ts.toString(),
                level == null ? null : level.toUpperCase(Locale.ROOT),
                truncateChars(text, 2000),
                List.of());
    }

    private static boolean acceptsLine(String line, Instant cutoff, int minRank) {
        Instant ts = LogTimestampParser.parseLineTimestamp(line);
        if (cutoff != null && ts != null && ts.isBefore(cutoff)) {
            return false;
        }
        return levelAllows(line, minRank);
    }

    private static boolean isEventStart(String line) {
        if (line == null || line.isBlank()) {
            return false;
        }
        if (LogTimestampParser.parseLineTimestamp(line) != null) {
            return true;
        }
        if (isStackFrame(line)) {
            return false;
        }
        String trimmed = line.stripLeading();
        if (trimmed.startsWith("Caused by:") || trimmed.startsWith("Suppressed:")) {
            return false;
        }
        return firstLevel(line) != null;
    }

    private static boolean isContinuation(String line) {
        if (line.isBlank()) {
            return true;
        }
        if (LogTimestampParser.parseLineTimestamp(line) != null) {
            return false;
        }
        String trimmed = line.stripLeading();
        if (isStackFrame(line) || trimmed.startsWith("Caused by:") || trimmed.startsWith("Suppressed:")) {
            return true;
        }
        return Character.isWhitespace(line.charAt(0)) && firstLevel(line) == null;
    }

    private static void walk(
            PathGuard guard,
            Path scanRoot,
            Path dir,
            int depth,
            String app,
            List<Discovered> out,
            int[] visited,
            Set<Path> seenDirs) {
        if (depth > MAX_DEPTH || visited[0] > MAX_VISITS || out.size() >= MAX_CANDIDATES) {
            return;
        }
        Path realDir;
        try {
            realDir = dir.toRealPath();
        } catch (IOException ex) {
            return;
        }
        if (!guard.isUnderAllowed(realDir) || !seenDirs.add(realDir)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(realDir)) {
            for (Path child : stream) {
                visited[0]++;
                if (visited[0] > MAX_VISITS || out.size() >= MAX_CANDIDATES) {
                    return;
                }
                try {
                    if (Files.isSymbolicLink(child)) {
                        if (Files.isRegularFile(child)) {
                            considerFile(guard, scanRoot, child.toRealPath(), app, out);
                        }
                        continue;
                    }
                    if (Files.isDirectory(child)) {
                        if (depth < MAX_DEPTH) {
                            walk(guard, scanRoot, child, depth + 1, app, out, visited, seenDirs);
                        }
                        continue;
                    }
                    if (Files.isRegularFile(child)) {
                        considerFile(guard, scanRoot, child, app, out);
                    }
                } catch (IOException ignored) {
                    // skip unreadable entries
                }
            }
        } catch (IOException ignored) {
            // skip unreadable dirs
        }
    }

    private static void considerFile(PathGuard guard, Path scanRoot, Path file, String app, List<Discovered> out) {
        if (!guard.isUnderAllowed(file) || !looksLikeLog(file.getFileName().toString())) {
            return;
        }
        if (!matchesApp(scanRoot, file, app)) {
            return;
        }
        for (Discovered existing : out) {
            if (existing.path().equals(file)) {
                return;
            }
        }
        out.add(stat(file));
    }

    private static boolean matchesApp(Path scanRoot, Path file, String app) {
        if (app == null || app.isBlank()) {
            return true;
        }
        String needle = app.toLowerCase(Locale.ROOT);
        String rel = file.getFileName().toString();
        try {
            rel = scanRoot.toRealPath().relativize(file).toString();
        } catch (IOException ignored) {
            // fall back to the file name
        }
        return rel.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static Discovered stat(Path file) {
        long size = -1L;
        long mtime = -1L;
        try {
            size = Files.size(file);
            mtime = Files.getLastModifiedTime(file).toMillis();
        } catch (IOException ignored) {
            // leave unknown
        }
        return new Discovered(file, size, mtime);
    }

    private static List<Discovered> newest(List<Discovered> found, int limit) {
        found.sort(Comparator.comparingLong(Discovered::lastModifiedEpochMs).reversed());
        if (found.size() <= limit) {
            return found;
        }
        return new ArrayList<>(found.subList(0, Math.max(0, limit)));
    }

    private static boolean isRotatedSibling(String activeName, String candidate) {
        if (candidate.equals(activeName)) {
            return false;
        }
        if (!looksLikeLog(candidate) && !ROTATED_NUMERIC.matcher(candidate).matches()) {
            return false;
        }
        if (candidate.startsWith(activeName + ".") || candidate.startsWith(activeName + "-")) {
            return true;
        }
        String base = stripLogExtension(activeName);
        if (base.equals(activeName)) {
            return false;
        }
        return candidate.startsWith(base + ".") || candidate.startsWith(base + "-");
    }

    private static String stripLogExtension(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        String[] suffixes = {".log.gz", ".out.gz", ".err.gz", ".log", ".out", ".err"};
        for (String suffix : suffixes) {
            if (lower.endsWith(suffix)) {
                return name.substring(0, name.length() - suffix.length());
            }
        }
        return name;
    }

    private static TextChunk readPlainTail(Path path, long maxBytes, long deadlineEpochMs) throws IOException {
        long size = Files.size(path);
        long budget = Math.min(size, maxBytes);
        long readFrom = Math.max(0, size - budget);
        List<String> lines = new ArrayList<>();
        boolean timedOut = false;
        try (RandomAccessFile raf = new RandomAccessFile(path.toFile(), "r")) {
            raf.seek(readFrom);
            if (readFrom > 0) {
                raf.readLine();
            }
            String line;
            int n = 0;
            while ((line = raf.readLine()) != null) {
                if ((n++ & 127) == 0 && System.currentTimeMillis() > deadlineEpochMs) {
                    timedOut = true;
                    break;
                }
                lines.add(decodeRafLine(line));
            }
        }
        boolean covered = readFrom == 0 && !timedOut;
        return new TextChunk(lines, !covered, timedOut, false, covered);
    }

    private static TextChunk readPlainForward(Path path, long maxBytes, long deadlineEpochMs) throws IOException {
        List<String> lines = new ArrayList<>();
        boolean truncated = false;
        boolean timedOut = false;
        long bytes = 0;
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            int n = 0;
            while ((line = reader.readLine()) != null) {
                if ((n++ & 127) == 0 && System.currentTimeMillis() > deadlineEpochMs) {
                    timedOut = true;
                    break;
                }
                bytes += line.length() + 1L;
                lines.add(line);
                if (bytes > maxBytes) {
                    truncated = true;
                    break;
                }
            }
        }
        boolean covered = !truncated && !timedOut;
        return new TextChunk(lines, !covered, timedOut, false, covered);
    }

    private static TextChunk readGzip(Path path, long maxBytes, long deadlineEpochMs, boolean tail) throws IOException {
        ArrayDeque<String> deque = new ArrayDeque<>();
        List<String> forward = tail ? null : new ArrayList<>();
        int kept = 0;
        long decompressed = 0;
        boolean truncated = false;
        boolean timedOut = false;
        boolean eof = false;
        try (GZIPInputStream gzip = new GZIPInputStream(Files.newInputStream(path));
                BufferedReader reader = new BufferedReader(new InputStreamReader(gzip, StandardCharsets.UTF_8))) {
            String line;
            int n = 0;
            while ((line = reader.readLine()) != null) {
                if ((n++ & 127) == 0 && System.currentTimeMillis() > deadlineEpochMs) {
                    timedOut = true;
                    break;
                }
                decompressed += line.length() + 1L;
                if (decompressed > GZIP_HARD_CAP_BYTES) {
                    truncated = true;
                    break;
                }
                if (tail) {
                    deque.addLast(line);
                    kept += line.length() + 1;
                    while (kept > maxBytes && deque.size() > 1) {
                        kept -= deque.removeFirst().length() + 1;
                        truncated = true;
                    }
                } else {
                    forward.add(line);
                    if (decompressed > maxBytes) {
                        truncated = true;
                        break;
                    }
                }
            }
            eof = line == null && !timedOut && !truncated;
        }
        List<String> lines = tail ? new ArrayList<>(deque) : forward;
        boolean covered = eof && !truncated && !timedOut;
        return new TextChunk(lines, !covered, timedOut, true, covered);
    }

    private static String decodeRafLine(String line) {
        return new String(line.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
    }

    private static String truncateChars(String line, int maxChars) {
        if (line.length() <= maxChars) {
            return line;
        }
        return line.substring(0, maxChars) + "...";
    }

    private static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String truncateUtf8(String text, int maxBytes) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int end = maxBytes;
        while (end > 0 && (bytes[end - 1] & 0xC0) == 0x80) {
            end--;
        }
        if (end > 0 && (bytes[end - 1] & 0xC0) == 0xC0) {
            end--;
        }
        return new String(bytes, 0, Math.max(0, end), StandardCharsets.UTF_8) + "...";
    }

    private static final class OpenEvent {
        private final String file;
        private final int line;
        private final String text;
        private final String level;
        private final Instant timestamp;
        private final List<String> context = new ArrayList<>();
        private boolean patternHit;

        private OpenEvent(String file, int line, String text, String level, Instant timestamp, boolean patternHit) {
            this.file = file;
            this.line = line;
            this.text = text;
            this.level = level;
            this.timestamp = timestamp;
            this.patternHit = patternHit;
        }

        private static OpenEvent start(String file, int line, String raw, Pattern pattern) {
            Instant ts = LogTimestampParser.parseLineTimestamp(raw);
            String level = firstLevel(raw);
            boolean hit = pattern != null && pattern.matcher(raw).find();
            return new OpenEvent(
                    file,
                    line,
                    truncateChars(raw, 2000),
                    level == null ? null : level.toUpperCase(Locale.ROOT),
                    ts,
                    hit);
        }

        private boolean accepts(Instant cutoff, Pattern pattern, int minRank) {
            if (cutoff != null && timestamp != null && timestamp.isBefore(cutoff)) {
                return false;
            }
            if (minRank >= 0 && levelRank(level) < minRank) {
                return false;
            }
            return pattern == null || patternHit;
        }

        private MatchEvent toEvent() {
            return new MatchEvent(
                    file,
                    line,
                    timestamp == null ? null : timestamp.toString(),
                    level,
                    text,
                    List.copyOf(context));
        }
    }
}
