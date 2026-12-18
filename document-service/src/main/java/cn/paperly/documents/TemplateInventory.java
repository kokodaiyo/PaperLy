package cn.paperly.documents;

import org.w3c.dom.*;
import java.security.*;
import java.util.*;

/** Full property inventory taken before editing, plus a byte-level preserve-only gate. */
final class TemplateInventory {
    private static final Set<String> EDITABLE = Set.of("word/document.xml", "word/styles.xml", "word/numbering.xml", "word/settings.xml", "word/_rels/document.xml.rels", "[Content_Types].xml");
    private final List<Map<String, Object>> properties = new ArrayList<>(), parts = new ArrayList<>();
    private final Map<String, String> preserve = new LinkedHashMap<>();
    TemplateInventory(DocxPackage pkg) {
        for (String name : pkg.names()) {
            String hash = hash(pkg.get(name)); boolean editable = EDITABLE.contains(name);
            parts.add(Map.of("part", name, "bytes", pkg.get(name).length, "sha256", hash, "policy", editable ? "editable" : "preserve-byte-identical"));
            if (!editable) preserve.put(name, hash);
            if (name.equals("word/document.xml") || name.matches("word/(?:header|footer).*\\.xml")) {
                Document doc = pkg.xml(name); StyleResolver resolver = new StyleResolver(pkg.xml("word/styles.xml"));
                scan(doc.getDocumentElement(), name, resolver);
            }
        }
    }
    private void scan(Element e, String part, StyleResolver resolver) {
        if (Xml.W.equals(e.getNamespaceURI()) && Set.of("p", "tbl", "tr", "tc", "sectPr").contains(e.getLocalName())) {
            Map<String, Object> row = new LinkedHashMap<>(); row.put("part", part); row.put("source", TemplateFormat.location(e)); row.put("kind", e.getLocalName());
            if (e.getLocalName().equals("p")) {
                row.put("directPropertiesXml", TemplateFormat.fragment(Xml.first(e, "pPr")));
                row.put("effectivePropertiesXml", TemplateFormat.fragment(resolver.paragraph(e)));
                row.put("styleChain", resolver.chainIds(e));
                row.put("runs", Xml.all(e, "r").stream().map(r -> Map.of("source", TemplateFormat.location(r),
                        "directPropertiesXml", TemplateFormat.fragment(Xml.first(r, "rPr")), "effectivePropertiesXml", TemplateFormat.fragment(resolver.run(e, r)))).toList());
                row.put("drawingsXml", Xml.all(e, "drawing").stream().map(TemplateFormat::fragment).toList());
                row.put("legacyShapesXml", Xml.all(e, "pict").stream().map(TemplateFormat::fragment).toList());
            } else if (e.getLocalName().equals("sectPr")) row.put("propertiesXml", TemplateFormat.fragment(e));
            else {
                row.put("propertiesXml", TemplateFormat.fragment(Xml.first(e, e.getLocalName() + "Pr")));
                if (e.getLocalName().equals("tbl")) row.put("gridXml", TemplateFormat.fragment(Xml.first(e, "tblGrid")));
            }
            properties.add(row);
        }
        for (Element child : Xml.children(e, null)) scan(child, part, resolver);
    }
    Map<String, Object> evidence(DocxPackage output) {
        for (var entry : preserve.entrySet()) if (!output.has(entry.getKey()) || !entry.getValue().equals(hash(output.get(entry.getKey()))))
            throw new DocumentException("TEMPLATE_FIDELITY_FAILED", "模版保留部件发生意外修改：" + entry.getKey());
        return Map.of("propertyInventory", properties, "packageParts", parts, "preserveOnlyPartsVerified", preserve.size(),
                "coverage", List.of(
                        "全部正文/表内段落/页眉页脚：直接属性、继承属性和每个文字片段；所有表格/行/单元格/节属性",
                        "所有Drawing/VML原始布局XML；theme/styles/numbering/settings等原始部件以哈希追溯",
                        "有效属性解析：docDefaults/段落样式继承/字符样式/直接格式；主题引用及条件表格样式保留原定义，未声称完整展开",
                        "样例选择按小节与图表上下文；模版未提供的格式和输入布局变换单独记录，不属于原样复制"));
    }
    static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    /** Namespace/value tree independent of prefixes, xmlns declarations and attribute order. */
    static Object shape(Element e) {
        if (e == null) return "absent";
        Map<String, String> attrs = new TreeMap<>();
        for (int i = 0; i < e.getAttributes().getLength(); i++) {
            Attr a = (Attr) e.getAttributes().item(i);
            if (!a.getName().startsWith("xmlns")) attrs.put(a.getNamespaceURI() + ":" + (a.getLocalName() == null ? a.getName() : a.getLocalName()), a.getValue());
        }
        return List.of(e.getNamespaceURI() + ":" + e.getLocalName(), attrs, Xml.children(e, null).stream().map(TemplateInventory::shape).toList(),
                Xml.children(e, null).isEmpty() ? e.getTextContent() : "");
    }
}
