package cn.paperly.documents;

import org.w3c.dom.*;
import java.util.*;

/** A borderless, unsplittable row keeps the anchor and its wrap text in one layout area.
 * Paragraph keepLines/pageBreakBefore alone is ignored inside the template's large outer row by Writer.
 */
final class FloatingFlow {
    private final long maxGroupHeight;
    private final int defaultSize;
    FloatingFlow(TemplateFormat format) {
        this.maxGroupHeight = format.imageHeight(1);
        defaultSize = TemplateFormat.integer(Xml.first(format.get(1, TemplateFormat.Role.BODY).run(), "sz"), "val");
        if (defaultSize <= 0) throw TemplateFormat.mismatch("环绕文字缺少可靠的模版字号");
    }
    final List<Element> groups = new ArrayList<>(), closingParagraphs = new ArrayList<>();
    void apply(Element cell) {
        // Process uploaded table cells first; the outer report frame itself is kept intact.
        for (Element table : new ArrayList<>(Xml.children(cell, "tbl")))
            for (Element row : Xml.children(table, "tr")) for (Element child : Xml.children(row, "tc")) apply(child);
        List<Element> blocks = new ArrayList<>(Xml.children(cell, null));
        for (int i = 0; i < blocks.size(); i++) {
            Element p = blocks.get(i);
            if (!p.getLocalName().equals("p") || Xml.all(p, DrawingLayout.WP, "anchor").isEmpty()) continue;
            long height = Xml.all(p, DrawingLayout.WP, "anchor").stream().map(a -> DrawingLayout.child(a, DrawingLayout.WP, "extent"))
                    .mapToLong(e -> Long.parseLong(e.getAttribute("cy"))).max().orElse(0);
            List<Element> content = new ArrayList<>(); content.add(p);
            // Short/empty anchor paragraphs can wrap subsequent paragraphs too. Keep that text in the same cell.
            double lowerBound = minimumTextHeight(p, cell);
            while (lowerBound < height && i + 1 < blocks.size()) {
                Element next = blocks.get(i + 1);
                if (!next.getLocalName().equals("p") || DrawingLayout.hasDrawing(next) ||
                        TemplateFormat.NUMERIC_HEADING.matcher(Xml.text(next)).matches() ||
                        TemplateFormat.FIGURE_CAPTION.matcher(Xml.text(next)).matches() || TemplateFormat.TABLE_CAPTION.matcher(Xml.text(next)).matches()) break;
                content.add(next); lowerBound += minimumTextHeight(next, cell); i++;
            }
            double upperBound = content.stream().mapToDouble(item -> maximumTextHeight(item, cell)).sum();
            long extra = Xml.all(p, DrawingLayout.WP, "anchor").stream().mapToLong(a -> {
                Element v = DrawingLayout.child(a, DrawingLayout.WP, "positionV"), offset = DrawingLayout.child(v, DrawingLayout.WP, "posOffset");
                long y = offset == null ? 0 : Long.parseLong(offset.getTextContent());
                if (y < 0) throw new DocumentException("UNSUPPORTED_IMAGE_LAYOUT", "浮动图片位于锚点段落上方，无法安全迁入正文框；请调整为段落内定位或嵌入型");
                return y + Long.parseLong(a.getAttribute("distT").isBlank() ? "0" : a.getAttribute("distT")) + Long.parseLong(a.getAttribute("distB").isBlank() ? "0" : a.getAttribute("distB"));
            }).max().orElse(0);
            if (upperBound + height + extra > maxGroupHeight)
                throw new DocumentException("UNSUPPORTED_IMAGE_LAYOUT", "浮动图片的环绕文字组可能超过一页，无法可靠保持锚点；请拆短环绕段落或将该图片改为嵌入型后重试");
            Element group = container(cell); cell.insertBefore(group, p); Element target = Xml.first(Xml.first(group, "tr"), "tc");
            for (Element item : content) target.appendChild(item);
            groups.add(group);
        }
        List<Element> children = Xml.children(cell, null);
        if (!children.isEmpty() && children.get(children.size() - 1).getLocalName().equals("tbl")) {
            Element closing = Xml.paragraph(cell.getOwnerDocument(), ""); cell.appendChild(closing); closingParagraphs.add(closing);
        }
    }
    private double minimumTextHeight(Element p, Element cell) {
        int width = TemplateFormat.integer(Xml.first(Xml.first(cell, "tcPr"), "tcW"), "w");
        Element pp = Xml.first(p, "pPr"), ind = Xml.first(pp, "ind"), spacing = Xml.first(pp, "spacing");
        width -= TemplateFormat.integer(ind, "left") + TemplateFormat.integer(ind, "right");
        int size = Xml.all(p, "sz").stream().mapToInt(e -> TemplateFormat.integer(e, "val")).filter(n -> n > 0).min().orElse(defaultSize);
        if (width <= 0) return 0;
        // Deliberately conservative lower bound: narrow Latin characters occupy less than CJK characters.
        double advance = Xml.text(p).codePoints().mapToDouble(c -> c > 255 ? size * 10d : size * 2d).sum();
        int line = TemplateFormat.integer(spacing, "line"); double lineTwips = line > 0 && "auto".equals(spacing.getAttributeNS(Xml.W, "lineRule")) ? size * 10d * line / 240 : size * 10d;
        long explicitLines = Xml.all(p, "br").size() + 1;
        return Math.max(explicitLines, Math.ceil(advance / width)) * lineTwips * 635;
    }
    private double maximumTextHeight(Element p, Element cell) {
        Element pp = Xml.first(p, "pPr"), indent = Xml.first(pp, "ind"), spacing = Xml.first(pp, "spacing");
        int width = TemplateFormat.integer(Xml.first(Xml.first(cell, "tcPr"), "tcW"), "w") - TemplateFormat.integer(indent, "left") - TemplateFormat.integer(indent, "right");
        int size = Xml.all(p, "sz").stream().mapToInt(e -> TemplateFormat.integer(e, "val")).max().orElse(defaultSize);
        int line = TemplateFormat.integer(spacing, "line");
        double lineTwips = line > 0 && "auto".equals(spacing.getAttributeNS(Xml.W, "lineRule")) ? size * 10d * line / 240 : Math.max(line, size * 10d);
        double lines = Math.ceil(Xml.text(p).length() * size * 10d / Math.max(1, width)) + Xml.all(p, "br").size() + 1;
        return (lines * lineTwips + TemplateFormat.integer(spacing, "before") + TemplateFormat.integer(spacing, "after")) * 635;
    }
    private Element container(Element cell) {
        Document d = cell.getOwnerDocument(); Element table = d.createElementNS(Xml.W, "w:tbl"), pr = Xml.add(table, "tblPr");
        int width = TemplateFormat.integer(Xml.first(Xml.first(cell, "tcPr"), "tcW"), "w");
        Element parentTable = (Element) cell.getParentNode().getParentNode();
        Element margins = Xml.first(Xml.first(cell, "tcPr"), "tcMar"); if (margins == null) margins = Xml.first(Xml.first(parentTable, "tblPr"), "tblCellMar");
        width -= TemplateFormat.integer(Xml.first(margins, "left"), "w") + TemplateFormat.integer(Xml.first(margins, "right"), "w");
        if (width <= 0) throw new DocumentException("UNSUPPORTED_IMAGE_LAYOUT", "浮动图片所在单元格缺少可靠宽度");
        Element w = Xml.add(pr, "tblW"); Xml.attr(w, "w", Integer.toString(width)); Xml.attr(w, "type", "dxa");
        Xml.value(pr, "jc", "left"); Xml.value(pr, "tblLayout", "fixed");
        Element mar = Xml.add(pr, "tblCellMar"); for (String side : List.of("top", "left", "bottom", "right")) { Element e = Xml.add(mar, side); Xml.attr(e, "w", "0"); Xml.attr(e, "type", "dxa"); }
        Element grid = Xml.add(table, "tblGrid"); Xml.attr(Xml.add(grid, "gridCol"), "w", Integer.toString(width));
        Element row = Xml.add(table, "tr"); Xml.value(Xml.prop(row, "trPr"), "cantSplit", "true");
        Element tc = Xml.add(row, "tc"), cp = Xml.prop(tc, "tcPr"), cw = Xml.add(cp, "tcW"); Xml.attr(cw, "w", Integer.toString(width)); Xml.attr(cw, "type", "dxa");
        return table;
    }
}
