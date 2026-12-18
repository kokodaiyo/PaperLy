package cn.paperly.documents;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.w3c.dom.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/** Extracted, evidenced formatting contract. No fallback font sizes, line spacing or indents. */
final class TemplateFormat {
    enum Role { BODY, HEADING, SUBHEADING, REFERENCE_TITLE, REFERENCE, IMAGE, FIGURE_CAPTION, TABLE_CAPTION }
    static final Pattern NUMERIC_HEADING = Pattern.compile("^\\d+\\.\\d+(?:\\.\\d+)*[.、]?\\s*\\D.*");
    static final Pattern PAREN_HEADING = Pattern.compile("^[（(]\\d+[）)]\\s*.+");
    static final Pattern FIGURE_CAPTION = Pattern.compile("^图\\s*(?:\\d+|[:：])\\s*.*");
    static final Pattern TABLE_CAPTION = Pattern.compile("^表\\s*(?:\\d+|[:：])\\s*.*");
    private static final String[] MAIN = {"一、立题依据", "二、研究内容和目标", "三、研究方案设计及可行性分析", "四、本研究课题可能的创新之处", "五、研究基础与工作条件"};
    final List<Element> cells = new ArrayList<>();
    final Element courses, plans;
    final List<Element> tableSamples;
    private final Map<Element, String> tableLocations = new IdentityHashMap<>();
    final StyleResolver resolver;
    final List<EnumMap<Role, ParagraphFormat>> sections = new ArrayList<>();
    final EnumMap<Role, ParagraphFormat> global = new EnumMap<>(Role.class);
    final List<String> derivations = new ArrayList<>();
    final List<Sample> samples = new ArrayList<>();
    private final Map<Element, String> originalLocations = new IdentityHashMap<>();
    private final List<Applied> applications = new ArrayList<>();
    final TemplateInventory inventory;
    final List<DrawingLayout> drawings = new ArrayList<>();
    final int contentWidth, contentHeight;
    final Element fullPageRowProperties;
    private final List<Map<String, Object>> coverEvidence = new ArrayList<>(), mainEvidence = new ArrayList<>();
    private final Map<String, Object> formEvidence = new LinkedHashMap<>();
    TemplateFormat(DocxPackage pkg, Document document) {
        for (Element e : Xml.all(document, "p")) originalLocations.put(e, location(e));
        inventory = new TemplateInventory(pkg);
        resolver = new StyleResolver(pkg.xml("word/styles.xml"));
        Element body = Xml.first(document.getDocumentElement(), "body");
        List<Element> tables = Xml.children(body, "tbl");
        courses = tables.stream().filter(t -> firstText(t).equals("课程名称")).findFirst().orElseThrow(() -> mismatch("找不到课程表"));
        plans = tables.stream().filter(t -> firstText(t).equals("工作计划")).findFirst().orElseThrow(() -> mismatch("找不到工作计划表"));
        for (String title : MAIN) {
            List<Element> matches = Xml.all(body, "tc").stream().filter(c -> {
                Element p = Xml.first(c, "p"); return p != null && Xml.text(p).startsWith(title);
            }).toList();
            if (matches.size() != 1) throw mismatch("栏目标题必须唯一：" + title);
            cells.add(matches.get(0));
        }
        tableSamples = new ArrayList<>();
        for (Element cell : cells) tableSamples.addAll(Xml.children(cell, "tbl"));
        for (Element table : tableSamples) tableLocations.put(table, location(table));
        if (tableSamples.isEmpty()) throw mismatch("正文中缺少表格格式样例");
        Element page = Xml.first(body, "sectPr"), size = Xml.first(page, "pgSz"), margins = Xml.first(page, "pgMar");
        contentWidth = integer(size, "w") - integer(margins, "left") - integer(margins, "right");
        contentHeight = integer(size, "h") - integer(margins, "top") - integer(margins, "bottom");
        Element pageRow = Xml.first(cells.get(0).getParentNode(), "trPr");
        if (pageRow == null || Xml.first(pageRow, "trHeight") == null) throw mismatch("完整正文页缺少行高样例");
        fullPageRowProperties = (Element) pageRow.cloneNode(true);
        for (Element p : Xml.children(body, "p")) if (Xml.text(p).matches(".*[:：].*")) {
            Map<String, Object> entry = new LinkedHashMap<>(paragraphEvidence(capture(p)));
            entry.put("field", Xml.text(p).split("[:：]", 2)[0].replaceAll("\\s", ""));
            entry.put("underlineDrawings", Xml.all(p, "urn:schemas-microsoft-com:vml", "shape").stream().filter(s -> s.getAttribute("type").endsWith("t32")).count());
            var slot = CoverFieldLayout.slot(p); entry.put("valueStartTwips", slot.startTwips()); entry.put("templateUnderlineEndTwips", slot.endTwips());
            entry.put("generatedUnderline", "native text underline with explicit tab stops"); coverEvidence.add(entry);
        }
        for (Element cell : cells) mainEvidence.add(paragraphEvidence(capture(Xml.first(cell, "p"))));
        for (var form : Map.of("courses", courses, "plans", plans).entrySet()) {
            Map<String, Object> geometry = new LinkedHashMap<>(); Element table = form.getValue();
            geometry.put("source", location(table)); geometry.put("tablePropertiesXml", fragment(Xml.first(table, "tblPr")));
            geometry.put("gridXml", fragment(Xml.first(table, "tblGrid")));
            geometry.put("rowPropertiesXml", Xml.children(table, "tr").stream().limit(3).map(r -> fragment(Xml.first(r, "trPr"))).toList());
            formEvidence.put(form.getKey(), geometry);
        }
        for (int i = 0; i < cells.size(); i++) {
            EnumMap<Role, ParagraphFormat> roles = new EnumMap<>(Role.class);
            String scope = ""; boolean afterFigure = false;
            for (Element p : Xml.children(cells.get(i), "p")) {
                String text = Xml.text(p).strip(); Role role = classifyTemplate(p, text);
                if (role == Role.HEADING) { scope = headingKey(text); afterFigure = false; }
                if (role != null) {
                    ParagraphFormat value = capture(p); roles.putIfAbsent(role, value); global.putIfAbsent(role, value);
                    samples.add(new Sample(i + 1, role, scope, afterFigure, value));
                    for (Element d : Xml.all(p, "drawing")) {
                        Element box = Xml.children(d, null).get(0);
                        if (!DrawingLayout.WP.equals(box.getNamespaceURI()) || !box.getLocalName().equals("inline"))
                            throw mismatch("模版独立图片需要嵌入型布局样例");
                        drawings.add(new DrawingLayout(box, resolver));
                    }
                    afterFigure = role == Role.FIGURE_CAPTION || role == Role.TABLE_CAPTION;
                }
            }
            sections.add(roles);
        }
        for (Role required : List.of(Role.BODY, Role.HEADING, Role.SUBHEADING, Role.IMAGE, Role.FIGURE_CAPTION, Role.REFERENCE_TITLE, Role.REFERENCE))
            if (!global.containsKey(required)) throw mismatch("无法提取所需格式样例：" + required);
        if (!global.containsKey(Role.TABLE_CAPTION)) {
            global.put(Role.TABLE_CAPTION, global.get(Role.FIGURE_CAPTION));
            derivations.add("模版没有独立表题样例：表题采用同模版图题的段落和文字格式，不采用程序默认格式。");
        }
        derivations.add("浮动图片及环绕文字使用无边框、零单元格边距、cantSplit行的布局组，防止外层长表格分页时图片上移；组内保留原段落、图片及环绕参数。独立嵌入图与紧随其后的图题设置keepNext。");
        derivations.add("独立图片按模版图片容器的实际左内边距定位；目标正文框存在不同的默认表格样式边距时，仅补偿图片段落左缩进，正文位置保持模版原样。独立图片宽度读取模版Drawing实际extent，不根据段落右缩进反推；独立嵌入图片统一按模版图片宽度等比缩放（包括较窄图片），超高时由高度上限限制；混排、表内和浮动图片不主动放大。浮动图保留段落/字符锚点和环绕，原页面绝对定位明确拒绝。");
        derivations.add("带句号、分号、叹号、换行或问句后续正文的括号编号段落按正文排版；Word显式标题和独立编号小标题使用标题格式，避免整段正文被编号识别规则加粗。");
        derivations.add("模版没有原生编号列表样例：列表沿用正文格式，编号位置取正文左缩进，文字位置取正文左缩进加首行缩进。");
        derivations.add("按用户要求五部分分别另起一页；共享表格中的第四、五部分拆成独立表格，沿用完整正文页的边框与最小行高。");
        derivations.add("封面按横线样例提取填写列位置和短字段最小线长，采用制表位及原生文字下划线替代浮动图形；课题名称使用填写列剩余宽度，避免文字与横线脱离。");
    }
    static String headingKey(String text) {
        var match = Pattern.compile("^\\d+\\.\\d+(?:\\.\\d+)*").matcher(text);
        return match.find() ? match.group() : "";
    }
    private Role classifyTemplate(Element p, String text) {
        if (!Xml.all(p, "drawing").isEmpty()) return Role.IMAGE;
        if (NUMERIC_HEADING.matcher(text).matches()) return Role.HEADING;
        if (PAREN_HEADING.matcher(text).matches()) return Role.SUBHEADING;
        if (FIGURE_CAPTION.matcher(text).matches()) return Role.FIGURE_CAPTION;
        if (TABLE_CAPTION.matcher(text).matches()) return Role.TABLE_CAPTION;
        if (text.equals("主要参考文献") || text.equals("参考文献")) return Role.REFERENCE_TITLE;
        if (text.matches("^\\[\\d+].*")) return Role.REFERENCE;
        if (text.length() > 40 && !text.matches("^[一二三四五]、.*")) return Role.BODY;
        return null;
    }
    ParagraphFormat capture(Element p) {
        Element run = Xml.children(p, "r").stream().filter(r -> !Xml.text(r).isBlank()).findFirst()
                .orElseGet(() -> Xml.first(p, "r"));
        return new ParagraphFormat(resolver.paragraph(p), resolver.run(p, run), originalLocations.getOrDefault(p, location(p)), resolver.chainIds(p));
    }
    ParagraphFormat get(int section, Role role) { return sections.get(section - 1).getOrDefault(role, global.get(role)); }
    ParagraphFormat select(int section, Role role, String heading, boolean afterFigure) {
        List<Sample> candidates = samples.stream().filter(s -> s.section() == section && s.role() == role && s.heading().equals(heading)).toList();
        if (candidates.isEmpty()) return get(section, role);
        return candidates.stream().filter(s -> s.afterFigure() == afterFigure).findFirst().orElse(candidates.get(0)).format();
    }
    DrawingLayout drawing(int section) {
        String prefix = location(cells.get(section - 1)) + "/";
        return drawings.stream().filter(d -> d.source.startsWith(prefix)).findFirst().orElse(drawings.get(0));
    }
    long columnWidth(int section) {
        int width = integer(Xml.first(Xml.first(cells.get(section - 1), "tcPr"), "tcW"), "w");
        return (width > 0 ? width : contentWidth) * 635L;
    }
    void applyParagraph(Element p, ParagraphFormat profile, boolean preserveEmphasis) {
        applications.add(new Applied(p, profile));
        replaceProperty(p, "pPr", profile.paragraph());
        for (Element run : Xml.all(p, "r")) {
            Element old = Xml.first(run, "rPr"); Element value = (Element) profile.run().cloneNode(true);
            if (old != null && preserveEmphasis) for (String key : List.of("b", "i", "vertAlign", "u")) {
                Element emphasis = Xml.first(old, key);
                if (emphasis != null) {
                    Element existing = Xml.first(value, key); if (existing != null) value.removeChild(existing);
                    value.appendChild(value.getOwnerDocument().importNode(emphasis, true));
                }
            }
            replaceProperty(run, "rPr", value);
        }
    }
    void applyList(Element p, int section, Element numberProperties) {
        ParagraphFormat profile = get(section, Role.BODY); applyParagraph(p, profile, true);
        Element pp = Xml.prop(p, "pPr"); replaceProperty(pp, "numPr", numberProperties);
        Element referenceIndent = Xml.first(profile.paragraph(), "ind");
        int left = integer(referenceIndent, "left"), first = integer(referenceIndent, "firstLine");
        if (first <= 0) throw mismatch("正文样例必须提供正数首行缩进，才能推导编号列表位置");
        Element indent = Xml.prop(pp, "ind");
        for (String key : List.of("leftChars", "firstLine", "firstLineChars", "hangingChars")) indent.removeAttributeNS(Xml.W, key);
        Xml.attr(indent, "left", Integer.toString(left + first)); Xml.attr(indent, "hanging", Integer.toString(first));
        Element tabs = StyleResolver.empty("tabs"), tab = Xml.add(tabs, "tab");
        Xml.attr(tab, "val", "num"); Xml.attr(tab, "pos", Integer.toString(left + first)); replaceProperty(pp, "tabs", tabs);
    }
    void applyTable(Element table) {
        Element grid = Xml.first(table, "tblGrid");
        int count = grid == null ? Xml.children(Xml.first(table, "tr"), "tc").size() : Xml.children(grid, "gridCol").size();
        Element sample = tableSamples.stream().filter(t -> Xml.children(Xml.first(t, "tblGrid"), "gridCol").size() == count)
                .findFirst().orElse(tableSamples.get(0));
        List<Element> sourceColumns = Xml.children(Xml.first(sample, "tblGrid"), "gridCol");
        int total = sourceColumns.stream().mapToInt(e -> integer(e, "w")).sum();
        int[] widths = new int[count];
        if (sourceColumns.size() == count) for (int i = 0; i < count; i++) widths[i] = integer(sourceColumns.get(i), "w");
        else {
            derivationOnce("正文表格列数没有对应样例时，在模版表格总宽度内均分列宽，保留合并关系。");
            Arrays.fill(widths, total / Math.max(1, count)); widths[count - 1] += total - Arrays.stream(widths).sum();
        }
        replaceProperty(table, "tblPr", Xml.first(sample, "tblPr"));
        Element replacement = StyleResolver.empty("tblGrid");
        for (int width : widths) Xml.attr(Xml.add(replacement, "gridCol"), "w", Integer.toString(width));
        replaceProperty(table, "tblGrid", replacement);
        List<Element> sampleRows = Xml.children(sample, "tr"), rows = Xml.children(table, "tr");
        for (int i = 0; i < rows.size(); i++) {
            Element row = rows.get(i), prototype = sampleRows.get(Math.min(i == 0 ? 0 : 1, sampleRows.size() - 1));
            if (Xml.first(prototype, "trPr") != null) replaceProperty(row, "trPr", Xml.first(prototype, "trPr"));
            if (i == 0) Xml.value(Xml.prop(row, "trPr"), "tblHeader", "true");
            List<Element> prototypeCells = Xml.children(prototype, "tc"); int col = 0;
            for (Element cell : Xml.children(row, "tc")) {
                Element oldPr = Xml.first(cell, "tcPr"), span = Xml.first(oldPr, "gridSpan"), merge = Xml.first(oldPr, "vMerge");
                int columns = span == null ? 1 : integer(span, "val");
                Element sourceCell = prototypeCells.get(Math.min(col, prototypeCells.size() - 1));
                replaceProperty(cell, "tcPr", Xml.first(sourceCell, "tcPr")); Element cp = Xml.prop(cell, "tcPr");
                Xml.removeAll(cp, "gridSpan"); Xml.removeAll(cp, "vMerge");
                if (span != null) cp.appendChild(cell.getOwnerDocument().importNode(span, true));
                if (merge != null) cp.appendChild(cell.getOwnerDocument().importNode(merge, true));
                int width = 0; for (int j = col; j < Math.min(widths.length, col + columns); j++) width += widths[j];
                Element cw = Xml.prop(cp, "tcW"); Xml.attr(cw, "w", Integer.toString(width)); Xml.attr(cw, "type", "dxa");
                for (Element p : Xml.children(cell, "p")) applyParagraph(p, capture(Xml.first(sourceCell, "p")), false);
                for (Element nested : Xml.children(cell, "tbl")) applyTable(nested);
                col += columns;
            }
        }
    }
    long imageWidth(int section) { return drawing(section).width; }
    long imageHeight(int section) {
        Element spacing = Xml.first(get(section, Role.BODY).paragraph(), "spacing");
        return (long) (contentHeight - 4 * integer(spacing, "line") - 2 * integer(spacing, "before")) * 635;
    }
    void writeEvidence(Path path, String templateHash, DocxPackage output) throws IOException {
        Map<String, Object> evidence = new LinkedHashMap<>(); evidence.put("templateSha256", templateHash);
        evidence.put("analysisVersion", 3); evidence.put("contentWidthTwips", contentWidth); evidence.put("contentHeightTwips", contentHeight);
        List<Object> extracted = new ArrayList<>();
        for (int i = 1; i <= cells.size(); i++) for (Role role : Role.values()) {
            ParagraphFormat p = get(i, role); Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("section", i); entry.put("role", role); entry.putAll(paragraphEvidence(p));
            entry.put("usesSharedTemplateExample", !sections.get(i - 1).containsKey(role));
            extracted.add(entry);
        }
        evidence.put("appliedParagraphFormats", applications.stream().map(a -> Map.of("output", location(a.paragraph()),
                "templateSource", a.profile().location(), "outputParagraphPropertiesXml", fragment(Xml.first(a.paragraph(), "pPr")))).toList());
        evidence.put("inventory", inventory.evidence(output));
        evidence.put("sectionCellMarginsTwips", cells.stream().map(c -> { var m = resolver.cellMargins(c); return List.of(m.left(), m.right()); }).toList());
        evidence.put("drawingFormats", drawings.stream().map(DrawingLayout::evidence).toList());
        evidence.put("allParagraphSamples", samples.stream().map(s -> {
            Map<String, Object> row = new LinkedHashMap<>(paragraphEvidence(s.format()));
            row.put("section", s.section()); row.put("role", s.role()); row.put("heading", s.heading()); row.put("afterFigureOrTableCaption", s.afterFigure()); return row;
        }).toList());
        Map<String, Set<Object>> variants = new LinkedHashMap<>();
        for (Sample sample : samples) variants.computeIfAbsent(sample.section() + ":" + sample.role(), k -> new HashSet<>())
                .add(List.of(TemplateInventory.shape(sample.format().paragraph()), TemplateInventory.shape(sample.format().run())));
        evidence.put("formatVariantCounts", variants.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().size())));
        evidence.put("selectionPolicy", "按部分、小节编号与图表题后上下文选择；同上下文仍有差异时使用其首个样例，全部差异在allParagraphSamples中保留待人工核查");
        evidence.put("paragraphFormats", extracted); evidence.put("derivations", derivations);
        evidence.put("coverFormats", coverEvidence); evidence.put("mainHeadingFormats", mainEvidence); evidence.put("formTableFormats", formEvidence);
        evidence.put("fullPageRowPropertiesXml", fragment(fullPageRowProperties));
        evidence.put("tableFormats", tableSamples.stream().map(t -> Map.of("source", tableLocations.get(t),
                "tablePropertiesXml", fragment(Xml.first(t, "tblPr")), "gridXml", fragment(Xml.first(t, "tblGrid")))).toList());
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(path.toFile(), evidence);
    }
    private Map<String, Object> paragraphEvidence(ParagraphFormat p) {
        return Map.of("source", p.location(), "styleChain", p.styles(), "paragraphPropertiesXml", fragment(p.paragraph()), "runPropertiesXml", fragment(p.run()));
    }
    private void derivationOnce(String text) { if (!derivations.contains(text)) derivations.add(text); }
    static String fragment(Element element) {
        if (element == null) return "";
        Document doc = Xml.parse(("<w:root xmlns:w=\"" + Xml.W + "\"/>").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        doc.replaceChild(doc.importNode(element, true), doc.getDocumentElement()); return new String(Xml.bytes(doc), java.nio.charset.StandardCharsets.UTF_8);
    }
    static void replaceProperty(Element element, String name, Element value) {
        Element previous = Xml.first(element, name); if (previous != null) element.removeChild(previous);
        if (value == null) return;
        Node copy = element.getOwnerDocument().importNode(value, true);
        if (name.equals("tblGrid")) {
            Element pr = Xml.first(element, "tblPr"); element.insertBefore(copy, pr == null ? element.getFirstChild() : pr.getNextSibling());
        } else element.insertBefore(copy, element.getFirstChild());
    }
    static int integer(Element e, String attribute) {
        if (e == null || !e.hasAttributeNS(Xml.W, attribute)) return 0;
        try { return Integer.parseInt(e.getAttributeNS(Xml.W, attribute)); }
        catch (NumberFormatException ex) { throw mismatch("格式数值无效：" + attribute); }
    }
    static String location(Element element) {
        List<String> parts = new ArrayList<>();
        for (Node node = element; node instanceof Element e; node = node.getParentNode()) {
            int index = 1;
            for (Node before = e.getPreviousSibling(); before != null; before = before.getPreviousSibling())
                if (before instanceof Element b && b.getTagName().equals(e.getTagName())) index++;
            parts.add(0, e.getTagName() + "[" + index + "]");
        }
        return "/" + String.join("/", parts);
    }
    private static String firstText(Element table) { return Xml.text(Xml.first(Xml.first(Xml.first(table, "tr"), "tc"), "p")); }
    static DocumentException mismatch(String detail) { return new DocumentException("TEMPLATE_MISMATCH", "无法从模版提取可靠格式：" + detail); }
    record Applied(Element paragraph, ParagraphFormat profile) { }
    record Sample(int section, Role role, String heading, boolean afterFigure, ParagraphFormat format) { }
    record ParagraphFormat(Element paragraph, Element run, String location, List<String> styles) { }
}
