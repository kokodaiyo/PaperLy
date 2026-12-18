package cn.paperly.documents;

import org.w3c.dom.*;
import java.util.*;

/** Resolves docDefaults -> default paragraph style -> basedOn -> direct/character formatting. */
final class StyleResolver {
    private final Map<String, Element> styles = new HashMap<>();
    private final Element defaults;
    private String normal, defaultTable;
    StyleResolver(Document document) {
        defaults = Xml.first(document.getDocumentElement(), "docDefaults");
        for (Element style : Xml.children(document.getDocumentElement(), "style")) {
            styles.put(style.getAttributeNS(Xml.W, "styleId"), style);
            if ("paragraph".equals(style.getAttributeNS(Xml.W, "type")) &&
                    Set.of("1", "true").contains(style.getAttributeNS(Xml.W, "default"))) normal = style.getAttributeNS(Xml.W, "styleId");
            if ("table".equals(style.getAttributeNS(Xml.W, "type")) && Set.of("1", "true").contains(style.getAttributeNS(Xml.W, "default"))) defaultTable = style.getAttributeNS(Xml.W, "styleId");
        }
    }
    Element tableProperties(Element table) {
        Element result = empty("tblPr"), direct = Xml.first(table, "tblPr");
        for (Element s : chain(defaultTable)) merge(result, Xml.first(s, "tblPr"));
        for (Element s : chain(Xml.val(Xml.first(direct, "tblStyle")))) merge(result, Xml.first(s, "tblPr"));
        merge(result, direct); return result;
    }
    CellMargins cellMargins(Element cell) {
        Element table = null;
        for (Node n = cell.getParentNode(); n instanceof Element e; n = n.getParentNode()) if (e.getLocalName().equals("tbl")) { table = e; break; }
        Element margins = empty("tblCellMar");
        if (table != null) merge(margins, Xml.first(tableProperties(table), "tblCellMar"));
        merge(margins, Xml.first(Xml.first(cell, "tcPr"), "tcMar"));
        return new CellMargins(TemplateFormat.integer(Xml.first(margins, "left"), "w"), TemplateFormat.integer(Xml.first(margins, "right"), "w"));
    }
    record CellMargins(int left, int right) { }
    Element paragraph(Element p) {
        Element result = empty("pPr");
        merge(result, defaults == null ? null : Xml.first(Xml.first(defaults, "pPrDefault"), "pPr"));
        for (Element s : chain(normal)) merge(result, Xml.first(s, "pPr"));
        Element direct = Xml.first(p, "pPr");
        for (Element s : chain(Xml.val(direct == null ? null : Xml.first(direct, "pStyle")))) merge(result, Xml.first(s, "pPr"));
        merge(result, direct); return result;
    }
    Element run(Element p, Element run) {
        Element result = empty("rPr");
        merge(result, defaults == null ? null : Xml.first(Xml.first(defaults, "rPrDefault"), "rPr"));
        for (Element s : chain(normal)) merge(result, Xml.first(s, "rPr"));
        Element pp = Xml.first(p, "pPr");
        for (Element s : chain(Xml.val(pp == null ? null : Xml.first(pp, "pStyle")))) merge(result, Xml.first(s, "rPr"));
        Element direct = run == null ? null : Xml.first(run, "rPr");
        for (Element s : chain(Xml.val(direct == null ? null : Xml.first(direct, "rStyle")))) merge(result, Xml.first(s, "rPr"));
        // pPr/rPr formats the paragraph mark, not the characters in its runs.
        merge(result, direct); return result;
    }
    String styleName(Element p) {
        Element pp = Xml.first(p, "pPr"); Element s = styles.get(Xml.val(pp == null ? null : Xml.first(pp, "pStyle")));
        return s == null ? "" : Xml.val(Xml.first(s, "name"));
    }
    List<String> chainIds(Element p) {
        Element pp = Xml.first(p, "pPr"); List<String> ids = new ArrayList<>();
        for (Element s : chain(normal)) ids.add(s.getAttributeNS(Xml.W, "styleId"));
        for (Element s : chain(Xml.val(pp == null ? null : Xml.first(pp, "pStyle")))) {
            String id = s.getAttributeNS(Xml.W, "styleId"); if (!ids.contains(id)) ids.add(id);
        }
        return ids;
    }
    private List<Element> chain(String id) {
        LinkedList<Element> chain = new LinkedList<>(); Set<String> seen = new HashSet<>();
        while (id != null && !id.isBlank() && styles.containsKey(id)) {
            if (!seen.add(id)) throw new DocumentException("INVALID_DOCX", "Word 样式继承存在循环");
            Element s = styles.get(id); chain.addFirst(s); id = Xml.val(Xml.first(s, "basedOn"));
        }
        return chain;
    }
    static Element empty(String name) {
        return Xml.parse(("<w:" + name + " xmlns:w=\"" + Xml.W + "\"/>").getBytes(java.nio.charset.StandardCharsets.UTF_8)).getDocumentElement();
    }
    /** Composite properties inherit individual attributes (e.g. left indent and first-line indent). */
    static void merge(Element target, Element override) {
        if (override == null) return;
        NamedNodeMap attrs = override.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Attr a = (Attr) attrs.item(i);
            if (!a.getName().startsWith("xmlns")) target.setAttributeNS(a.getNamespaceURI(), a.getName(), a.getValue());
        }
        if ("rFonts".equals(target.getLocalName())) {
            for (String[] pair : List.of(new String[]{"ascii", "asciiTheme"}, new String[]{"hAnsi", "hAnsiTheme"},
                    new String[]{"eastAsia", "eastAsiaTheme"}, new String[]{"cs", "cstheme"})) {
                if (override.hasAttributeNS(Xml.W, pair[0])) target.removeAttributeNS(Xml.W, pair[1]);
                else if (override.hasAttributeNS(Xml.W, pair[1])) target.removeAttributeNS(Xml.W, pair[0]);
            }
        }
        for (Element child : Xml.children(override, null)) {
            Element previous = Xml.children(target, null).stream().filter(e -> Objects.equals(e.getNamespaceURI(), child.getNamespaceURI()) &&
                    e.getLocalName().equals(child.getLocalName())).findFirst().orElse(null);
            if (previous != null && Set.of("rFonts", "ind", "spacing", "lang", "numPr", "rPr", "tblCellMar", "tcMar", "tblBorders", "tcBorders").contains(child.getLocalName())) merge(previous, child);
            else {
                if (previous != null) target.removeChild(previous);
                target.appendChild(target.getOwnerDocument().importNode(child, true));
            }
        }
    }
}
