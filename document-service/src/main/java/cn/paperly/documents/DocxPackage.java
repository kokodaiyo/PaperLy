package cn.paperly.documents;

import org.docx4j.openpackaging.packages.WordprocessingMLPackage;
import org.w3c.dom.Document;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Patch only editable ZIP parts: headers, footers and other opaque template parts stay byte-identical. */
final class DocxPackage {
    static final long MAX_FILE_BYTES = 100L * 1024 * 1024;
    private final Map<String, byte[]> parts = new LinkedHashMap<>();
    static DocxPackage read(Path path) { return read(path, MAX_FILE_BYTES); }
    static DocxPackage readGenerated(Path path) { return read(path, 512L * 1024 * 1024); }
    private static DocxPackage read(Path path, long maxBytes) {
        try {
            if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".docx"))
                throw new DocumentException("UNSUPPORTED_FILE_TYPE", "仅接受 .docx 文件");
            if (Files.size(path) > maxBytes) throw new DocumentException("FILE_TOO_LARGE", "Word 文件超出允许大小");
            DocxPackage pkg = new DocxPackage(); long total = 0;
            try (ZipFile zip = new ZipFile(path.toFile())) {
                var entries = zip.entries(); int count = 0;
                while (entries.hasMoreElements()) {
                    ZipEntry e = entries.nextElement(); if (e.isDirectory()) continue;
                    String name = e.getName();
                    if (++count > 4096 || name.startsWith("/") || name.contains("..") || name.contains("\\") || pkg.parts.containsKey(name))
                        throw new DocumentException("INVALID_DOCX", "Word 压缩包结构不受支持");
                    try (InputStream in = zip.getInputStream(e)) {
                        byte[] b = in.readNBytes(128 * 1024 * 1024 + 1);
                        total += b.length;
                        if (b.length > 128 * 1024 * 1024 || total > 512L * 1024 * 1024)
                            throw new DocumentException("FILE_TOO_COMPLEX", "Word 解压后过大，请压缩图片或拆减内容");
                        pkg.parts.put(name, b);
                    }
                }
            }
            if (!pkg.has("word/document.xml") || !pkg.has("[Content_Types].xml"))
                throw new DocumentException("INVALID_DOCX", "文件不是有效的 Word 文档");
            if (pkg.parts.keySet().stream().anyMatch(s -> s.contains("vbaProject") || s.startsWith("word/embeddings/")))
                throw new DocumentException("UNSUPPORTED_CONTENT", "请移除宏和嵌入附件，保留正文、表格及嵌入图片");
            // Reject DTDs/entities in every XML part before handing any of them to third-party readers.
            for (var entry : pkg.parts.entrySet())
                if (entry.getKey().endsWith(".xml") || entry.getKey().endsWith(".rels")) Xml.parse(entry.getValue());
            // Parse bounded package bytes rather than letting the library open an unchecked ZIP.
            WordprocessingMLPackage.load(new ByteArrayInputStream(pkg.zipBytes()));
            return pkg;
        } catch (DocumentException e) { throw e; }
        catch (Exception e) { throw new DocumentException("INVALID_DOCX", "Word 文件损坏、加密或无法读取，请另存为无密码 .docx 后重试", e); }
    }
    boolean has(String name) { return parts.containsKey(name); }
    byte[] get(String name) {
        byte[] b = parts.get(name); if (b == null) throw new DocumentException("INVALID_DOCX", "Word 引用的内容不存在"); return b;
    }
    Set<String> names() { return Collections.unmodifiableSet(parts.keySet()); }
    Document xml(String name) { return Xml.parse(get(name)); }
    void put(String name, byte[] bytes) { parts.put(name, bytes); }
    void putXml(String name, Document doc) { put(name, Xml.bytes(doc)); }
    byte[] zipBytes() throws IOException {
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            for (var entry : parts.entrySet()) {
                var ze = new ZipEntry(entry.getKey()); ze.setTime(0); zip.putNextEntry(ze);
                zip.write(entry.getValue()); zip.closeEntry();
            }
        } return out.toByteArray();
    }
    void write(Path path) throws IOException { Files.write(path, zipBytes(), StandardOpenOption.CREATE_NEW); }
}
