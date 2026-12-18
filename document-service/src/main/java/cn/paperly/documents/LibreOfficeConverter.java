package cn.paperly.documents;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** One isolated LibreOffice profile per invocation; no shell interpretation of file names. */
public final class LibreOfficeConverter {
    private final String executable;
    private final Duration timeout;
    public LibreOfficeConverter(String executable, Duration timeout) {
        if (timeout.isZero() || timeout.isNegative()) throw new IllegalArgumentException("timeout must be positive");
        this.executable = executable; this.timeout = timeout;
    }
    public int convert(Path docx, Path pdf, ReportData data) throws IOException {
        if (Files.exists(pdf)) throw new DocumentException("OUTPUT_EXISTS", "目标 PDF 已存在，不能覆盖历史文件");
        Path scratch = Files.createTempDirectory(pdf.getParent(), ".convert-");
        Process process = null;
        try {
            Path profile = Files.createDirectory(scratch.resolve("profile"));
            ProcessBuilder pb = new ProcessBuilder(executable, "-env:UserInstallation=" + profile.toUri(),
                    "--headless", "--nologo", "--nodefault", "--nofirststartwizard", "--norestore",
                    "--convert-to", "pdf:writer_pdf_Export", "--outdir", scratch.toString(), docx.toString());
            pb.redirectErrorStream(true); pb.redirectOutput(scratch.resolve("conversion.log").toFile());
            configureFonts(pb, scratch);
            try { process = pb.start(); }
            catch (IOException e) { throw new DocumentException("CONVERTER_UNAVAILABLE", "无法启动 LibreOffice，请检查安装及 PAPERLY_SOFFICE 配置", e); }
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                terminate(process); throw new DocumentException("PDF_TIMEOUT", "PDF 转换超时，请压缩过大的图片后重试");
            }
            Path exported = scratch.resolve(docx.getFileName().toString().replaceFirst("(?i)\\.docx$", ".pdf"));
            if (process.exitValue() != 0 || !Files.isRegularFile(exported) || Files.size(exported) < 100)
                throw new DocumentException("PDF_CONVERSION_FAILED", "PDF 转换失败，请检查 Word 内容和转换环境");
            int pages = validatePdf(exported, data);
            Files.move(exported, pdf); return pages;
        } catch (InterruptedException e) {
            if (process != null) terminate(process); Thread.currentThread().interrupt();
            throw new DocumentException("JOB_INTERRUPTED", "文档任务被中断，请重新生成", e);
        } finally { deleteTree(scratch); }
    }
    private int validatePdf(Path pdf, ReportData data) throws IOException {
        try (var document = Loader.loadPDF(pdf.toFile())) {
            if (document.getNumberOfPages() == 0) throw new DocumentException("INVALID_PDF", "生成的 PDF 没有页面");
            String text = new PDFTextStripper().getText(document).replaceAll("\\s", "");
            for (String expected : List.of("开题报告", data.basicInfo().name(), data.basicInfo().studentNumber(),
                    "立题依据", "研究内容和目标", "研究方案设计", "创新之处", "研究基础与工作条件", "工作计划"))
                if (!text.contains(expected.replaceAll("\\s", "")))
                    throw new DocumentException("PDF_CONTENT_MISSING", "PDF 缺少必要内容，请检查中文字体及排版；本次生成不视为成功");
            return document.getNumberOfPages();
        }
    }
    private void configureFonts(ProcessBuilder pb, Path scratch) throws IOException {
        // The bundled headless build uses fontconfig on macOS and does not find macOS CJK fonts itself.
        // An explicit administrator fontconfig takes precedence. No fonts are downloaded or redistributed.
        if (pb.environment().containsKey("FONTCONFIG_FILE")) return;
        List<Path> dirs = new ArrayList<>();
        String custom = System.getenv("PAPERLY_FONT_DIR");
        if (custom != null && !custom.isBlank()) dirs.add(Path.of(custom).toAbsolutePath());
        if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac")) {
            dirs.add(Path.of("/System/Library/Fonts")); dirs.add(Path.of("/System/Library/Fonts/Supplemental"));
            dirs.add(Path.of("/Library/Fonts"));
        }
        if (dirs.isEmpty()) return;
        Path cache = Files.createDirectory(scratch.resolve("font-cache"));
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\"?><fontconfig>");
        for (Path dir : dirs) if (Files.isDirectory(dir)) xml.append("<dir>").append(escape(dir.toString())).append("</dir>");
        xml.append("<cachedir>").append(escape(cache.toString())).append("</cachedir>");
        xml.append("<alias><family>宋体</family><prefer><family>SimSun</family><family>Songti SC</family><family>Noto Serif CJK SC</family></prefer></alias>");
        xml.append("<alias><family>黑体</family><prefer><family>SimHei</family><family>Heiti SC</family><family>Noto Sans CJK SC</family></prefer></alias>");
        xml.append("<alias><family>楷体</family><prefer><family>KaiTi</family><family>Songti SC</family><family>Noto Serif CJK SC</family></prefer></alias>");
        xml.append("</fontconfig>");
        Path config = scratch.resolve("fonts.conf"); Files.writeString(config, xml, StandardCharsets.UTF_8);
        pb.environment().put("FONTCONFIG_FILE", config.toString());
    }
    private String escape(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }
    private void terminate(Process process) {
        try { process.descendants().forEach(ProcessHandle::destroyForcibly); }
        catch (RuntimeException unavailableProcessInventory) {
            // Some macOS sandboxes disallow sysctl process enumeration. Still terminate our own child.
        } finally { process.destroyForcibly(); }
        try { process.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var files = Files.walk(path)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
