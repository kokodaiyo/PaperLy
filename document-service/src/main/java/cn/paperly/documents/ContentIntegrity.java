package cn.paperly.documents;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.w3c.dom.*;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;

/** Independent before/after traversal: text, image identity and character attachment are checked. */
final class ContentIntegrity {
    record Picture(int characterOffset, String sha256, String kind, Object attachment, long width, long height) { }
    record Event(String kind, String text, List<Picture> pictures) { }
    private final Map<Integer, List<Event>> sources = new LinkedHashMap<>();
    void register(int section, DocxPackage pkg, Element body) { sources.put(section, snapshot(pkg, Xml.children(body, null))); }
    void verify(DocxPackage output, List<Element> cells, List<Element> groups, List<Element> closingParagraphs, Path evidence) throws IOException {
        // Check the serialized package XML, not just the mutable nodes used by the importer.
        Set<String> groupPaths = new HashSet<>(); for (Element group : groups) groupPaths.add(TemplateFormat.location(group));
        Set<String> closingPaths = new HashSet<>(); for (Element p : closingParagraphs) closingPaths.add(TemplateFormat.location(p));
        Set<String> transparent = new HashSet<>(groupPaths); transparent.addAll(closingPaths);
        Document document = output.xml("word/document.xml"); List<Map<String, Object>> report = new ArrayList<>();
        for (int section = 1; section <= cells.size(); section++) {
            String title = Xml.text(Xml.first(cells.get(section - 1), "p"));
            Element cell = Xml.all(document, "tc").stream().filter(c -> Xml.text(Xml.first(c, "p")).equals(title)).findFirst().orElseThrow();
            List<Element> blocks = new ArrayList<>(Xml.children(cell, null)); blocks.remove(Xml.first(cell, "tcPr")); blocks.remove(Xml.first(cell, "p"));
            List<Event> expected = sources.get(section), actual = snapshot(output, blocks, transparent);
            // Word requires a closing paragraph after a table; it is the sole permitted added empty block.
            if (!expected.isEmpty() && (expected.get(expected.size() - 1).kind().equals("/tbl") || blocks.size() > 1 && groupPaths.contains(TemplateFormat.location(blocks.get(blocks.size() - 2)))) && actual.size() == expected.size() + 1 && actual.get(actual.size() - 1).equals(new Event("p", "", List.of())))
                actual = actual.subList(0, actual.size() - 1);
            report.add(compare(section, expected, actual));
        }
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(evidence.toFile(), Map.of("status", "PASSED", "sections", report, "floatingLayoutGroups", groupPaths, "generatedClosingParagraphs", closingPaths,
                "floatingGroupPolicy", "borderless cantSplit row; no text/image reordering; short anchor paragraphs include subsequent wrap text",
                "scope", "serialized XML order, image bytes, character offsets, floating anchor/wrap properties; PDF coordinates tested separately"));
    }
    static Map<String, Object> compare(int section, List<Event> expected, List<Event> actual) {
        if (expected.size() != actual.size()) throw mismatch(section, "内容块数量变化");
        List<Map<String, Object>> pictures = new ArrayList<>(); int numbered = 0;
        for (int i = 0; i < expected.size(); i++) {
            Event s = expected.get(i), o = actual.get(i);
            if (!s.kind().equals(o.kind())) throw mismatch(section, "段落或表格次序变化：" + i);
            if (!s.text().equals(o.text())) {
                if (!s.pictures().isEmpty() || !o.pictures().isEmpty() || !numberingOnly(s.text(), o.text())) throw mismatch(section, "文字次序或内容变化：" + i);
                numbered++;
            }
            if (s.pictures().size() != o.pictures().size()) throw mismatch(section, "图片数量变化：" + i);
            for (int j = 0; j < s.pictures().size(); j++) {
                Picture a = s.pictures().get(j), b = o.pictures().get(j);
                if (a.characterOffset() != b.characterOffset() || !a.sha256().equals(b.sha256()) || !a.kind().equals(b.kind()) ||
                        !a.attachment().equals(b.attachment())) throw mismatch(section, "图片身份、字符锚点或环绕改变：" + i + "/" + j);
                pictures.add(Map.of("event", i, "occurrence", j, "sha256", a.sha256(), "characterOffset", a.characterOffset(), "kind", a.kind(),
                        "sourceSizeEmu", List.of(a.width(), a.height()), "outputSizeEmu", List.of(b.width(), b.height()),
                        "precedingText", i > 0 ? expected.get(i - 1).text() : "", "followingText", i + 1 < expected.size() ? expected.get(i + 1).text() : ""));
            }
        }
        return Map.of("section", section, "status", "PASSED", "events", expected.size(), "numberingChanges", numbered, "pictures", pictures);
    }
    private static boolean numberingOnly(String before, String after) {
        if (after.replaceFirst("^(?:\\d+\\.\\d+\\s*|（\\d+）)", "").equals(before)) return true;
        return before.matches("^[图表][:：].*") && after.startsWith(before.substring(0, 1)) &&
                after.replaceFirst("^[图表]\\s*\\d+\\s*", "").equals(before.substring(2));
    }
    static List<Event> snapshot(DocxPackage pkg, List<Element> blocks) {
        return snapshot(pkg, blocks, Set.of());
    }
    static List<Event> snapshot(DocxPackage pkg, List<Element> blocks, Set<String> groups) {
        Map<String, String> relationships = new HashMap<>();
        if (pkg.has("word/_rels/document.xml.rels")) for (Element r : Xml.children(pkg.xml("word/_rels/document.xml.rels").getDocumentElement(), null))
            relationships.put(r.getAttribute("Id"), r.getAttribute("Target"));
        List<Event> result = new ArrayList<>(); for (Element block : blocks) visit(pkg, relationships, block, result, groups); return result;
    }
    private static void visit(DocxPackage pkg, Map<String, String> relationships, Element e, List<Event> events, Set<String> groups) {
        if (e.getLocalName().equals("p") && groups.contains(TemplateFormat.location(e))) return;
        if (e.getLocalName().equals("tbl") && groups.contains(TemplateFormat.location(e))) {
            Element content = Xml.first(Xml.first(e, "tr"), "tc");
            for (Element child : Xml.children(content, null)) visit(pkg, relationships, child, events, groups);
            return;
        }
        if (!Xml.W.equals(e.getNamespaceURI())) return;
        if (e.getLocalName().equals("p")) {
            StringBuilder text = new StringBuilder(); List<Picture> pictures = new ArrayList<>(); scanParagraph(pkg, relationships, e, text, pictures);
            events.add(new Event("p", text.toString(), pictures));
        } else if (Set.of("tbl", "tr", "tc").contains(e.getLocalName())) {
            events.add(new Event(e.getLocalName(), "", List.of()));
            for (Element c : Xml.children(e, null)) visit(pkg, relationships, c, events, groups);
            events.add(new Event("/" + e.getLocalName(), "", List.of()));
        }
    }
    private static void scanParagraph(DocxPackage pkg, Map<String, String> relationships, Element e, StringBuilder text, List<Picture> pictures) {
        if (Xml.W.equals(e.getNamespaceURI())) {
            if (e.getLocalName().equals("pPr") || e.getLocalName().equals("rPr")) return;
            switch (e.getLocalName()) {
                case "t" -> text.append(e.getTextContent());
                case "tab" -> text.append('\t');
                case "br", "cr" -> text.append('\n');
                case "drawing" -> {
                    Element box = Xml.children(e, null).get(0), extent = DrawingLayout.child(box, DrawingLayout.WP, "extent");
                    Element blip = Xml.all(box, DrawingLayout.A, "blip").get(0);
                    String target = relationships.get(blip.getAttributeNS(Xml.R, "embed"));
                    if (target == null) throw new DocumentException("INVALID_DOCX", "图片关系缺失");
                    byte[] bytes = pkg.get(URI.create("word/document.xml").resolve(target).normalize().getPath());
                    List<Object> attachment = new ArrayList<>();
                    if (box.getLocalName().equals("anchor")) {
                        Map<String, String> attrs = new TreeMap<>();
                        for (int i = 0; i < box.getAttributes().getLength(); i++) {
                            Attr a = (Attr) box.getAttributes().item(i);
                            if (!a.getName().startsWith("xmlns") && !DrawingLayout.WP14.equals(a.getNamespaceURI())) attrs.put(a.getName(), a.getValue());
                        }
                        attachment.add(attrs);
                        for (Element c : Xml.children(box, null)) if (DrawingLayout.WP.equals(c.getNamespaceURI()) &&
                                !Set.of("extent", "docPr", "cNvGraphicFramePr").contains(c.getLocalName())) attachment.add(TemplateInventory.shape(c));
                    }
                    // Crop, rotation and flip are input content, not template paragraph formatting.
                    for (Element crop : Xml.all(box, DrawingLayout.A, "srcRect")) attachment.add(TemplateInventory.shape(crop));
                    for (Element xfrm : Xml.all(box, DrawingLayout.A, "xfrm")) {
                        Element copy = (Element) xfrm.cloneNode(true); Element ext = DrawingLayout.child(copy, DrawingLayout.A, "ext"); if (ext != null) copy.removeChild(ext);
                        attachment.add(TemplateInventory.shape(copy));
                    }
                    pictures.add(new Picture(text.length(), TemplateInventory.hash(bytes), box.getLocalName(), attachment,
                            Long.parseLong(extent.getAttribute("cx")), Long.parseLong(extent.getAttribute("cy"))));
                    return;
                }
            }
        }
        for (Element c : Xml.children(e, null)) scanParagraph(pkg, relationships, c, text, pictures);
    }
    private static DocumentException mismatch(int section, String detail) { return new DocumentException("CONTENT_ORDER_MISMATCH", "第" + section + "部分校验失败：" + detail); }
}
