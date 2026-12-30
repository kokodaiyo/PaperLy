package cn.paperly.documents;

import org.w3c.dom.Element;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Extract only the content cells of the school template from the final Word. */
public final class ReportSummaryText {
    private static final int MAX_XML_BYTES = 8 * 1024 * 1024;
    private static final Pattern PRIVATE_LINE = Pattern.compile(
            "^(?:学生)?(?:姓\\s*名|学\\s*号|学\\s*院|专\\s*业|班\\s*级|指导老?师|导师|课程成绩|导师评语|指导教师评语|答辩评语)\\s*[:：].*");

    public record Paragraph(String id, String sectionId, String sectionTitle, String text) {}
    private record Section(String id, String title, List<String> paragraphs) {}

    public List<Paragraph> read(Path word) throws IOException {
        return read(word, false);
    }

    /** Keep each work-plan cell separately addressable for version comparison. */
    public List<Paragraph> readForRevision(Path word) throws IOException {
        return read(word, true);
    }

    private List<Paragraph> read(Path word, boolean revision) throws IOException {
        var body = Xml.first(readMainDocument(word), "body");
        if (body == null) throw unsupported();
        var sections = new LinkedHashMap<String, Section>();
        for (Element table : Xml.children(body, "tbl")) {
            var rows = Xml.children(table, "tr");
            if (rows.isEmpty()) continue;
            if (readPlan(rows, sections, revision)) continue;
            // In older generated Word files sections four and five can share the same table.
            for (Element row : rows) {
                for (Element cell : Xml.children(row, "tc")) readSection(cell, sections, revision);
            }
        }
        if (sections.size() != 6) throw unsupported();
        var paragraphs = new ArrayList<Paragraph>();
        for (var section : sections.values()) {
            for (int i = 0; i < section.paragraphs().size(); i++) {
                paragraphs.add(new Paragraph(section.id() + "." + (i + 1), section.id(), section.title(),
                        section.paragraphs().get(i)));
            }
        }
        return List.copyOf(paragraphs);
    }

    private static Element readMainDocument(Path word) throws IOException {
        try (var zip = new ZipFile(word.toFile())) {
            var entry = zip.getEntry("word/document.xml");
            if (entry == null || entry.getSize() > MAX_XML_BYTES) throw unsupported();
            try (var input = zip.getInputStream(entry)) {
                byte[] xml = input.readNBytes(MAX_XML_BYTES + 1);
                if (xml.length > MAX_XML_BYTES) throw unsupported();
                return Xml.parse(xml).getDocumentElement();
            }
        }
    }

    private static void readSection(Element cell, LinkedHashMap<String, Section> sections, boolean revision) {
        Element heading = Xml.first(cell, "p");
        if (heading == null) return;
        String title = Xml.text(heading).strip();
        for (int index = 0; index < TemplateFormat.MAIN.length; index++) {
            String expected = TemplateFormat.MAIN[index];
            if (!title.equals(expected) && !title.startsWith(expected + "（") && !title.startsWith(expected + "(")) continue;
            var lines = new ArrayList<String>();
            for (Element child : Xml.children(cell, null)) {
                if (child != heading) collect(child, lines, revision);
            }
            String id = Integer.toString(index + 1);
            var section = new Section(id, expected, List.copyOf(lines));
            if (sections.putIfAbsent(id, section) != null) throw unsupported();
            return;
        }
    }

    private static boolean readPlan(List<Element> rows, LinkedHashMap<String, Section> sections, boolean revision) {
        var titleCells = Xml.children(rows.get(0), "tc");
        if (titleCells.size() != 1 || !Xml.text(titleCells.get(0)).strip().equals("工作计划")) return false;
        if (rows.size() < 3 || !Xml.children(rows.get(1), "tc").stream().map(Xml::text).map(String::strip).toList()
                .equals(List.of("时间", "研究内容", "预期效果"))) throw unsupported();
        var lines = new ArrayList<String>();
        for (Element row : rows.subList(2, rows.size())) {
            var cells = Xml.children(row, "tc");
            if (cells.size() != 3) throw unsupported();
            if (revision) {
                for (Element cell : cells) collect(cell, lines, true);
                continue;
            }
            var fields = new ArrayList<String>();
            collectPlanField(cells.get(1), "拟开展工作", fields);
            collectPlanField(cells.get(2), "预期效果", fields);
            if (!fields.isEmpty()) lines.add(String.join("；", fields));
        }
        if (sections.putIfAbsent("6", new Section("6", "工作计划", List.copyOf(lines))) != null)
            throw unsupported();
        return true;
    }

    private static void collectPlanField(Element cell, String label, List<String> lines) {
        var values = new ArrayList<String>();
        collect(cell, values, false);
        if (!values.isEmpty()) lines.add(label + "：" + String.join(" ", values));
    }

    private static void collect(Element element, List<String> lines, boolean revision) {
        if (!Xml.W.equals(element.getNamespaceURI())) return;
        if ("p".equals(element.getLocalName())) {
            var text = new StringBuilder();
            appendVisibleText(element, text);
            String value = text.toString().strip();
            if (!value.isEmpty() && !PRIVATE_LINE.matcher(value).matches()) lines.add(value);
        } else if (List.of("tbl", "tr", "tc").contains(element.getLocalName())) {
            if ("tbl".equals(element.getLocalName())) {
                var firstRow = Xml.first(element, "tr");
                if (firstRow != null && Xml.children(firstRow, "tc").stream().map(Xml::text).map(String::strip).toList()
                        .containsAll(List.of("课程名称", "成绩"))) return;
            }
            if ("tr".equals(element.getLocalName()) && !revision) {
                var cells = new ArrayList<String>();
                for (Element cell : Xml.children(element, "tc")) {
                    var values = new ArrayList<String>();
                    collect(cell, values, false);
                    if (!values.isEmpty()) cells.add(String.join(" ", values));
                }
                if (!cells.isEmpty()) lines.add(String.join(" | ", cells));
            } else {
                for (Element child : Xml.children(element, null)) collect(child, lines, revision);
            }
        }
    }

    private static void appendVisibleText(Element element, StringBuilder text) {
        if (!Xml.W.equals(element.getNamespaceURI())) return;
        switch (element.getLocalName()) {
            case "t" -> text.append(element.getTextContent());
            case "tab", "br", "cr" -> text.append(' ');
            case "p", "r", "hyperlink", "ins", "smartTag", "sdt", "sdtContent" -> {
                for (Element child : Xml.children(element, null)) appendVisibleText(child, text);
            }
            default -> { }
        }
    }

    private static DocumentException unsupported() {
        return new DocumentException("SUMMARY_WORD_FORMAT", "无法识别开题报告的正文或工作计划");
    }
}
