package cn.paperly.documents;

import org.w3c.dom.*;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;

/** Imports body blocks together with their dependent images, styles and numbering. No altChunk. */
final class SectionImporter {
    private final DocxPackage target;
    private final Document document, rels, types, styles, numbering;
    private final TemplateFormat format;
    private final int[] captionNumbers = {0, 0};
    private int relationshipId = 1, drawingId = 10000;
    final ContentIntegrity integrity = new ContentIntegrity();
    SectionImporter(DocxPackage target, Document document, TemplateFormat format) {
        this.target = target; this.document = document; this.format = format;
        rels = target.xml("word/_rels/document.xml.rels"); types = target.xml("[Content_Types].xml");
        styles = target.xml("word/styles.xml");
        if (!target.has("word/numbering.xml")) {
            target.put("word/numbering.xml", ("<w:numbering xmlns:w=\"" + Xml.W + "\"/>").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            relation(Xml.R + "/numbering", "numbering.xml", false);
            contentType("word/numbering.xml", "application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml");
        }
        numbering = target.xml("word/numbering.xml");
    }
    List<Element> read(Path path, int index) {
        DocxPackage source = DocxPackage.read(path); Document src = source.xml("word/document.xml");
        Element body = Xml.first(src.getDocumentElement(), "body");
        if (body == null) throw new DocumentException("INVALID_DOCX", "章节没有正文");
        for (String unsupported : List.of("altChunk", "object", "footnoteReference", "endnoteReference",
                "commentReference", "commentRangeStart", "commentRangeEnd", "ins", "del", "sdt", "instrText", "fldSimple", "txbxContent"))
            if (!Xml.all(body, unsupported).isEmpty())
                throw new DocumentException("UNSUPPORTED_CONTENT", "章节含暂不支持的内容（" + unsupported + "），请接受修订、移除批注或将域/引用转为普通文字后上传");
        if (Xml.text(body).isBlank() && Xml.all(body, "drawing").isEmpty() && Xml.all(body, "pict").isEmpty())
            throw new DocumentException("EMPTY_SECTION", "章节 Word 没有正文或图片");
        DrawingLayout.validate(body);
        integrity.register(index, source, body);
        String prefix = "section" + index + "_";
        Map<String, String> styleIds = new HashMap<>(), abstractIds = new HashMap<>(), numIds = new HashMap<>();
        Document srcStyles = source.has("word/styles.xml") ? source.xml("word/styles.xml") : null;
        Document srcNumbering = source.has("word/numbering.xml") ? source.xml("word/numbering.xml") : null;
        if (srcStyles != null) for (Element s : Xml.children(srcStyles.getDocumentElement(), "style"))
            styleIds.put(s.getAttributeNS(Xml.W, "styleId"), prefix + s.getAttributeNS(Xml.W, "styleId"));
        if (srcNumbering != null) {
            if (!Xml.all(srcNumbering, "numPicBullet").isEmpty())
                throw new DocumentException("UNSUPPORTED_CONTENT", "暂不支持图片项目符号，请改为普通项目符号");
            int abs = maxId(numbering, "abstractNum", "abstractNumId") + 1;
            int num = Math.max(1, maxId(numbering, "num", "numId") + 1);
            for (Element e : Xml.children(srcNumbering.getDocumentElement(), "abstractNum"))
                abstractIds.put(e.getAttributeNS(Xml.W, "abstractNumId"), Integer.toString(abs++));
            for (Element e : Xml.children(srcNumbering.getDocumentElement(), "num"))
                numIds.put(e.getAttributeNS(Xml.W, "numId"), Integer.toString(num++));
            for (Element e : Xml.children(srcNumbering.getDocumentElement(), null)) {
                if (!Set.of("abstractNum", "num").contains(e.getLocalName())) continue;
                Element copy = (Element) numbering.importNode(e, true);
                String key = copy.getLocalName().equals("num") ? "numId" : "abstractNumId";
                Xml.attr(copy, key, (key.equals("numId") ? numIds : abstractIds).get(copy.getAttributeNS(Xml.W, key)));
                remap(copy, styleIds, abstractIds, numIds);
                if (copy.getLocalName().equals("abstractNum")) {
                    // LibreOffice can coalesce distinct lists with the same nsid even after numId remapping.
                    Xml.value(copy, "nsid", String.format("%08X", 0x70000000 + index * 10000 + Integer.parseInt(copy.getAttributeNS(Xml.W, "abstractNumId"))));
                } else if (Xml.children(copy, "lvlOverride").isEmpty()) {
                    Element override = Xml.add(copy, "lvlOverride"); Xml.attr(override, "ilvl", "0");
                    String abstractId = Xml.val(Xml.first(copy, "abstractNumId"));
                    Element definition = Xml.children(numbering.getDocumentElement(), "abstractNum").stream()
                            .filter(a -> abstractId.equals(a.getAttributeNS(Xml.W, "abstractNumId"))).findFirst().orElse(null);
                    String start = definition == null || Xml.all(definition, "start").isEmpty() ? "1" : Xml.val(Xml.all(definition, "start").get(0));
                    Xml.value(override, "startOverride", start);
                }
                // abstractNum elements must precede num elements in the OOXML schema.
                Element before = copy.getLocalName().equals("abstractNum") ? Xml.first(numbering.getDocumentElement(), "num") : null;
                numbering.getDocumentElement().insertBefore(copy, before);
            }
        }
        if (srcStyles != null) for (Element e : Xml.children(srcStyles.getDocumentElement(), "style")) {
            Element copy = (Element) styles.importNode(e, true);
            Xml.attr(copy, "styleId", styleIds.get(e.getAttributeNS(Xml.W, "styleId")));
            copy.removeAttributeNS(Xml.W, "default");
            // LibreOffice identifies paragraph styles by display name as well as OOXML styleId.
            // Distinct ListNumber IDs with a shared "List Number" name otherwise continue across files.
            Element name = Xml.first(copy, "name");
            if (name != null) Xml.attr(name, "val", prefix + Xml.val(name));
            Xml.removeAll(copy, "aliases");
            remap(copy, styleIds, abstractIds, numIds); styles.getDocumentElement().appendChild(copy);
        }
        Document sourceRels = source.has("word/_rels/document.xml.rels") ? source.xml("word/_rels/document.xml.rels") : null;
        Map<String, String> importedRels = new HashMap<>();
        List<Element> blocks = new ArrayList<>();
        SectionLayout layout = new SectionLayout(format, styles, index, captionNumbers);
        for (Element e : Xml.children(body, null)) {
            if (e.getLocalName().equals("sectPr")) continue;
            if (!Set.of("p", "tbl").contains(e.getLocalName()))
                throw new DocumentException("UNSUPPORTED_CONTENT", "章节包含不支持的正文结构，请另存为标准 Word 段落和表格");
            Element copy = (Element) document.importNode(e, true);
            Xml.removeAll(copy, "sectPr"); Xml.removeAll(copy, "lastRenderedPageBreak");
            Xml.removeAll(copy, "bookmarkStart"); Xml.removeAll(copy, "bookmarkEnd");
            remap(copy, styleIds, abstractIds, numIds);
            importRelationships(copy, source, sourceRels, importedRels, prefix);
            layout.apply(copy);
            format.drawing(index).apply(copy, format.columnWidth(index), format.imageHeight(index), format.resolver.cellMargins(format.cells.get(index - 1)));
            blocks.add(copy);
        }
        // Keep a standalone inline figure with its immediately following caption.
        for (int i = 0; i + 1 < blocks.size(); i++) if (blocks.get(i).getLocalName().equals("p") && DrawingLayout.standaloneInline(blocks.get(i)) &&
                TemplateFormat.FIGURE_CAPTION.matcher(Xml.text(blocks.get(i + 1)).strip()).matches())
            Xml.value(Xml.prop(blocks.get(i), "pPr"), "keepNext", "true");
        return blocks;
    }
    void save() {
        target.putXml("word/_rels/document.xml.rels", rels); target.putXml("[Content_Types].xml", types);
        target.putXml("word/styles.xml", styles); target.putXml("word/numbering.xml", numbering);
    }
    private void remap(Element root, Map<String, String> styles, Map<String, String> abs, Map<String, String> nums) {
        for (String kind : List.of("pStyle", "rStyle", "tblStyle", "basedOn", "next", "link", "styleLink", "numStyleLink"))
            for (Element e : Xml.all(root, kind)) if (styles.containsKey(Xml.val(e))) Xml.attr(e, "val", styles.get(Xml.val(e)));
        for (Element e : Xml.all(root, "abstractNumId")) if (abs.containsKey(Xml.val(e))) Xml.attr(e, "val", abs.get(Xml.val(e)));
        for (Element e : Xml.all(root, "numId")) if (!Xml.val(e).equals("0") && nums.containsKey(Xml.val(e))) Xml.attr(e, "val", nums.get(Xml.val(e)));
    }
    private void importRelationships(Element root, DocxPackage src, Document srcRels, Map<String, String> mapping, String prefix) {
        List<Attr> attributes = new ArrayList<>();
        collectRelationshipAttributes(root, attributes);
        for (Attr attr : attributes) {
            String old = attr.getValue();
            if (!mapping.containsKey(old)) {
                Element relation = srcRels == null ? null : Xml.children(srcRels.getDocumentElement(), null).stream()
                        .filter(e -> old.equals(e.getAttribute("Id"))).findFirst().orElse(null);
                if (relation == null) throw new DocumentException("INVALID_DOCX", "章节图片或链接引用损坏");
                String type = relation.getAttribute("Type"), targetName = relation.getAttribute("Target");
                boolean external = "External".equals(relation.getAttribute("TargetMode"));
                if (external && type.equals(Xml.R + "/hyperlink")) {
                    URI uri;
                    try { uri = URI.create(targetName); } catch (Exception ex) { throw new DocumentException("INVALID_DOCX", "章节超链接无效"); }
                    if (!Set.of("https", "http", "mailto").contains(String.valueOf(uri.getScheme()).toLowerCase(Locale.ROOT)))
                        throw new DocumentException("UNSUPPORTED_CONTENT", "章节仅支持 http、https 和邮件超链接");
                    mapping.put(old, relation(type, targetName, true));
                } else if (!external && type.equals(Xml.R + "/image")) {
                    String part = URI.create("word/document.xml").resolve(targetName).normalize().getPath();
                    if (!part.startsWith("word/media/")) throw new DocumentException("INVALID_DOCX", "图片存储位置无效");
                    String ext = part.substring(part.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                    if (!Set.of("png", "jpg", "jpeg", "gif", "bmp", "tif", "tiff").contains(ext))
                        throw new DocumentException("UNSUPPORTED_CONTENT", "请将图片转换为 PNG 或 JPEG 等常见位图格式");
                    String dest = "word/media/" + prefix + old + "." + ext;
                    target.put(dest, src.get(part)); contentType(dest, findContentType(src, part, ext));
                    mapping.put(old, relation(type, dest.substring("word/".length()), false));
                } else throw new DocumentException("UNSUPPORTED_CONTENT", "章节包含外链图片、图表或嵌入对象，请转换为嵌入图片后重试");
            }
            attr.setValue(mapping.get(old));
        }
        for (Element box : Xml.all(root, DrawingLayout.WP, "inline")) remapDrawingMetadata(box);
        for (Element box : Xml.all(root, DrawingLayout.WP, "anchor")) remapDrawingMetadata(box);
        // Drawing and shape IDs must be unique across imported files.
        for (Element e : Xml.all(root, "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing", "docPr"))
            e.setAttribute("id", Integer.toString(drawingId++));
        for (Element e : Xml.all(root, "http://schemas.openxmlformats.org/drawingml/2006/picture", "cNvPr"))
            e.setAttribute("id", Integer.toString(drawingId++));
    }
    private void collectRelationshipAttributes(Element e, List<Attr> out) {
        var attrs = e.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) if (attrs.item(i) instanceof Attr a && Xml.R.equals(a.getNamespaceURI())) out.add(a);
        for (Element child : Xml.children(e, null)) collectRelationshipAttributes(child, out);
    }
    private String relation(String type, String name, boolean external) {
        String id;
        do { id = "rId" + relationshipId++; } while (hasRelationship(id));
        Element e = rels.createElementNS(Xml.REL, "Relationship"); e.setAttribute("Id", id);
        e.setAttribute("Type", type); e.setAttribute("Target", name); if (external) e.setAttribute("TargetMode", "External");
        rels.getDocumentElement().appendChild(e); return id;
    }
    private boolean hasRelationship(String id) { return Xml.children(rels.getDocumentElement(), null).stream().anyMatch(e -> id.equals(e.getAttribute("Id"))); }
    private void contentType(String part, String type) {
        Element e = types.createElementNS(Xml.CT, "Override"); e.setAttribute("PartName", "/" + part); e.setAttribute("ContentType", type);
        types.getDocumentElement().appendChild(e);
    }
    private String findContentType(DocxPackage src, String part, String ext) {
        for (Element e : Xml.children(src.xml("[Content_Types].xml").getDocumentElement(), null))
            if (("/" + part).equals(e.getAttribute("PartName")) || ext.equalsIgnoreCase(e.getAttribute("Extension")))
                return e.getAttribute("ContentType");
        throw new DocumentException("INVALID_DOCX", "图片缺少内容类型");
    }
    private int maxId(Document doc, String local, String attr) {
        return Xml.all(doc, local).stream().mapToInt(e -> Integer.parseInt(e.getAttributeNS(Xml.W, attr))).max().orElse(0);
    }
    private void remapDrawingMetadata(Element box) {
        for (String name : List.of("anchorId", "editId")) if (box.hasAttributeNS(DrawingLayout.WP14, name))
            box.setAttributeNS(DrawingLayout.WP14, "wp14:" + name, String.format("%08X", drawingId++));
    }
}
