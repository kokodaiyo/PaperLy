package cn.paperly.documents;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Synchronous document processing for the command line and background worker. */
public final class ReportGenerator {
    public static final String FORMAT_VERSION = "2026-12-17.2";
    public record Result(String jobId, Path directory, Path word, Path pdf, int pages, String inputSha256,
                         long wordMillis, long pdfMillis) { }
    private final TemplateRenderer renderer;
    private final LibreOfficeConverter converter;
    private final ObjectMapper mapper;
    public ReportGenerator(TemplateRenderer renderer, LibreOfficeConverter converter, ObjectMapper mapper) {
        this.renderer = renderer; this.converter = converter; this.mapper = mapper;
    }
    public Result generate(Path template, ReportData data, Path inputDirectory, Path outputDirectory) throws IOException {
        data.validate();
        Path root = outputDirectory.toAbsolutePath().normalize(); Files.createDirectories(root);
        String jobId = UUID.randomUUID().toString(); Path job = Files.createDirectory(root.resolve(jobId));
        Path input = Files.createDirectory(job.resolve("input"));
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("generatorVersion", FORMAT_VERSION);
        manifest.put("jobId", jobId); manifest.put("draftRevision", data.draftRevision());
        manifest.put("createdAt", Instant.now().toString()); manifest.put("status", "QUEUED");
        writeManifest(job, manifest);
        try {
            // Snapshot inputs before processing, so replacing an upload cannot alter a running task.
            Path snapshotTemplate = input.resolve("template.docx"); copyBounded(template, snapshotTemplate);
            Map<String, Path> files = new LinkedHashMap<>(); Map<String, String> hashes = new LinkedHashMap<>();
            hashes.put("template", sha256(snapshotTemplate));
            for (String key : ReportData.SECTION_KEYS) {
                Path source = inputDirectory.resolve(data.sections().get(key)).toAbsolutePath().normalize();
                if (!source.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".docx"))
                    throw new DocumentException("UNSUPPORTED_FILE_TYPE", "五部分内容仅接受 .docx 文件");
                Path snapshot = input.resolve(key + ".docx"); copyBounded(source, snapshot);
                files.put(key, snapshot); hashes.put(key, sha256(snapshot));
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(input.resolve("report.json").toFile(), data);
            hashes.put("data", sha256(input.resolve("report.json")));
            String inputHash = HexFormat.of().formatHex(digest(mapper.writeValueAsBytes(hashes)));
            manifest.put("inputSha256", inputHash); manifest.put("sourceSha256", hashes);
            manifest.put("status", "RUNNING"); manifest.put("startedAt", Instant.now().toString()); writeManifest(job, manifest);
            Path word = job.resolve("report.docx"), pdf = job.resolve("report.pdf");
            long wordStarted = System.nanoTime();
            renderer.render(snapshotTemplate, data, files, word);
            // Parse the assembled package as Word again before invoking an external converter.
            DocxPackage.readGenerated(word);
            long pdfStarted = System.nanoTime();
            int pages = converter.convert(word, pdf, data);
            long wordMillis = TimeUnit.NANOSECONDS.toMillis(pdfStarted - wordStarted);
            long pdfMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pdfStarted);
            manifest.put("status", "SUCCEEDED"); manifest.put("completedAt", Instant.now().toString());
            manifest.put("pages", pages); manifest.put("word", "report.docx"); manifest.put("pdf", "report.pdf");
            manifest.put("wordSha256", sha256(word)); manifest.put("pdfSha256", sha256(pdf));
            manifest.put("wordMillis", wordMillis); manifest.put("pdfMillis", pdfMillis);
            manifest.put("templateAnalysis", "template-analysis.json");
            manifest.put("contentIntegrity", "content-integrity.json");
            writeManifest(job, manifest);
            return new Result(jobId, job, word, pdf, pages, inputHash, wordMillis, pdfMillis);
        } catch (Exception e) {
            try (var diagnostic = new PrintWriter(Files.newBufferedWriter(job.resolve("failure.log")))) { e.printStackTrace(diagnostic); }
            manifest.put("status", "FAILED"); manifest.put("completedAt", Instant.now().toString());
            manifest.put("errorCode", e instanceof DocumentException d ? d.code() : "DOCUMENT_GENERATION_FAILED");
            manifest.put("message", e instanceof DocumentException ? e.getMessage() : "文档生成失败，请检查文件和运行环境后重试");
            writeManifest(job, manifest);
            if (e instanceof DocumentException d) throw d;
            throw new DocumentException("DOCUMENT_GENERATION_FAILED", "文档生成失败，请检查文件和运行环境后重试", e);
        }
    }
    private void copyBounded(Path source, Path target) throws IOException {
        if (!Files.isRegularFile(source)) throw new DocumentException("INPUT_NOT_FOUND", "模版或章节文件不存在，请检查路径");
        if (Files.size(source) > DocxPackage.MAX_FILE_BYTES) throw new DocumentException("FILE_TOO_LARGE", "单个 Word 文件不能超过 100 MB");
        try (InputStream in = Files.newInputStream(source); OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
            byte[] buffer = new byte[65536]; long size = 0; int count;
            while ((count = in.read(buffer)) != -1) {
                if ((size += count) > DocxPackage.MAX_FILE_BYTES) throw new DocumentException("FILE_TOO_LARGE", "单个 Word 文件不能超过 100 MB");
                out.write(buffer, 0, count);
            }
        }
    }
    private void writeManifest(Path job, Map<String, Object> manifest) throws IOException {
        Path tmp = job.resolve("manifest.json.tmp"); mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), manifest);
        try { Files.move(tmp, job.resolve("manifest.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException e) { Files.move(tmp, job.resolve("manifest.json"), StandardCopyOption.REPLACE_EXISTING); }
    }
    static String sha256(Path path) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(path)) { byte[] b = new byte[65536]; int n; while ((n = in.read(b)) != -1) md.update(b, 0, n); }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static byte[] digest(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
