package cn.paperly.files;

import cn.paperly.common.ApiException;
import cn.paperly.identity.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

@Service
public class ReportFiles {
    public record FileInfo(UUID id, String kind, String fileName, long bytes, String sha256) {}
    public record Stored(FileInfo info, String key) {}
    private final JdbcTemplate jdbc;
    private final PrivateStorage storage;
    private final CurrentUser current;
    public ReportFiles(JdbcTemplate jdbc, PrivateStorage storage, CurrentUser current) { this.jdbc = jdbc; this.storage = storage; this.current = current; }
    public FileInfo save(Path source, UUID owner, String kind, String name) {
        try {
            var uploaded = upload(source, kind, name, UUID.randomUUID());
            record(uploaded, owner);
            return uploaded.info();
        } catch (Exception e) { throw unavailable(e); }
    }

    public Stored stageOutput(Path source, String kind, String name, UUID key) {
        try {
            var uploaded = upload(source, kind, name, key);
            try (var input = open(uploaded)) {
                if (!hash(input).equals(uploaded.info().sha256())) throw new IOException("Stored output checksum mismatch");
            }
            return uploaded;
        } catch (Exception error) {
            throw unavailable(error);
        }
    }

    private Stored upload(Path source, String kind, String name, UUID key) throws Exception {
        long size = Files.size(source);
        if (size == 0) throw new IOException("Empty object");
        var file = new FileInfo(UUID.randomUUID(), kind, cleanName(name), size, hash(source));
        storage.put(key.toString(), source);
        return new Stored(file, key.toString());
    }

    public void record(Stored stored, UUID owner) {
        var file = stored.info();
        jdbc.update("INSERT INTO report_file(id, owner_id, kind, file_name, object_key, bytes, sha256) VALUES (?,?,?,?,?,?,?)",
                file.id(), owner, file.kind(), file.fileName(), stored.key(), file.bytes(), file.sha256());
    }

    public void removeUnpublished(UUID key) throws Exception {
        storage.remove(key.toString());
    }

    public FileInfo info(UUID id) { return stored(id).info(); }
    public Stored stored(UUID id) {
        var rows = jdbc.query("SELECT id, kind, file_name, bytes, sha256, object_key FROM report_file WHERE id = ?",
                (rs, n) -> new Stored(new FileInfo(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5)), rs.getString(6)), id);
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "文件不存在或无权访问");
        return rows.get(0);
    }
    public Stored authorized(UUID id) {
        var actor = current.get();
        boolean allowed = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM report_file f WHERE f.id = ? AND
                (? = 'ADMIN' OR f.owner_id = ? OR
                  (? = 'TEACHER' AND EXISTS (SELECT 1 FROM report_version v
                   JOIN student_report r ON r.id = v.report_id JOIN student_profile p ON p.user_id = r.student_id
                   WHERE p.advisor_id = ? AND f.id IN (v.word_file_id, v.pdf_file_id))) OR
                  (? = 'TEACHER' AND EXISTS (
                   SELECT 1 FROM defense_session_assignment a
                   JOIN student_report p ON p.student_id = a.student_id
                   LEFT JOIN defense_round r ON r.assignment_id = a.id
                   LEFT JOIN defense_session_teacher t ON t.session_id = a.session_id AND t.teacher_id = ?
                   LEFT JOIN defense_round_teacher rt ON rt.round_id = r.id AND rt.teacher_id = ?
                   JOIN report_version v ON v.id = CASE WHEN r.id IS NULL THEN p.current_defense_version_id
                                                       ELSE r.locked_report_version_id END
                   WHERE ((r.id IS NULL AND t.teacher_id IS NOT NULL AND a.state = 'ACTIVE')
                       OR (rt.teacher_id IS NOT NULL AND a.state = 'USED'))
                     AND f.id IN (v.word_file_id, v.pdf_file_id)))))
                """, Boolean.class, id, actor.role(), actor.id(), actor.role(), actor.id(), actor.role(), actor.id(), actor.id()));
        if (!allowed) throw new ApiException(HttpStatus.NOT_FOUND, "FILE_NOT_FOUND", "文件不存在或无权访问");
        return stored(id);
    }
    public void requireAvailable(UUID id) {
        Stored file = stored(id);
        try {
            if (storage.size(file.key()) != file.info().bytes()) throw new IOException("Unexpected object size");
        } catch (Exception error) {
            throw unavailable(error);
        }
    }

    public InputStream open(Stored file) throws IOException { return storage.open(file.key()); }
    public void copyVerified(UUID id, Path target) throws IOException {
        Stored saved = stored(id);
        try (var input = open(saved)) { Files.copy(input, target); }
        if (!hash(target).equals(saved.info().sha256())) throw new IOException("Object checksum mismatch");
    }
    public static String hash(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) { return hash(input); }
    }
    private static String hash(InputStream input) throws IOException {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) md.update(buffer, 0, count);
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public static String cleanName(String name) {
        if (name == null) return "文件";
        String value = name.replace('\\', '/'); value = value.substring(value.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "");
        return value.isBlank() ? "文件" : value.substring(0, Math.min(255, value.length()));
    }
    private ApiException unavailable(Exception cause) {
        org.slf4j.LoggerFactory.getLogger(getClass()).error("Private storage failed", cause);
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "文件存储暂时不可用，请稍后重试");
    }
}
