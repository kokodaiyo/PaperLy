package cn.paperly.documents;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DocumentModuleTest {
    @TempDir Path temp;
    final ObjectMapper mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
    final Path root = Path.of("..").toAbsolutePath().normalize();
    ReportData sample() throws Exception { return mapper.readValue(root.resolve("examples/report.json").toFile(), ReportData.class); }
    Map<String, Path> files() {
        Map<String, Path> result = new LinkedHashMap<>();
        for (String key : ReportData.SECTION_KEYS) result.put(key, root.resolve("examples/sections/" + key + ".docx"));
        return result;
    }
    ReportData withCourses(List<ReportData.Course> courses) throws Exception {
        var d = sample(); return new ReportData(d.draftRevision(), d.basicInfo(), d.reportDate(), courses, d.plans(), d.sections());
    }
    @Test void validRetakeAndTextGrades() throws Exception { sample().validate(); }
    @Test void duplicatePassingCourseIsRejected() throws Exception {
        var c = new ReportData.Course("课程", BigDecimal.ONE, "通过");
        assertThrows(DocumentException.class, () -> withCourses(List.of(c, c)).validate());
    }
    @Test void duplicateFailedCourseIsRejected() throws Exception {
        var c = new ReportData.Course("课程", BigDecimal.ONE, "58");
        assertThrows(DocumentException.class, () -> withCourses(List.of(c, c)).validate());
    }
    @Test void invalidCreditsRejected() throws Exception {
        for (String value : List.of("0", "-1", "1.2"))
            assertThrows(DocumentException.class, () -> withCourses(List.of(new ReportData.Course("课程", new BigDecimal(value), "60"))).validate());
    }
    @Test void unknownAndOutOfRangeGradesRejected() throws Exception {
        for (String grade : List.of("101", "-1", "还行", "NaN"))
            assertThrows(DocumentException.class, () -> withCourses(List.of(new ReportData.Course("课程", BigDecimal.ONE, grade))).validate());
    }
    @Test void invalidPlanAndMissingSectionRejected() throws Exception {
        var d = sample(); var p = d.plans().get(0);
        assertThrows(DocumentException.class, () -> new ReportData(d.draftRevision(), d.basicInfo(), d.reportDate(), d.courses(),
                List.of(new ReportData.Plan(p.endDate(), p.startDate(), p.work(), p.outcome())), d.sections()).validate());
        assertThrows(DocumentException.class, () -> new ReportData(d.draftRevision(), d.basicInfo(), d.reportDate(), d.courses(), d.plans(), Map.of()).validate());
    }
    @Test void xmlEntitiesAreRejected() {
        assertThrows(DocumentException.class, () -> Xml.parse("<!DOCTYPE foo [<!ENTITY xxe SYSTEM 'file:///etc/passwd'>]><foo>&xxe;</foo>".getBytes()));
    }
    @Test void corruptOrPasswordProtectedWordRejected() throws Exception {
        Path path = temp.resolve("encrypted.docx"); Files.writeString(path, "not an OOXML ZIP");
        assertEquals("INVALID_DOCX", assertThrows(DocumentException.class, () -> DocxPackage.read(path)).code());
    }
    @Test void oversizedWordRejectedBeforeLoading() throws Exception {
        Path path = temp.resolve("huge.docx");
        try (var f = new java.io.RandomAccessFile(path.toFile(), "rw")) { f.setLength(DocxPackage.MAX_FILE_BYTES + 1); }
        assertEquals("FILE_TOO_LARGE", assertThrows(DocumentException.class, () -> DocxPackage.read(path)).code());
    }
    @Test void excessiveZipEntriesAreRejected() throws Exception {
        Path path = temp.resolve("too-many.docx");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(path))) {
            for (int i = 0; i < 4097; i++) { zip.putNextEntry(new java.util.zip.ZipEntry("part" + i)); zip.closeEntry(); }
        }
        assertEquals("INVALID_DOCX", assertThrows(DocumentException.class, () -> DocxPackage.read(path)).code());
    }
    @Test void maliciousXmlInAuxiliaryPartIsRejected() throws Exception {
        DocxPackage pkg = DocxPackage.read(files().get("rationale"));
        pkg.put("word/styles.xml", "<!DOCTYPE foo [<!ENTITY xxe SYSTEM 'file:///etc/passwd'>]><foo>&xxe;</foo>".getBytes());
        Path path = temp.resolve("unsafe.docx"); pkg.write(path);
        assertEquals("INVALID_DOCX", assertThrows(DocumentException.class, () -> DocxPackage.read(path)).code());
    }
    @Test void fillsTemplatePreservingFurnitureAndInputs() throws Exception {
        Path template = root.resolve("word模版.docx"), out = temp.resolve("report.docx");
        String before = ReportGenerator.sha256(template);
        new TemplateRenderer().render(template, sample(), files(), out);
        DocxPackage original = DocxPackage.read(template), assembled = DocxPackage.read(out);
        assertEquals(before, ReportGenerator.sha256(template));
        Set<String> edited = Set.of("word/document.xml", "word/styles.xml", "word/numbering.xml", "word/settings.xml", "word/_rels/document.xml.rels", "[Content_Types].xml");
        for (String name : original.names()) if (!edited.contains(name)) assertArrayEquals(original.get(name), assembled.get(name), name);
        Document document = assembled.xml("word/document.xml"); String text = Xml.text(document);
        for (String expected : List.of("测试学生", "2026000001", "计算机科学与技术", "2026级一班", "研究背景与意义", "研究方案与技术路线", "2026.12.16—2027.01.15")) assertTrue(text.contains(expected), expected);
        for (String removed : List.of("小红", "小鸣", "2025111111", "有效沟通技巧", "章节页眉不应进入完整报告", "内容内容内容", "Don't Mind the Gap")) assertFalse(text.contains(removed), removed);
        assertEquals(2, Xml.all(document, "sectPr").size());
        var body = Xml.first(document.getDocumentElement(), "body"); var tables = Xml.children(body, "tbl");
        assertEquals(5, Xml.children(tables.get(0), "tr").size());
        assertEquals(7, tables.size());
        assertEquals(4, Xml.children(tables.get(tables.size() - 1), "tr").size());
        assertFalse(Xml.all(document, "tblHeader").isEmpty());
        assertEquals("true", Xml.val(Xml.all(assembled.xml("word/settings.xml"), "updateFields").get(0)));
    }
    @Test void preservesImagesTablesNumberingAndAllRelationshipsResolve() throws Exception {
        Path out = temp.resolve("report.docx"); new TemplateRenderer().render(root.resolve("word模版.docx"), sample(), files(), out);
        DocxPackage assembled = DocxPackage.read(out); Document doc = assembled.xml("word/document.xml");
        assertEquals(2, Xml.all(doc, "drawing").size());
        assertTrue(Xml.all(doc, "tbl").size() > 6); // includes the table uploaded in design.docx
        assertFalse(Xml.all(doc, "vMerge").isEmpty());
        Set<String> ids = new HashSet<>();
        for (Element rel : Xml.children(assembled.xml("word/_rels/document.xml.rels").getDocumentElement(), null)) {
            assertTrue(ids.add(rel.getAttribute("Id")));
            if (!"External".equals(rel.getAttribute("TargetMode"))) {
                String path = java.net.URI.create("word/document.xml").resolve(rel.getAttribute("Target")).normalize().getPath();
                assertTrue(assembled.has(path), path);
            }
        }
        Set<String> styleNames = new HashSet<>();
        for (Element style : Xml.all(assembled.xml("word/styles.xml"), "style")) assertTrue(styleNames.add(style.getAttributeNS(Xml.W, "styleId")));
        for (int i = 1; i <= 5; i++) assertTrue(styleNames.contains("section" + i + "_ListNumber"));
        Set<String> nums = new HashSet<>();
        for (Element num : Xml.all(assembled.xml("word/numbering.xml"), "num")) assertTrue(nums.add(num.getAttributeNS(Xml.W, "numId")));
        for (Element numRef : Xml.all(assembled.xml("word/styles.xml"), "numId")) if (!Xml.val(numRef).equals("0")) assertTrue(nums.contains(Xml.val(numRef)), Xml.val(numRef));
        String wp = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing";
        Set<String> drawingIds = new HashSet<>();
        for (Element e : Xml.all(doc, wp, "docPr")) assertTrue(drawingIds.add(e.getAttribute("id")));
        var templatePackage = DocxPackage.read(root.resolve("word模版.docx"));
        var templateFormat = new TemplateFormat(templatePackage, templatePackage.xml("word/document.xml"));
        for (Element e : Xml.all(doc, wp, "extent")) assertTrue(Long.parseLong(e.getAttribute("cx")) <= templateFormat.contentWidth * 635L);
    }
    @Test void unsupportedFieldRejectedRatherThanDropped() throws Exception {
        DocxPackage pkg = DocxPackage.read(files().get("rationale")); Document doc = pkg.xml("word/document.xml");
        Xml.add(Xml.all(doc, "r").get(0), "instrText").setTextContent("REF example");
        pkg.putXml("word/document.xml", doc); Path field = temp.resolve("field.docx"); pkg.write(field);
        var sections = files(); sections.put("rationale", field);
        assertEquals("UNSUPPORTED_CONTENT", assertThrows(DocumentException.class,
                () -> new TemplateRenderer().render(root.resolve("word模版.docx"), sample(), sections, temp.resolve("out.docx"))).code());
    }
    @Test void templateMismatchRejected() throws Exception {
        DocxPackage pkg = DocxPackage.read(root.resolve("word模版.docx")); Document doc = pkg.xml("word/document.xml");
        Element table = Xml.all(doc, "tbl").get(0); table.getParentNode().removeChild(table);
        pkg.putXml("word/document.xml", doc); Path wrong = temp.resolve("template.docx"); pkg.write(wrong);
        assertEquals("TEMPLATE_MISMATCH", assertThrows(DocumentException.class,
                () -> new TemplateRenderer().render(wrong, sample(), files(), temp.resolve("out.docx"))).code());
    }
    @Test void emptySectionRejected() throws Exception {
        DocxPackage pkg = DocxPackage.read(files().get("rationale")); Document doc = pkg.xml("word/document.xml");
        Element body = Xml.first(doc.getDocumentElement(), "body");
        for (Element e : Xml.children(body, null)) if (!e.getLocalName().equals("sectPr")) body.removeChild(e);
        body.insertBefore(Xml.paragraph(doc, ""), body.getFirstChild());
        pkg.putXml("word/document.xml", doc); Path empty = temp.resolve("empty.docx"); pkg.write(empty);
        var sections = files(); sections.put("rationale", empty);
        assertEquals("EMPTY_SECTION", assertThrows(DocumentException.class,
                () -> new TemplateRenderer().render(root.resolve("word模版.docx"), sample(), sections, temp.resolve("out.docx"))).code());
    }
    @Test void converterUnavailableIsClearFailureAndScratchIsCleaned() throws Exception {
        var converter = new LibreOfficeConverter(temp.resolve("missing-binary").toString(), Duration.ofSeconds(2));
        assertEquals("CONVERTER_UNAVAILABLE", assertThrows(DocumentException.class,
                () -> converter.convert(root.resolve("word模版.docx"), temp.resolve("report.pdf"), sample())).code());
        try (var list = Files.list(temp)) { assertEquals(0, list.count()); }
    }
    @Test void conversionTimeoutTerminatesProcessAndCleansScratch() throws Exception {
        Path slow = temp.resolve("slow-converter"); Files.writeString(slow, "#!/bin/sh\nexec sleep 30\n"); assertTrue(slow.toFile().setExecutable(true));
        var converter = new LibreOfficeConverter(slow.toString(), Duration.ofMillis(200));
        assertEquals("PDF_TIMEOUT", assertThrows(DocumentException.class,
                () -> converter.convert(root.resolve("word模版.docx"), temp.resolve("report.pdf"), sample())).code());
        try (var list = Files.list(temp)) { assertEquals(1, list.count()); }
    }
    @Test void failedJobHasManifestAndRetryDoesNotOverwrite() throws Exception {
        var generator = new ReportGenerator(new TemplateRenderer(), new LibreOfficeConverter("/nonexistent/soffice", Duration.ofSeconds(1)), mapper);
        for (int i = 0; i < 2; i++) assertThrows(DocumentException.class, () -> generator.generate(root.resolve("word模版.docx"), sample(), root.resolve("examples"), temp));
        try (var jobs = Files.list(temp)) {
            var paths = jobs.toList(); assertEquals(2, paths.size());
            for (Path path : paths) {
                var manifest = mapper.readTree(path.resolve("manifest.json").toFile());
                assertEquals("FAILED", manifest.get("status").asText());
                assertEquals("CONVERTER_UNAVAILABLE", manifest.get("errorCode").asText());
                assertTrue(Files.exists(path.resolve("input/rationale.docx"))); assertFalse(Files.exists(path.resolve("report.pdf")));
            }
        }
    }
}
