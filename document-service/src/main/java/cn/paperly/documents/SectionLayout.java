package cn.paperly.documents;

import org.w3c.dom.*;
import java.util.*;

/** Recognise semantic blocks, then apply the corresponding extracted template prototype. */
final class SectionLayout {
    private final TemplateFormat template;
    private final StyleResolver sourceStyles;
    private final int section;
    private final int[] captionNumbers;
    private int heading = 0, subheading = 0;
    private String scope = "";
    private boolean afterFigure;
    SectionLayout(TemplateFormat template, Document mergedStyles, int section, int[] captionNumbers) {
        this.template = template; this.sourceStyles = new StyleResolver(mergedStyles);
        this.section = section; this.captionNumbers = captionNumbers;
    }
    void apply(Element block) {
        if (block.getLocalName().equals("tbl")) { template.applyTable(block); return; }
        String text = Xml.text(block).strip();
        Element effective = sourceStyles.paragraph(block);
        String style = sourceStyles.styleName(block).toLowerCase(Locale.ROOT);
        Element num = Xml.first(effective, "numPr");
        TemplateFormat.Role role;
        if (DrawingLayout.hasDrawing(block)) role = DrawingLayout.standaloneInline(block) ? TemplateFormat.Role.IMAGE : TemplateFormat.Role.BODY;
        else if (text.equals("主要参考文献") || text.equals("参考文献")) role = TemplateFormat.Role.REFERENCE_TITLE;
        else if (text.matches("^\\[\\d+].*")) role = TemplateFormat.Role.REFERENCE;
        else if (TemplateFormat.FIGURE_CAPTION.matcher(text).matches() || style.contains("caption") && !text.startsWith("表")) {
            role = TemplateFormat.Role.FIGURE_CAPTION;
            if (!text.matches("^图\\s*\\d+.*")) Xml.replaceText(block, "图 " + (++captionNumbers[0]) + " " + text.replaceFirst("^图\\s*[:：]\\s*", ""));
            else captionNumbers[0] = Math.max(captionNumbers[0], leadingNumber(text));
        } else if (TemplateFormat.TABLE_CAPTION.matcher(text).matches()) {
            role = TemplateFormat.Role.TABLE_CAPTION;
            if (!text.matches("^表\\s*\\d+.*")) Xml.replaceText(block, "表 " + (++captionNumbers[1]) + " " + text.replaceFirst("^表\\s*[:：]\\s*", ""));
            else captionNumbers[1] = Math.max(captionNumbers[1], leadingNumber(text));
        } else if (TemplateFormat.NUMERIC_HEADING.matcher(text).matches()) {
            role = TemplateFormat.Role.HEADING; heading++; subheading = 0;
        } else if (TemplateFormat.PAREN_HEADING.matcher(text).matches()) {
            // A numbered paragraph can contain ordinary prose. Numbering alone must not
            // turn every run into the bold prototype used for a standalone subheading.
            if (isHeading(effective, style) || !numberedProse(text)) {
                role = TemplateFormat.Role.SUBHEADING; subheading++;
            } else role = TemplateFormat.Role.BODY;
        } else if (isHeading(effective, style)) {
            int level = outline(effective, style);
            if (level == 0) { role = TemplateFormat.Role.HEADING; Xml.replaceText(block, section + "." + (++heading) + " " + text); subheading = 0; }
            else if (level == 1) { role = TemplateFormat.Role.SUBHEADING; Xml.replaceText(block, "（" + (++subheading) + "）" + text); }
            else throw new DocumentException("UNSUPPORTED_HEADING_LEVEL", "模版仅提供 1.1 小节和（1）小标题两级样例，请调整更深层标题后上传");
        } else if (num != null && !Xml.val(Xml.first(num, "numId")).equals("0")) {
            template.applyList(block, section, num); return;
        } else role = TemplateFormat.Role.BODY;
        if (role == TemplateFormat.Role.HEADING) scope = TemplateFormat.headingKey(Xml.text(block));
        template.applyParagraph(block, template.select(section, role, scope, afterFigure), role == TemplateFormat.Role.BODY || role == TemplateFormat.Role.REFERENCE);
        // Keep-lines is a Word hint; FloatingFlow adds the required unsplittable group for table pagination.
        if (!Xml.all(block, DrawingLayout.WP, "anchor").isEmpty()) Xml.value(Xml.prop(block, "pPr"), "keepLines", "true");
        afterFigure = role == TemplateFormat.Role.FIGURE_CAPTION || role == TemplateFormat.Role.TABLE_CAPTION;
        if (Set.of(TemplateFormat.Role.HEADING, TemplateFormat.Role.SUBHEADING, TemplateFormat.Role.REFERENCE_TITLE, TemplateFormat.Role.TABLE_CAPTION).contains(role)) {
            Element pp = Xml.prop(block, "pPr"); Xml.value(pp, "keepNext", "true"); Xml.value(pp, "keepLines", "true");
        }
    }
    private boolean numberedProse(String text) {
        String content = text.replaceFirst("^[（(]\\d+[）)]\\s*", "");
        return java.util.regex.Pattern.compile("[。；;！!\\r\\n]|[？?].+", java.util.regex.Pattern.DOTALL).matcher(content).find();
    }
    private boolean isHeading(Element pp, String style) {
        return Xml.first(pp, "outlineLvl") != null && !Xml.val(Xml.first(pp, "outlineLvl")).equals("9") || style.matches(".*(?:heading|标题)\\s*[1-9].*");
    }
    private int outline(Element pp, String style) {
        Element level = Xml.first(pp, "outlineLvl");
        if (level != null) return Integer.parseInt(Xml.val(level));
        var m = java.util.regex.Pattern.compile("(?:heading|标题)\\s*([1-9])").matcher(style);
        return m.find() ? Integer.parseInt(m.group(1)) - 1 : 0;
    }
    private int leadingNumber(String text) {
        var m = java.util.regex.Pattern.compile("\\d+").matcher(text); return m.find() ? Integer.parseInt(m.group()) : 0;
    }
}
