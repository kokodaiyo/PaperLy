package cn.paperly.documents;

import java.nio.file.Path;

/** Uses the same importer as generation so unsupported content is rejected at upload time. */
public final class DocumentInputs {
    private DocumentInputs() {}
    public static void validateTemplate(Path template) {
        var pkg = DocxPackage.read(template);
        var doc = pkg.xml("word/document.xml");
        var format = new TemplateFormat(pkg, doc);
        var body = Xml.first(doc.getDocumentElement(), "body");
        var fields = new java.util.HashMap<String,Integer>();
        boolean date = false, pageBreak = false;
        for (var paragraph : Xml.children(body, "p")) {
            String text = Xml.text(paragraph);
            int colon = Math.max(text.indexOf(':'), text.indexOf('：'));
            if (colon >= 0) fields.merge(text.substring(0, colon).replaceAll("\\s", ""), 1, Integer::sum);
            if (text.replaceAll("\\s", "").matches("\\d{4}年\\d{1,2}月\\d{1,2}日")) date = true;
            if (Xml.all(paragraph, "br").stream().anyMatch(b -> "page".equals(b.getAttributeNS(Xml.W, "type")))) pageBreak = true;
        }
        for (String field : java.util.List.of("姓名","学号","学院","专业","班级","课题名称","指导老师"))
            if (fields.getOrDefault(field, 0) != 1) throw TemplateFormat.mismatch("封面字段必须存在且唯一：" + field);
        if (!date || !pageBreak) throw TemplateFormat.mismatch("缺少报告日期或分页样例");
        var courseRows = Xml.children(format.courses, "tr");
        var planRows = Xml.children(format.plans, "tr");
        if (courseRows.size() < 2 || planRows.size() < 3) throw TemplateFormat.mismatch("课程或计划表缺少数据样例行");
        if (Xml.children(courseRows.get(1), "tc").size() != 3 || Xml.children(planRows.get(2), "tc").size() != 3)
            throw TemplateFormat.mismatch("课程和计划数据样例必须为三列");
    }
    public static void validateSection(Path template, Path section, int index) {
        var pkg = DocxPackage.read(template);
        var doc = pkg.xml("word/document.xml");
        new SectionImporter(pkg, doc, new TemplateFormat(pkg, doc)).read(section, index);
    }
}
