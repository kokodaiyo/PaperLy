package cn.paperly.documents;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class TemplateFormattingTest {
    @TempDir Path temp;
    final Path root = Path.of("..").toAbsolutePath().normalize();
    final Path template = root.resolve("word模版.docx");
    ReportData sample() throws Exception { return JsonMapper.builder().addModule(new JavaTimeModule()).build().readValue(root.resolve("examples/report.json").toFile(), ReportData.class); }
    Map<String, Path> files() {
        Map<String, Path> result = new LinkedHashMap<>();
        for (String key : ReportData.SECTION_KEYS) result.put(key, root.resolve("examples/sections/" + key + ".docx"));
        return result;
    }
    Document render(Path source) throws Exception {
        Path out = temp.resolve(UUID.randomUUID() + ".docx"); new TemplateRenderer().render(source, sample(), files(), out);
        return DocxPackage.read(out).xml("word/document.xml");
    }
    Element paragraph(Document d, String text) { return Xml.all(d, "p").stream().filter(p -> Xml.text(p).equals(text)).findFirst().orElseThrow(() -> new AssertionError(text)); }
    Element body(Document d) { return Xml.first(d.getDocumentElement(), "body"); }
    @Test void coverValuesUseNativeUnderlinesAtTheExtractedTemplateColumn() throws Exception {
        Document original = DocxPackage.read(template).xml("word/document.xml"), result = render(template);
        for (String label : List.of("课题名称", "学号", "姓名", "学院", "专业", "班级", "指导老师")) {
            Element before = cover(original, label), after = cover(result, label);
            compareParagraphProperties(before, after, "spacing", "ind", "rPr");
            assertEquals("left", Xml.val(Xml.first(Xml.first(after, "pPr"), "jc")));
            assertTrue(Xml.all(after, "pict").isEmpty(), "Floating lines must not remain detached from value text");
            var slot = CoverFieldLayout.slot(before);
            assertEquals(Integer.toString(slot.startTwips()), Xml.first(Xml.first(Xml.first(after, "pPr"), "tabs"), "tab").getAttributeNS(Xml.W, "pos"));
            boolean afterTab = false; int characters = 0;
            for (Element run : Xml.children(after, "r")) {
                if (Xml.first(run, "tab") != null) { afterTab = true; continue; }
                if (afterTab && !Xml.text(run).isEmpty()) {
                    assertEquals("single", Xml.val(Xml.first(Xml.first(run, "rPr"), "u")), label); characters += Xml.text(run).length();
                }
            }
            assertTrue(characters > 0, label);
        }
        assertEquals(1, Xml.children(body(result), "p").stream().filter(p -> Xml.text(p).startsWith("课题名称")).count());
        assertFalse(Xml.text(result).contains("基于xxx的系统"));
    }
    private Element cover(Document d, String label) {
        return Xml.children(body(d), "p").stream().filter(p -> Xml.text(p).replaceAll("\\s", "").startsWith(label + ":")).findFirst().orElseThrow();
    }
    @Test void everyCourseRowUsesHeaderHeightAndColumnGeometry() throws Exception {
        Document result = render(template); Element table = Xml.children(body(result), "tbl").get(0);
        var rows = Xml.children(table, "tr"); Element header = rows.get(0);
        String height = Xml.val(Xml.first(Xml.first(header, "trPr"), "trHeight"));
        for (Element row : rows) {
            assertEquals(height, Xml.val(Xml.first(Xml.first(row, "trPr"), "trHeight")));
            var cells = Xml.children(row, "tc"); var head = Xml.children(header, "tc");
            for (int col = 0; col < cells.size(); col++) for (String key : List.of("tcW", "tcMar", "vAlign"))
                assertEquals(shape(Xml.first(Xml.first(head.get(col), "tcPr"), key)), shape(Xml.first(Xml.first(cells.get(col), "tcPr"), key)));
        }
    }
    @Test void headingBodyCaptionAndImageParagraphsUseActualTemplateProperties() throws Exception {
        DocxPackage pkg = DocxPackage.read(template); Document original = pkg.xml("word/document.xml"), result = render(template);
        TemplateFormat format = new TemplateFormat(pkg, original);
        Element originalHeading = Xml.children(format.cells.get(0), "p").get(1);
        Element generated = paragraph(result, "1.1 研究背景与意义");
        compareParagraphProperties(originalHeading, generated, "spacing", "ind", "jc");
        Element originalSubheading = Xml.children(format.cells.get(0), "p").stream().filter(p -> Xml.text(p).startsWith("（1）")).findFirst().orElseThrow();
        compareParagraphProperties(originalSubheading, paragraph(result, "（1）国内研究现状"), "spacing", "ind", "jc");
        Element text = paragraph(result, "本课题研究学生开题报告的规范化生成与审核。系统需要在保留正文、图片和表格的同时统一排版，并确保正式提交版本可以追溯。");
        compareParagraphProperties(Xml.children(format.cells.get(0), "p").get(2), text, "spacing", "ind", "jc");
        var rp = Xml.first(Xml.first(text, "r"), "rPr");
        assertEquals("Times New Roman", Xml.first(rp, "rFonts").getAttributeNS(Xml.W, "ascii"));
        // Normal size is inherited from the template; it was not 12pt in this supplied template.
        Element normal = Xml.all(pkg.xml("word/styles.xml"), "style").stream().filter(s -> "1".equals(s.getAttributeNS(Xml.W, "default")) && "paragraph".equals(s.getAttributeNS(Xml.W, "type"))).findFirst().orElseThrow();
        assertEquals(Xml.val(Xml.first(Xml.first(normal, "rPr"), "sz")), Xml.val(Xml.first(rp, "sz")));
        compareParagraphProperties(paragraph(original, "图 1 框架图"), paragraph(result, "图 1 文档生成与转换流程"), "spacing", "ind", "jc", "pStyle");
        compareParagraphProperties(paragraph(original, "图 1 框架图"), paragraph(result, "表 1 文档处理环节"), "spacing", "ind", "jc", "pStyle");
        for (Element image : Xml.all(result, "p")) if (!Xml.all(image, "drawing").isEmpty()) {
            Element prototype = Xml.children(format.cells.get(1), "p").stream().filter(p -> !Xml.all(p, "drawing").isEmpty()).findFirst().orElseThrow();
            compareParagraphProperties(prototype, image, "spacing", "jc");
            assertEquals(TemplateFormat.integer(Xml.first(Xml.first(prototype, "pPr"), "ind"), "right"), TemplateFormat.integer(Xml.first(Xml.first(image, "pPr"), "ind"), "right"));
        }
    }
    @Test void nativeListMarkersStayInsideTemplateBodyMargin() throws Exception {
        Document result = render(template); DocxPackage pkg = DocxPackage.read(template);
        TemplateFormat format = new TemplateFormat(pkg, pkg.xml("word/document.xml")); int items = 0;
        for (Element p : Xml.all(result, "p")) if (Xml.text(p).startsWith("验证输入") || Xml.text(p).startsWith("检查生成")) {
            Element pp = Xml.first(p, "pPr"), indent = Xml.first(pp, "ind"), reference = Xml.first(format.get(items / 2 + 1, TemplateFormat.Role.BODY).paragraph(), "ind");
            assertNotNull(Xml.first(pp, "numPr"));
            assertEquals(TemplateFormat.integer(reference, "left"), TemplateFormat.integer(indent, "left") - TemplateFormat.integer(indent, "hanging"));
            assertTrue(TemplateFormat.integer(indent, "left") > 0); assertFalse(indent.hasAttributeNS(Xml.W, "firstLineChars")); items++;
        }
        assertEquals(10, items);
    }
    @Test void nestedTablesUseTemplateBordersColumnWidthsAndTypography() throws Exception {
        DocxPackage pkg = DocxPackage.read(template); Document source = pkg.xml("word/document.xml"), result = render(template);
        TemplateFormat format = new TemplateFormat(pkg, source);
        Element expected = format.tableSamples.stream().filter(t -> Xml.children(Xml.first(t, "tblGrid"), "gridCol").size() == 3).findFirst().orElseThrow();
        Element actual = Xml.children(Xml.children(Xml.children(body(result), "tbl").get(3), "tr").get(0), "tc").get(0);
        actual = Xml.children(actual, "tbl").get(0);
        assertEquals(shape(Xml.first(expected, "tblPr")), shape(Xml.first(actual, "tblPr")));
        assertEquals(shape(Xml.first(expected, "tblGrid")), shape(Xml.first(actual, "tblGrid")));
        var expectedHeader = Xml.children(Xml.first(expected, "tr"), "tc"); var actualHeader = Xml.children(Xml.first(actual, "tr"), "tc");
        for (int i = 0; i < 3; i++) compareParagraphProperties(Xml.first(expectedHeader.get(i), "p"), Xml.first(actualHeader.get(i), "p"), "spacing", "jc", "snapToGrid");
        assertFalse(Xml.all(actual, "vMerge").isEmpty());
    }
    @Test void removingRequiredImageExampleRejectsTemplateInsteadOfUsingGenericDefaults() throws Exception {
        DocxPackage pkg = DocxPackage.read(template); Document doc = pkg.xml("word/document.xml"); Xml.removeAll(doc, "drawing");
        pkg.putXml("word/document.xml", doc); Path changed = temp.resolve("no-image-profile.docx"); pkg.write(changed);
        assertEquals("TEMPLATE_MISMATCH", assertThrows(DocumentException.class, () -> render(changed)).code());
    }
    @Test void changedTemplateFormattingChangesGeneratedFormatting() throws Exception {
        DocxPackage pkg = DocxPackage.read(template); Document doc = pkg.xml("word/document.xml");
        Element heading = paragraph(doc, "1.1 研究背景与意义"), pp = Xml.prop(heading, "pPr"), indent = Xml.prop(pp, "ind");
        Xml.attr(indent, "left", "900"); indent.removeAttributeNS(Xml.W, "leftChars"); Xml.attr(Xml.prop(pp, "spacing"), "line", "420");
        Xml.value(Xml.prop(Xml.first(heading, "r"), "rPr"), "sz", "30");
        Element course = Xml.children(body(doc), "tbl").get(0);
        Xml.attr(Xml.first(Xml.first(Xml.first(course, "tr"), "trPr"), "trHeight"), "val", "860");
        Xml.value(Xml.prop(paragraph(doc, "图 1 框架图"), "pPr"), "jc", "right");
        pkg.putXml("word/document.xml", doc); Path changed = temp.resolve("changed-template.docx"); pkg.write(changed);
        Document result = render(changed); Element outputHeading = paragraph(result, "1.1 研究背景与意义");
        assertEquals("900", Xml.first(Xml.first(outputHeading, "pPr"), "ind").getAttributeNS(Xml.W, "left"));
        assertEquals("420", Xml.first(Xml.first(outputHeading, "pPr"), "spacing").getAttributeNS(Xml.W, "line"));
        assertEquals("30", Xml.val(Xml.first(Xml.first(Xml.first(outputHeading, "r"), "rPr"), "sz")));
        assertEquals("right", Xml.val(Xml.first(Xml.first(paragraph(result, "图 1 文档生成与转换流程"), "pPr"), "jc")));
        for (Element row : Xml.children(Xml.children(body(result), "tbl").get(0), "tr")) assertEquals("860", Xml.val(Xml.first(Xml.first(row, "trPr"), "trHeight")));
    }
    @Test void analysisRecordsProvenanceAndSyntheticParagraphLabelsAreAbsent() throws Exception {
        Document result = render(template);
        var analysis = new com.fasterxml.jackson.databind.ObjectMapper().readTree(temp.resolve("template-analysis.json").toFile());
        assertEquals(ReportGenerator.sha256(template), analysis.get("templateSha256").asText()); assertEquals(3, analysis.get("analysisVersion").asInt());
        assertEquals(7, analysis.get("coverFormats").size()); assertEquals(5, analysis.get("mainHeadingFormats").size());
        for (var p : analysis.get("paragraphFormats")) assertTrue(p.get("source").asText().startsWith("/w:document[1]/w:body[1]/"));
        assertTrue(analysis.get("derivations").size() >= 2);
        for (Element p : Xml.all(result, "p")) assertFalse(Xml.text(p).matches("^第\\d+段.*"));
    }
    @Test void styleCascadeMergesCompositePropertiesAndIgnoresParagraphMarkColor() {
        String w = "xmlns:w=\"" + Xml.W + "\"";
        Document styles = Xml.parse(("<w:styles " + w + "><w:docDefaults><w:rPrDefault><w:rPr><w:sz w:val=\"20\"/></w:rPr></w:rPrDefault></w:docDefaults>" +
                "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:rPr><w:sz w:val=\"26\"/></w:rPr></w:style>" +
                "<w:style w:styleId=\"Base\"><w:basedOn w:val=\"Normal\"/><w:pPr><w:ind w:left=\"300\" w:right=\"400\"/><w:spacing w:line=\"300\" w:before=\"100\" w:after=\"50\"/></w:pPr></w:style>" +
                "<w:style w:styleId=\"Child\"><w:basedOn w:val=\"Base\"/><w:pPr><w:spacing w:before=\"200\"/></w:pPr></w:style></w:styles>").getBytes());
        Element p = Xml.parse(("<w:p " + w + "><w:pPr><w:pStyle w:val=\"Child\"/><w:ind w:firstLine=\"260\"/><w:rPr><w:color w:val=\"FF0000\"/></w:rPr></w:pPr><w:r><w:t>测试</w:t></w:r></w:p>").getBytes()).getDocumentElement();
        StyleResolver resolver = new StyleResolver(styles); Element pp = resolver.paragraph(p), run = resolver.run(p, Xml.first(p, "r"));
        assertEquals("300", Xml.first(pp, "ind").getAttributeNS(Xml.W, "left")); assertEquals("260", Xml.first(pp, "ind").getAttributeNS(Xml.W, "firstLine"));
        assertEquals("300", Xml.first(pp, "spacing").getAttributeNS(Xml.W, "line")); assertEquals("200", Xml.first(pp, "spacing").getAttributeNS(Xml.W, "before"));
        assertEquals("50", Xml.first(pp, "spacing").getAttributeNS(Xml.W, "after")); assertEquals("26", Xml.val(Xml.first(run, "sz"))); assertNull(Xml.first(run, "color"));
    }
    private void compareParagraphProperties(Element expected, Element actual, String... keys) {
        for (String key : keys) assertEquals(shape(Xml.first(Xml.first(expected, "pPr"), key)), shape(Xml.first(Xml.first(actual, "pPr"), key)), key);
    }
    /** Compare namespaces, values and children independently of XML attribute order/prefix declarations. */
    private Object shape(Element e) {
        if (e == null) return "absent";
        Map<String, String> attrs = new TreeMap<>();
        for (int i = 0; i < e.getAttributes().getLength(); i++) {
            Attr a = (Attr) e.getAttributes().item(i); if (!a.getName().startsWith("xmlns")) attrs.put(a.getNamespaceURI() + ":" + a.getLocalName(), a.getValue());
        }
        return List.of(e.getNamespaceURI() + ":" + e.getLocalName(), attrs, Xml.children(e, null).stream().map(this::shape).toList());
    }
}
