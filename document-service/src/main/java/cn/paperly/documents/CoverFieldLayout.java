package cn.paperly.documents;

import org.w3c.dom.*;
import java.util.*;
import java.util.regex.*;

/** Bind each value to its underline instead of retaining an independently positioned VML line. */
final class CoverFieldLayout {
    private static final String VML = "urn:schemas-microsoft-com:vml";
    record Slot(int startTwips, int endTwips) { }

    static Slot slot(Element paragraph) {
        for (Element shape : Xml.all(paragraph, VML, "shape")) {
            Map<String, String> css = new HashMap<>();
            for (String item : shape.getAttribute("style").split(";")) {
                String[] pair = item.split(":", 2); if (pair.length == 2) css.put(pair[0].strip(), pair[1].strip());
            }
            if (!shape.getAttribute("type").endsWith("t32") || !css.containsKey("margin-left") || !css.containsKey("width")) continue;
            if (!"text".equals(css.get("mso-position-horizontal-relative")))
                throw TemplateFormat.mismatch("封面横线不是相对于正文区域定位，无法可靠提取填写位置");
            int start = twips(css.get("margin-left")), width = twips(css.get("width"));
            if (width <= 0) throw TemplateFormat.mismatch("封面横线宽度无效");
            return new Slot(start, start + width);
        }
        throw TemplateFormat.mismatch("封面字段缺少可分析的横线样例");
    }

    static void apply(Element paragraph, String field, int contentWidth) {
        Slot slot = slot(paragraph);
        String full = Xml.text(paragraph); int colon = Math.max(full.indexOf(':'), full.indexOf('：'));
        int start = colon + 1; while (start < full.length() && Character.isWhitespace(full.charAt(start))) start++;
        int end = full.length(); while (end > start && Character.isWhitespace(full.charAt(end - 1))) end--;
        List<Element> label = slice(paragraph, 0, colon + 1), value = slice(paragraph, start, end);
        if (value.isEmpty()) throw TemplateFormat.mismatch("封面填写值不能为空");
        Element valueStyle = Xml.first(value.get(0), "rPr");
        Element pp = Xml.prop(paragraph, "pPr");
        Xml.value(pp, "jc", "left");
        Element tabs = StyleResolver.empty("tabs");
        tab(tabs, slot.startTwips());
        // The topic needs the remaining usable width; other fields retain their template's minimum line length.
        int fontTwips = TemplateFormat.integer(Xml.first(valueStyle, "sz"), "val") * 10;
        if (fontTwips <= 0) throw TemplateFormat.mismatch("封面填写值缺少明确字号");
        // Reserve one character for the terminal tab/paragraph mark so a tab at the page edge cannot wrap.
        int right = field.equals("课题名称") ? contentWidth - fontTwips : slot.endTwips();
        if (right > contentWidth || right <= slot.startTwips()) throw TemplateFormat.mismatch("封面填写区域超出页面");
        tab(tabs, right); TemplateFormat.replaceProperty(pp, "tabs", tabs);
        for (Element child : Xml.children(paragraph, null)) if (child != pp) paragraph.removeChild(child);
        for (Element r : label) paragraph.appendChild(r);
        paragraph.appendChild(tabRun(paragraph.getOwnerDocument(), valueStyle, false));
        for (Element r : value) { Xml.value(Xml.prop(r, "rPr"), "u", "single"); paragraph.appendChild(r); }
        paragraph.appendChild(tabRun(paragraph.getOwnerDocument(), valueStyle, true));
    }

    private static List<Element> slice(Element paragraph, int start, int end) {
        List<Element> result = new ArrayList<>(); int position = 0;
        for (Element text : Xml.all(paragraph, "t")) {
            String value = text.getTextContent(); int next = position + value.length();
            int from = Math.max(0, start - position), to = Math.min(value.length(), end - position);
            if (from < to) {
                Document document = paragraph.getOwnerDocument(); Element run = document.createElementNS(Xml.W, "w:r");
                Element original = (Element) text.getParentNode(), properties = Xml.first(original, "rPr");
                if (properties != null) run.appendChild(properties.cloneNode(true));
                Element t = Xml.add(run, "t"); t.setAttributeNS(javax.xml.XMLConstants.XML_NS_URI, "xml:space", "preserve");
                t.setTextContent(value.substring(from, to)); result.add(run);
            }
            position = next;
        }
        return result;
    }
    private static void tab(Element tabs, int position) {
        Element tab = Xml.add(tabs, "tab"); Xml.attr(tab, "val", "left"); Xml.attr(tab, "pos", Integer.toString(position));
    }
    private static Element tabRun(Document document, Element style, boolean underline) {
        Element run = document.createElementNS(Xml.W, "w:r");
        if (style != null) run.appendChild(document.importNode(style, true));
        Xml.value(Xml.prop(run, "rPr"), "u", underline ? "single" : "none"); Xml.add(run, "tab"); return run;
    }
    private static int twips(String css) {
        Matcher match = Pattern.compile("(-?\\d+(?:\\.\\d+)?)(pt|in|mm|cm)?").matcher(css);
        if (!match.matches()) throw TemplateFormat.mismatch("封面横线尺寸无法解析：" + css);
        double value = Double.parseDouble(match.group(1)); String unit = match.group(2);
        double points = value * (unit == null || unit.equals("pt") ? 1 : unit.equals("in") ? 72 : unit.equals("mm") ? 72 / 25.4 : 72 / 2.54);
        return (int) Math.round(points * 20);
    }
}
