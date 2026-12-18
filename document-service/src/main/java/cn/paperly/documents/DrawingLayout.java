package cn.paperly.documents;

import org.w3c.dom.*;
import java.util.*;

/** Drawing geometry is independent of the text paragraph's right indent. */
final class DrawingLayout {
    static final String WP = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing";
    static final String A = "http://schemas.openxmlformats.org/drawingml/2006/main";
    static final String WP14 = "http://schemas.microsoft.com/office/word/2010/wordprocessingDrawing";
    final Element prototype;
    final String source;
    final long width, height;
    final StyleResolver.CellMargins cellMargins;
    DrawingLayout(Element drawing, StyleResolver resolver) {
        Element cell = null;
        for (Node n = drawing.getParentNode(); n instanceof Element e; n = n.getParentNode()) if (e.getLocalName().equals("tc")) { cell = e; break; }
        cellMargins = cell == null ? new StyleResolver.CellMargins(0, 0) : resolver.cellMargins(cell);
        prototype = (Element) drawing.cloneNode(true); source = TemplateFormat.location(drawing);
        Element extent = child(drawing, WP, "extent");
        width = positive(extent, "cx"); height = positive(extent, "cy");
    }
    Map<String, Object> evidence() {
        return Map.of("source", source, "widthEmu", width, "heightEmu", height,
                "containingCellMarginsTwips", List.of(cellMargins.left(), cellMargins.right()), "layoutXml", TemplateFormat.fragment(prototype), "widthPolicy", "standalone inline figures fit actual template width proportionally, bounded by height; mixed/table/floating pictures only shrink");
    }
    static boolean hasDrawing(Element p) { return !Xml.all(p, "drawing").isEmpty(); }
    static boolean standaloneInline(Element p) {
        return Xml.text(p).isBlank() && Xml.all(p, WP, "inline").size() == 1 && Xml.all(p, WP, "anchor").isEmpty();
    }
    static void validate(Element root) {
        if (!Xml.all(root, "pict").isEmpty()) throw unsupported("旧式 VML 图片请在 Word 中重新插入为普通图片");
        if (!Xml.all(root, "http://schemas.openxmlformats.org/markup-compatibility/2006", "AlternateContent").isEmpty())
            throw unsupported("含兼容分支的图片请重新插入为普通嵌入图片");
        for (Element drawing : Xml.all(root, "drawing")) {
            List<Element> children = Xml.children(drawing, null);
            if (children.size() != 1 || !WP.equals(children.get(0).getNamespaceURI()) ||
                    !Set.of("anchor", "inline").contains(children.get(0).getLocalName())) throw unsupported("图片绘图结构无法识别");
            Element box = children.get(0); positive(child(box, WP, "extent"), "cx"); positive(child(box, WP, "extent"), "cy");
            if (Xml.all(box, A, "blip").size() != 1) throw unsupported("组合绘图请先转为一张嵌入图片");
            if (!Xml.all(box, WP14, "sizeRelH").isEmpty() || !Xml.all(box, WP14, "sizeRelV").isEmpty())
                throw unsupported("相对页面缩放的图片请改为固定宽高");
            if (box.getLocalName().equals("anchor")) {
                Element h = child(box, WP, "positionH"), v = child(box, WP, "positionV");
                if (h == null || v == null || !Set.of("column", "character").contains(h.getAttribute("relativeFrom")) ||
                        !Set.of("paragraph", "line").contains(v.getAttribute("relativeFrom")))
                    throw unsupported("浮动图片绑定原页面或页边距，无法随章节迁移；请将水平位置改为相对列/字符，垂直位置改为相对段落/行，或改为嵌入型");
                if (Set.of("0", "false", "off").contains(box.getAttribute("layoutInCell")))
                    throw unsupported("浮动图片需启用“在表格单元格中布局”后上传");
                List<Element> wraps = Xml.children(box, null).stream().filter(e -> WP.equals(e.getNamespaceURI()) && e.getLocalName().startsWith("wrap")).toList();
                if (wraps.size() != 1 || !Set.of("wrapNone", "wrapSquare", "wrapTight", "wrapThrough", "wrapTopAndBottom").contains(wraps.get(0).getLocalName()))
                    throw unsupported("浮动图片缺少明确的文字环绕方式");
            }
        }
    }
    void apply(Element root, long maxWidth, long maxHeight) { apply(root, maxWidth, maxHeight, cellMargins); }
    void apply(Element root, long maxWidth, long maxHeight, StyleResolver.CellMargins targetMargins) { walk(root, maxWidth, maxHeight, false, targetMargins); }
    private void walk(Element e, long available, long maxHeight, boolean nested, StyleResolver.CellMargins targetMargins) {
        if (e.getLocalName().equals("tc")) {
            Element pr = Xml.first(e, "tcPr"); long cellWidth = TemplateFormat.integer(Xml.first(pr, "tcW"), "w") * 635L;
            if (cellWidth > 0) available = Math.min(available, cellWidth);
            Element margins = Xml.first(pr, "tcMar");
            if (margins == null) {
                for (Node n = e.getParentNode(); n instanceof Element parent; n = n.getParentNode())
                    if (parent.getLocalName().equals("tbl")) { margins = Xml.first(Xml.first(parent, "tblPr"), "tblCellMar"); break; }
            }
            if (margins != null) available -= (TemplateFormat.integer(Xml.first(margins, "left"), "w") + TemplateFormat.integer(Xml.first(margins, "right"), "w")) * 635L;
            nested = true;
        }
        if (e.getLocalName().equals("p")) {
            boolean dedicated = standaloneInline(e) && !nested;
            Element indent = Xml.first(Xml.first(e, "pPr"), "ind");
            if (dedicated && targetMargins.left() != cellMargins.left()) {
                indent = Xml.prop(Xml.prop(e, "pPr"), "ind");
                Xml.attr(indent, "left", Integer.toString(TemplateFormat.integer(indent, "left") + cellMargins.left() - targetMargins.left()));
                indent.removeAttributeNS(Xml.W, "leftChars");
            }
            long textAvailable = nested ? available : available - (targetMargins.left() + targetMargins.right()) * 635L;
            long limit = dedicated ? Math.min(available, width) : textAvailable - 635L *
                    (TemplateFormat.integer(indent, "left") + TemplateFormat.integer(indent, "right") + Math.max(0, TemplateFormat.integer(indent, "firstLine")));
            for (Element drawing : Xml.all(e, "drawing")) {
                Element box = Xml.children(drawing, null).get(0);
                // A floating shape's coordinate system is the column, not the indented text line.
                long bound = box.getLocalName().equals("anchor") ? textAvailable : limit;
                if (bound <= 0) throw unsupported("图片所在单元格没有可用宽度");
                resize(box, bound, maxHeight, dedicated && box.getLocalName().equals("inline"));
                // Explicit template distances also matter for mixed/table images: Writer otherwise
                // supplies an implicit side gap and can clip an image sized to the cell's text width.
                if (box.getLocalName().equals("inline")) copyInlineSpacing(box);
                if (box.getLocalName().equals("anchor")) {
                    Element h = child(box, WP, "positionH"), offset = child(h, WP, "posOffset");
                    if (h.getAttribute("relativeFrom").equals("column") && offset != null) {
                        long x = Long.parseLong(offset.getTextContent());
                        if (x < 0 || x + positive(child(box, WP, "extent"), "cx") > textAvailable)
                            throw unsupported("浮动图片水平偏移超出目标正文框，请调整为列内左对齐/右对齐或缩小偏移");
                    }
                }
            }
            return;
        }
        for (Element c : Xml.children(e, null)) walk(c, available, maxHeight, nested, targetMargins);
    }
    private void copyInlineSpacing(Element box) {
        for (String key : List.of("distT", "distB", "distL", "distR")) {
            if (prototype.hasAttribute(key)) box.setAttribute(key, prototype.getAttribute(key)); else box.removeAttribute(key);
        }
        Element previous = child(box, WP, "effectExtent"); if (previous != null) box.removeChild(previous);
        Element effect = child(prototype, WP, "effectExtent");
        if (effect != null) box.insertBefore(box.getOwnerDocument().importNode(effect, true), child(box, WP, "extent").getNextSibling());
    }
    private static void resize(Element box, long maxWidth, long maxHeight, boolean fitTemplateWidth) {
        Element extent = child(box, WP, "extent"); long cx = positive(extent, "cx"), cy = positive(extent, "cy");
        double factor = Math.min((double) maxWidth / cx, (double) maxHeight / cy);
        if (!fitTemplateWidth) factor = Math.min(1d, factor);
        if (factor == 1d) return;
        long x = Math.max(1, Math.round(cx * factor)), y = Math.max(1, Math.round(cy * factor));
        extent.setAttribute("cx", Long.toString(x)); extent.setAttribute("cy", Long.toString(y));
        // Only picture transforms, never arbitrary chart/group extents.
        for (Element transform : Xml.all(box, A, "xfrm")) {
            Element inner = child(transform, A, "ext");
            if (inner != null) { inner.setAttribute("cx", Long.toString(x)); inner.setAttribute("cy", Long.toString(y)); }
        }
    }
    static Element child(Element parent, String ns, String name) {
        return parent == null ? null : Xml.children(parent, null).stream().filter(e -> ns.equals(e.getNamespaceURI()) && name.equals(e.getLocalName())).findFirst().orElse(null);
    }
    private static long positive(Element e, String attribute) {
        try { long value = Long.parseLong(e.getAttribute(attribute)); if (value > 0) return value; }
        catch (RuntimeException ignored) { }
        throw unsupported("图片宽高缺失或无效");
    }
    private static DocumentException unsupported(String detail) { return new DocumentException("UNSUPPORTED_IMAGE_LAYOUT", detail); }
}
