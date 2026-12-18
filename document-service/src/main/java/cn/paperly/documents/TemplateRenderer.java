package cn.paperly.documents;

import org.w3c.dom.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Analyse before editing: formatting comes from the actual template, not generic defaults. */
public final class TemplateRenderer {
    public void render(Path template, ReportData data, Map<String, Path> sections, Path output) throws IOException {
        data.validate();
        DocxPackage pkg = DocxPackage.read(template); Document doc = pkg.xml("word/document.xml");
        Element body = Xml.first(doc.getDocumentElement(), "body"); TemplateFormat format = new TemplateFormat(pkg, doc);
        Element separator = Xml.children(body, "p").stream().filter(p -> Xml.all(p, "br").stream()
                .anyMatch(b -> "page".equals(b.getAttributeNS(Xml.W, "type")))).findFirst()
                .map(p -> (Element) p.cloneNode(true)).orElseThrow(() -> TemplateFormat.mismatch("缺少分页样例"));
        fillCover(body, data, format.contentWidth); fillCourses(format.courses, data.courses()); fillPlans(format.plans, data.plans());
        SectionImporter importer = new SectionImporter(pkg, doc, format);
        for (int i = 0; i < format.cells.size(); i++) {
            Element cell = format.cells.get(i), heading = Xml.first(cell, "p");
            for (Element child : Xml.children(cell, null)) if (child != heading && !child.getLocalName().equals("tcPr")) cell.removeChild(child);
            for (Element block : importer.read(sections.get(ReportData.SECTION_KEYS.get(i)), i + 1)) cell.appendChild(block);
            List<Element> content = Xml.children(cell, null);
            if (!content.get(content.size() - 1).getLocalName().equals("p")) cell.appendChild(Xml.paragraph(doc, ""));
            Element pp = Xml.prop(heading, "pPr"); Xml.value(pp, "keepLines", "true"); Xml.value(pp, "keepNext", "true");
        }
        splitSharedSectionTables(body, format);
        for (Element cell : format.cells) {
            Element row = (Element) cell.getParentNode(), table = (Element) row.getParentNode();
            TemplateFormat.replaceProperty(row, "trPr", format.fullPageRowProperties); pageBefore(body, table, separator);
        }
        pageBefore(body, format.plans, separator); importer.save();
        if (pkg.has("word/settings.xml")) {
            Document settings = pkg.xml("word/settings.xml"); Xml.value(settings.getDocumentElement(), "updateFields", "true"); pkg.putXml("word/settings.xml", settings);
        }
        for (Node node = format.plans.getNextSibling(); node != null;) {
            Node next = node.getNextSibling();
            if (node instanceof Element e && e.getLocalName().equals("p") && Xml.text(e).isBlank() && Xml.all(e, "sectPr").isEmpty()) body.removeChild(e);
            node = next;
        }
        FloatingFlow flow = new FloatingFlow(format); for (Element cell : format.cells) flow.apply(cell);
        pkg.putXml("word/document.xml", doc);
        // Verify final section bodies after pagination/table splitting and relationship persistence.
        importer.integrity.verify(pkg, format.cells, flow.groups, flow.closingParagraphs, output.toAbsolutePath().getParent().resolve("content-integrity.json"));
        format.writeEvidence(output.toAbsolutePath().getParent().resolve("template-analysis.json"), ReportGenerator.sha256(template), pkg);
        pkg.write(output);
    }
    private void fillCover(Element body, ReportData data, int contentWidth) {
        var info = data.basicInfo();
        Map<String, String> values = Map.of("课题名称", info.topic(), "学号", info.studentNumber(), "姓名", info.name(),
                "学院", info.college(), "专业", info.major(), "班级", info.className(), "指导老师", info.supervisor());
        Set<String> filled = new HashSet<>(); boolean date = false;
        for (Element p : Xml.children(body, "p")) {
            String text = Xml.text(p); int colon = Math.max(text.indexOf(':'), text.indexOf('：'));
            if (colon >= 0) {
                String key = text.substring(0, colon).replaceAll("\\s", "");
                if (values.containsKey(key)) {
                    if (!filled.add(key)) throw TemplateFormat.mismatch("封面字段重复：" + key);
                    int start = colon + 1; while (start < text.length() && Character.isWhitespace(text.charAt(start))) start++;
                    int end = text.length(); while (end > start && Character.isWhitespace(text.charAt(end - 1))) end--;
                    replaceRange(p, start, end, values.get(key));
                    CoverFieldLayout.apply(p, key, contentWidth);
                }
            } else if (text.replaceAll("\\s", "").matches("\\d{4}年\\d{1,2}月\\d{1,2}日")) {
                Xml.replaceText(p, data.reportDate().format(DateTimeFormatter.ofPattern("yyyy年M月d日"))); date = true;
            }
        }
        if (!filled.equals(values.keySet()) || !date) throw TemplateFormat.mismatch("封面需要七个基本信息字段和报告日期");
    }
    /** Replace only value text across runs, retaining labels, underline drawings and formatted padding. */
    static void replaceRange(Element p, int start, int end, String replacement) {
        int position = 0; boolean inserted = false;
        for (Element text : Xml.all(p, "t")) {
            String value = text.getTextContent(); int next = position + value.length();
            if (next > start && position < end || !inserted && start == end && next >= start) {
                int from = Math.max(0, start - position), to = Math.min(value.length(), end - position);
                text.setTextContent(value.substring(0, from) + (inserted ? "" : replacement) + value.substring(Math.max(from, to)));
                text.setAttributeNS(javax.xml.XMLConstants.XML_NS_URI, "xml:space", "preserve"); inserted = true;
            }
            position = next;
        }
        if (!inserted) throw TemplateFormat.mismatch("封面字段没有可替换的值位置");
    }
    private void fillCourses(Element table, List<ReportData.Course> courses) {
        List<Element> rows = Xml.children(table, "tr"); if (rows.size() < 2) throw TemplateFormat.mismatch("课程表缺少样例行");
        Element header = rows.get(0), prototype = (Element) rows.get(1).cloneNode(true);
        for (int i = 1; i < rows.size(); i++) table.removeChild(rows.get(i)); repeat(header);
        for (var course : courses) {
            Element row = (Element) prototype.cloneNode(true);
            TemplateFormat.replaceProperty(row, "trPr", Xml.first(header, "trPr")); Xml.removeAll(Xml.first(row, "trPr"), "tblHeader");
            List<Element> cells = Xml.children(row, "tc"), headCells = Xml.children(header, "tc");
            for (int col = 0; col < cells.size(); col++) {
                Element cp = Xml.prop(cells.get(col), "tcPr"), hp = Xml.first(headCells.get(col), "tcPr");
                for (String property : List.of("tcW", "tcMar", "vAlign")) TemplateFormat.replaceProperty(cp, property, Xml.first(hp, property));
            }
            fillRow(row, List.of(course.name(), course.credits().stripTrailingZeros().toPlainString(), course.grade())); table.appendChild(row);
        }
    }
    private void fillPlans(Element table, List<ReportData.Plan> plans) {
        List<Element> rows = Xml.children(table, "tr"); if (rows.size() < 3) throw TemplateFormat.mismatch("计划表缺少样例行");
        Element prototype = (Element) rows.get(2).cloneNode(true);
        for (int i = 2; i < rows.size(); i++) table.removeChild(rows.get(i)); repeat(rows.get(0)); repeat(rows.get(1));
        var fmt = DateTimeFormatter.ofPattern("yyyy.MM.dd");
        for (var plan : plans) {
            Element row = (Element) prototype.cloneNode(true);
            fillRow(row, List.of(plan.startDate().format(fmt) + "—" + plan.endDate().format(fmt), plan.work(), plan.outcome())); table.appendChild(row);
        }
    }
    private void fillRow(Element row, List<String> values) {
        List<Element> cells = Xml.children(row, "tc"); if (cells.size() != values.size()) throw TemplateFormat.mismatch("数据表列数不匹配");
        for (int i = 0; i < cells.size(); i++) {
            Element cell = cells.get(i), p = Xml.first(cell, "p");
            for (Element e : Xml.children(cell, null)) if (e != p && !e.getLocalName().equals("tcPr")) cell.removeChild(e);
            Xml.replaceText(p, values.get(i));
        }
    }
    private void splitSharedSectionTables(Element body, TemplateFormat format) {
        Set<Element> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Element cell : format.cells) {
            Element row = (Element) cell.getParentNode(), table = (Element) row.getParentNode();
            if (seen.add(table)) continue;
            Element separate = (Element) table.cloneNode(false);
            for (Element child : Xml.children(table, null)) if (!child.getLocalName().equals("tr")) separate.appendChild(child.cloneNode(true));
            Element firstCell = Xml.first(Xml.first(table, "tr"), "tc");
            TemplateFormat.replaceProperty(cell, "tcPr", Xml.first(firstCell, "tcPr"));
            separate.appendChild(row); body.insertBefore(separate, table.getNextSibling()); seen.add(separate);
        }
    }
    private void pageBefore(Element body, Element table, Element prototype) {
        for (Node n = table.getPreviousSibling(); n instanceof Element e && e.getLocalName().equals("p") && Xml.text(e).isBlank() && Xml.all(e, "sectPr").isEmpty();) {
            Node previous = n.getPreviousSibling(); body.removeChild(n); n = previous;
        }
        Element separator = (Element) prototype.cloneNode(true);
        Xml.removeAll(separator, "br");
        Element pp = Xml.prop(separator, "pPr");
        Xml.value(pp, "pageBreakBefore", "true"); Xml.value(pp, "keepNext", "true");
        body.insertBefore(separator, table);
    }
    private void repeat(Element row) { Xml.value(Xml.prop(row, "trPr"), "tblHeader", "true"); }
}
