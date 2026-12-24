package moe.irochi.plugins.sinbalsingo.moderation;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.AssessmentState;
import moe.irochi.plugins.sinbalsingo.moderation.ModerationCase.Enforcement;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * One local owner, atomic durable replacement, fail closed on corrupt storage. Only opening the store throws a checked
 * exception; later disk failures are unchecked so callers need not wrap them.
 */
public final class CaseStore implements AutoCloseable {

    public static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();

    private final Path directory;
    private final FileChannel lockChannel;
    private FileLock lock;
    private boolean closed;
    private final Map<String, ModerationCase> cases = new LinkedHashMap<>();

    public CaseStore(Path directory) throws IOException {
        this.directory = directory;
        Files.createDirectories(directory);
        lockChannel = FileChannel.open(directory.resolve("store.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            lock = lockChannel.tryLock();
            if (lock == null) throw new IOException("다른 서버가 신고 저장소를 쓰고 있습니다: " + directory);
            load();
        } catch (Exception e) {
            close();
            throw new IOException("신고 저장소를 불러오지 못했습니다: " + e.getMessage(), e);
        }
    }

    private void load() throws IOException {
        try (var paths = Files.list(directory)) {
            for (Path p : paths.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                ModerationCase c = JSON.fromJson(Files.readString(p), ModerationCase.class);
                if (c == null || c.target == null || !p.getFileName().toString().equals(c.id + ".json")) {
                    throw new IOException("사건 파일이 잘못되었습니다: " + p.getFileName());
                }
                cases.put(c.id, c);
            }
        }
        for (ModerationCase c : cases.values()) {
            String saved = JSON.toJson(c);
            recover(c);
            if (!JSON.toJson(c).equals(saved)) persist(c);
        }
    }

    /** Settles work a restart cut short. An action that may have been dispatched is never replayed. */
    private static void recover(ModerationCase c) {
        if (c.assessmentState == AssessmentState.RUNNING) {
            c.assessmentState = AssessmentState.PENDING;
            // The cut-short attempt does not count, or a restart during the last one would leave the case waiting forever.
            c.assessmentAttempts = Math.max(0, c.assessmentAttempts - 1);
        }
        if (c.enforcement == Enforcement.DISPATCHING) {
            c.enforcement = Enforcement.UNKNOWN;
            c.executionOutcome = "Restart during dispatch; verify externally. Never replay automatically.";
            c.discordDirty = true;
            c.deliveryAttempts = 0;
        }
    }

    private ModerationCase copy(ModerationCase c) {
        return JSON.fromJson(JSON.toJson(c), ModerationCase.class);
    }

    public synchronized List<ModerationCase> all() {
        // Stored cases are replaced on update, never mutated, so they can be shared read-only.
        return List.copyOf(cases.values());
    }

    public synchronized ModerationCase get(String id) {
        ModerationCase c = cases.get(id);
        return c == null ? null : copy(c);
    }

    public synchronized void insert(ModerationCase c) {
        ensureOpen();
        persist(c);
        cases.put(c.id, copy(c));
    }

    public synchronized ModerationCase update(String id, Consumer<ModerationCase> change) {
        ensureOpen();
        ModerationCase c = get(id);
        if (c == null) throw new IllegalStateException("사건을 찾을 수 없습니다.");
        change.accept(c);
        persist(c);
        cases.put(id, copy(c));
        return c;
    }

    private void persist(ModerationCase c) {
        Path temp = directory.resolve(c.id + ".tmp");
        Path dest = directory.resolve(c.id + ".json");
        ByteBuffer bytes = ByteBuffer.wrap(JSON.toJson(c).getBytes(StandardCharsets.UTF_8));
        try {
            try (FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                while (bytes.hasRemaining()) out.write(bytes);
                out.force(true);
            }
            Files.move(temp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            // Windows cannot open a directory as a channel (KAFKA-13391); there the rename is atomic but not forced to disk.
            if (!System.getProperty("os.name").startsWith("Windows")) {
                try (FileChannel dir = FileChannel.open(directory, StandardOpenOption.READ)) {
                    dir.force(true);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public synchronized void export(Path path) {
        // No chat text, player names or moderator IDs: the export must be safe to share for evaluation. The AI quotes chat
        // in its free text, so only these fields of a finding are kept.
        Set<String> kept = Set.of("ruleId", "category", "status", "severity", "confidence", "evidenceIds", "checkSatisfied");
        List<String> lines = new ArrayList<>();
        for (ModerationCase c : cases.values()) {
            JsonObject row = new JsonObject();
            row.addProperty("caseId", c.id);
            row.addProperty("policyVersion", c.policyVersion);
            row.addProperty("automaticCandidate", c.automaticCandidate);
            row.addProperty("decision", c.decision.name());
            row.addProperty("assessment", c.assessmentState.name());
            row.addProperty("review", c.reviewState.name());
            row.addProperty("enforcement", c.enforcement.name());
            JsonArray findings = JSON.toJsonTree(c.assessment == null ? List.of() : c.assessment.findings()).getAsJsonArray();
            findings.forEach(f -> f.getAsJsonObject().keySet().retainAll(kept));
            row.add("findings", findings);
            JsonArray audit = JSON.toJsonTree(c.audit).getAsJsonArray();
            audit.forEach(a -> a.getAsJsonObject().remove("actor"));
            row.add("audit", audit);
            lines.add(row.toString());
        }
        try {
            Files.write(path, lines);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Deletes old cases whole, except those with an action still to run or that {@code busy} still expects. */
    public synchronized int deleteOlderThan(long cutoff, Predicate<String> busy) {
        ensureOpen();
        int deleted = 0;
        for (ModerationCase c : List.copyOf(cases.values())) {
            if (c.created >= cutoff || c.enforcement == Enforcement.READY || c.enforcement == Enforcement.DISPATCHING
                    || busy.test(c.id)) {
                continue;
            }
            try {
                Files.deleteIfExists(directory.resolve(c.id + ".json"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            cases.remove(c.id);
            deleted++;
        }
        return deleted;
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("신고 저장소가 닫혔습니다.");
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        if (lock != null) lock.release();
        lockChannel.close();
    }
}
