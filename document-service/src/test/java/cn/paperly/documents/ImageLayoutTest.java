package cn.paperly.documents;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.w3c.dom.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ImageLayoutTest {
    @TempDir Path temp;
    final Path root = Path.of("..").toAbsolutePath().normalize(), template = root.resolve("word模版.docx");
    final DocumentModuleTest helper = new DocumentModuleTest();
    Path render(Map<String, Path> sections) throws Exception {
        Path output = temp.resolve(UUID.randomUUID() + ".docx"); new TemplateRenderer().render(template, helper.sample(), sections, output); return output;
    }
    static Element box(Element p) { return Xml.children(Xml.all(p, "drawing").get(0), null).get(0); }
    static Element extent(Element box) { return DrawingLayout.child(box, DrawingLayout.WP, "extent"); }
    static Object shape(Element e) { return TemplateInventory.shape(e); }
    static Element containingParagraph(Element box) { for (Node n = box; n instanceof Element e; n = n.getParentNode()) if (e.getLocalName().equals("p")) return e; throw new AssertionError(); }
    static Element paragraph(Document d, String text) { return Xml.all(d, "p").stream().filter(p -> Xml.text(p).equals(text)).findFirst().orElseThrow(); }
    static Element sectionCell(Document d, int section) { return Xml.first(Xml.first(Xml.children(Xml.first(d.getDocumentElement(), "body"), "tbl").get(section), "tr"), "tc"); }
    List<ContentIntegrity.Event> outputEvents(DocxPackage pkg, Element cell) throws Exception {
        Set<String> groups = new HashSet<>();
        var report = helper.mapper.readTree(temp.resolve("content-integrity.json").toFile());
        for (String field : List.of("floatingLayoutGroups", "generatedClosingParagraphs")) for (var path : report.get(field)) groups.add(path.asText());
        return ContentIntegrity.snapshot(pkg, content(cell), groups);
    }
    static List<Element> content(Element cell) { var c = new ArrayList<>(Xml.children(cell, null)); c.remove(Xml.first(cell, "tcPr")); c.remove(Xml.first(cell, "p")); return c; }

    @Test void pictureWidthUsesActualTemplateDrawingExtentEvenWhenParagraphHasRightIndent() throws Exception {
        Document original = DocxPackage.read(template).xml("word/document.xml");
        Element exemplar = Xml.all(original, DrawingLayout.WP, "inline").get(0);
        long width = Long.parseLong(extent(exemplar).getAttribute("cx"));
        assertTrue(TemplateFormat.integer(Xml.first(Xml.first(containingParagraph(exemplar), "pPr"), "ind"), "right") > 0);
        Document result = DocxPackage.read(render(helper.files())).xml("word/document.xml");
        for (Element image : Xml.all(result, DrawingLayout.WP, "inline")) {
            assertEquals(width, Long.parseLong(extent(image).getAttribute("cx")), "The regression must detect the previous 16.2cm shrink");
            assertEquals(shape(DrawingLayout.child(exemplar, DrawingLayout.WP, "effectExtent")), shape(DrawingLayout.child(image, DrawingLayout.WP, "effectExtent")));
            for (String name : List.of("distT", "distB", "distL", "distR")) assertEquals(exemplar.getAttribute(name), image.getAttribute(name));
        }
    }
    @Test void originalTemplateFigureRoundTripsWithoutGeometryChange() throws Exception {
        DocxPackage source = DocxPackage.read(template); Document d = source.xml("word/document.xml");
        Element sample = containingParagraph(Xml.all(d, DrawingLayout.WP, "inline").get(0));
        Element caption = paragraph(d, "图 1 框架图"), body = Xml.first(d.getDocumentElement(), "body");
        Element copy = (Element) sample.cloneNode(true), cap = Xml.paragraph(d, Xml.text(caption));
        // Test the visible cached caption, not a source SEQ field (dynamic source fields are explicitly unsupported).
        TemplateFormat.replaceProperty(cap, "pPr", Xml.first(caption, "pPr"));
        for (Element child : Xml.children(body, null)) if (!child.getLocalName().equals("sectPr")) body.removeChild(child);
        body.insertBefore(copy, Xml.first(body, "sectPr")); body.insertBefore(cap, Xml.first(body, "sectPr"));
        source.putXml("word/document.xml", d); Path input = temp.resolve("same-figure.docx"); source.write(input);
        var files = helper.files(); files.put("objectives", input); Document output = DocxPackage.read(render(files)).xml("word/document.xml");
        Element actual = Xml.all(sectionCell(output, 2), DrawingLayout.WP, "inline").get(0);
        assertEquals(shape(extent(box(copy))), shape(extent(actual)));
        for (String name : List.of("spacing", "ind", "jc")) assertEquals(shape(Xml.first(Xml.first(copy, "pPr"), name)), shape(Xml.first(Xml.first(containingParagraph(actual), "pPr"), name)));
        assertEquals("图 1 框架图", Xml.text(paragraph(output, "图 1 框架图")));
    }
    @Test void mutatedDrawingWidthChangesOutputAndInventoryKeepsEveryTemplateProperty() throws Exception {
        DocxPackage pkg = DocxPackage.read(template); Document d = pkg.xml("word/document.xml");
        for (Element image : Xml.all(d, DrawingLayout.WP, "inline")) extent(image).setAttribute("cx", "5000000");
        pkg.putXml("word/document.xml", d); Path changed = temp.resolve("changed.docx"); pkg.write(changed);
        Path output = temp.resolve("mutated-output.docx"); new TemplateRenderer().render(changed, helper.sample(), helper.files(), output);
        for (Element image : Xml.all(DocxPackage.read(output).xml("word/document.xml"), DrawingLayout.WP, "inline")) assertEquals("5000000", extent(image).getAttribute("cx"));
        var json = helper.mapper.readTree(temp.resolve("template-analysis.json").toFile());
        assertEquals(2, json.get("drawingFormats").size());
        long inventoried = java.util.stream.StreamSupport.stream(json.get("inventory").get("propertyInventory").spliterator(), false)
                .filter(n -> n.get("part").asText().equals("word/document.xml") && n.get("kind").asText().equals("p")).count();
        assertEquals(Xml.all(d, "p").size(), inventoried);
        assertTrue(json.get("inventory").get("preserveOnlyPartsVerified").asInt() > 0);
        assertTrue(json.get("allParagraphSamples").size() > json.get("paragraphFormats").size());
        assertTrue(json.get("formatVariantCounts").get("2:HEADING").asInt() > 1);
    }
    @Test void headingsSelectTheirOwnSubsectionExampleRatherThanTheFirstHeading() throws Exception {
        DocxPackage pkg = DocxPackage.read(helper.files().get("objectives")); Document d = pkg.xml("word/document.xml");
        Element p = Xml.first(Xml.first(d.getDocumentElement(), "body"), "p"); Xml.replaceText(p, "2.2 指定小节");
        pkg.putXml("word/document.xml", d); Path input = temp.resolve("subsection.docx"); pkg.write(input);
        var files = helper.files(); files.put("objectives", input); Document result = DocxPackage.read(render(files)).xml("word/document.xml");
        Document original = DocxPackage.read(template).xml("word/document.xml");
        Element expected = paragraph(original, "2.2 研究内容一：框架图"), actual = paragraph(result, "2.2 指定小节");
        assertEquals(shape(Xml.first(Xml.first(expected, "pPr"), "spacing")), shape(Xml.first(Xml.first(actual, "pPr"), "spacing")));
        assertEquals(shape(Xml.first(Xml.first(expected, "pPr"), "ind")), shape(Xml.first(Xml.first(actual, "pPr"), "ind")));
    }
    @ParameterizedTest @CsvSource({"wrapSquare,left", "wrapSquare,right", "wrapTight,left", "wrapTight,right", "wrapThrough,left", "wrapThrough,right", "wrapTopAndBottom,left", "wrapTopAndBottom,right", "wrapNone,left", "wrapNone,right"})
    void floatingPicturesKeepTheirParagraphAnchorAndAllWrapProperties(String wrap, String side) throws Exception {
        Path source = root.resolve("examples/image-layout/cases/" + wrap + "-" + side + ".docx");
        var files = helper.files(); files.put("objectives", source); DocxPackage result = DocxPackage.read(render(files));
        DocxPackage input = DocxPackage.read(source); Document original = input.xml("word/document.xml"), output = result.xml("word/document.xml");
        Element before = Xml.all(original, DrawingLayout.WP, "anchor").get(0), after = Xml.all(output, DrawingLayout.WP, "anchor").get(0);
        assertEquals(Xml.text(containingParagraph(before)), Xml.text(containingParagraph(after)));
        for (String name : List.of("positionH", "positionV", wrap, "effectExtent", "simplePos")) assertEquals(shape(DrawingLayout.child(before, DrawingLayout.WP, name)), shape(DrawingLayout.child(after, DrawingLayout.WP, name)), name);
        for (String name : List.of("distL", "distR", "distT", "distB", "behindDoc", "allowOverlap", "layoutInCell", "relativeHeight", "locked")) assertEquals(before.getAttribute(name), after.getAttribute(name), name);
        assertEquals(shape(extent(before)), shape(extent(after)));
        Element outer = sectionCell(output, 2);
        ContentIntegrity.compare(2, ContentIntegrity.snapshot(input, Xml.children(Xml.first(original.getDocumentElement(), "body"), null)), outputEvents(result, outer));
    }
    @Test void distinctRepeatedMixedAndNestedPicturesKeepIdentityAndCharacterOffsets() throws Exception {
        var files = helper.files(); files.put("objectives", root.resolve("examples/image-layout/objectives.docx")); files.put("design", root.resolve("examples/image-layout/design.docx"));
        DocxPackage output = DocxPackage.read(render(files)); Document d = output.xml("word/document.xml");
        assertEquals(8, Xml.all(d, "drawing").size()); assertEquals(2, Xml.all(d, DrawingLayout.WP, "anchor").size());
        Element mixed = paragraph(d, "MIX_LEFT  MIX_MIDDLE  MIX_RIGHT");
        assertEquals(2, Xml.all(mixed, "drawing").size());
        // Mixed text keeps body indentation; it must not be classified as a standalone figure paragraph.
        assertTrue(TemplateFormat.integer(Xml.first(Xml.first(mixed, "pPr"), "ind"), "left") > 0);
        Element cellPicture = Xml.all(d, "p").stream().filter(p -> Xml.text(p).startsWith("CELL_IMAGE_BEFORE")).findFirst().orElseThrow();
        Element cell = (Element) cellPicture.getParentNode(); long cellWidth = TemplateFormat.integer(Xml.first(Xml.first(cell, "tcPr"), "tcW"), "w") * 635L;
        assertTrue(Long.parseLong(extent(box(cellPicture)).getAttribute("cx")) < cellWidth);
        for (String side : List.of("distL", "distR")) assertEquals("0", box(cellPicture).getAttribute(side), "Cell images must not inherit converter-specific implicit gaps");
        var report = helper.mapper.readTree(temp.resolve("content-integrity.json").toFile()); assertEquals("PASSED", report.get("status").asText());
        for (int i = 2; i <= 3; i++) {
            DocxPackage input = DocxPackage.read(files.get(ReportData.SECTION_KEYS.get(i - 1)));
            ContentIntegrity.compare(i, ContentIntegrity.snapshot(input, Xml.children(Xml.first(input.xml("word/document.xml").getDocumentElement(), "body"), null)), outputEvents(output, sectionCell(d, i)));
        }
    }
    @ParameterizedTest @ValueSource(strings = {"page", "margin", "leftMargin", "rightMargin"})
    void pageBoundPicturesAreRejectedRatherThanSilentlyMoved(String relative) throws Exception {
        var sections = helper.files(); sections.put("objectives", changedAnchor("positionH", relative, null));
        assertEquals("UNSUPPORTED_IMAGE_LAYOUT", assertThrows(DocumentException.class, () -> render(sections)).code());
    }
    @Test void outsideCellOrPageBoundVerticalAnchorsAreRejected() throws Exception {
        for (Path source : List.of(changedAnchor("positionV", "page", null), changedAnchor("positionH", "column", "0"))) {
            var files = helper.files(); files.put("objectives", source);
            assertEquals("UNSUPPORTED_IMAGE_LAYOUT", assertThrows(DocumentException.class, () -> render(files)).code());
        }
    }
    Path changedAnchor(String axis, String relative, String inCell) throws Exception {
        DocxPackage pkg = DocxPackage.read(root.resolve("examples/image-layout/cases/wrapSquare-left.docx")); Document d = pkg.xml("word/document.xml");
        Element a = Xml.all(d, DrawingLayout.WP, "anchor").get(0); DrawingLayout.child(a, DrawingLayout.WP, axis).setAttribute("relativeFrom", relative); if (inCell != null) a.setAttribute("layoutInCell", inCell);
        pkg.putXml("word/document.xml", d); Path source = temp.resolve(UUID.randomUUID() + ".docx"); pkg.write(source); return source;
    }
    @Test void integrityVerifierDetectsSwappedPicturesAndChangedCharacterAttachment() throws Exception {
        DocxPackage input = DocxPackage.read(root.resolve("examples/image-layout/objectives.docx")); Document d = input.xml("word/document.xml");
        var before = ContentIntegrity.snapshot(input, Xml.children(Xml.first(d.getDocumentElement(), "body"), null));
        List<Element> blips = Xml.all(d, DrawingLayout.A, "blip");
        String first = blips.get(1).getAttributeNS(Xml.R, "embed"), second = blips.get(2).getAttributeNS(Xml.R, "embed");
        blips.get(1).setAttributeNS(Xml.R, "r:embed", second); blips.get(2).setAttributeNS(Xml.R, "r:embed", first);
        var swapped = ContentIntegrity.snapshot(input, Xml.children(Xml.first(d.getDocumentElement(), "body"), null));
        assertEquals("CONTENT_ORDER_MISMATCH", assertThrows(DocumentException.class, () -> ContentIntegrity.compare(2, before, swapped)).code());
        blips.get(1).setAttributeNS(Xml.R, "r:embed", first); blips.get(2).setAttributeNS(Xml.R, "r:embed", second);
        Element mixed = paragraph(d, "MIX_LEFT  MIX_MIDDLE  MIX_RIGHT"); Element run = (Element) Xml.all(mixed, "drawing").get(0).getParentNode(); mixed.appendChild(run);
        var moved = ContentIntegrity.snapshot(input, List.of(mixed));
        assertThrows(DocumentException.class, () -> ContentIntegrity.compare(2, before.stream().filter(e -> e.text().startsWith("MIX_LEFT")).toList(), moved));
    }
    @Test void characterLineOffsetsAndSeparateWrapParagraphsStayAttached() throws Exception {
        Path source = changedAnchor("positionH", "character", null);
        DocxPackage pkg = DocxPackage.read(source); Document d = pkg.xml("word/document.xml");
        Element anchor = Xml.all(d, DrawingLayout.WP, "anchor").get(0), p = containingParagraph(anchor);
        Element horizontal = DrawingLayout.child(anchor, DrawingLayout.WP, "positionH");
        horizontal.removeChild(horizontal.getFirstChild()); Element offset = d.createElementNS(DrawingLayout.WP, "wp:posOffset"); offset.setTextContent("127000"); horizontal.appendChild(offset);
        DrawingLayout.child(anchor, DrawingLayout.WP, "positionV").setAttribute("relativeFrom", "line");
        // Empty anchor paragraph: surrounding text belongs to following paragraphs and must still wrap.
        for (Element text : Xml.all(p, "t")) text.setTextContent("");
        Element following = Xml.paragraph(d, "CROSS_PARAGRAPH_WRAP ".repeat(35)); p.getParentNode().insertBefore(following, p.getNextSibling());
        pkg.putXml("word/document.xml", d); Path changed = temp.resolve("character-line.docx"); pkg.write(changed);
        var files = helper.files(); files.put("objectives", changed); DocxPackage output = DocxPackage.read(render(files)); Document result = output.xml("word/document.xml");
        Element after = Xml.all(result, DrawingLayout.WP, "anchor").get(0);
        assertEquals(shape(horizontal), shape(DrawingLayout.child(after, DrawingLayout.WP, "positionH")));
        assertEquals("line", DrawingLayout.child(after, DrawingLayout.WP, "positionV").getAttribute("relativeFrom"));
        Element group = (Element) containingParagraph(after).getParentNode().getParentNode().getParentNode();
        assertEquals("true", Xml.val(Xml.first(Xml.first(Xml.first(group, "tr"), "trPr"), "cantSplit")));
        assertTrue(Xml.text(group).contains("CROSS_PARAGRAPH_WRAP"));
        ContentIntegrity.compare(2, ContentIntegrity.snapshot(pkg, Xml.children(Xml.first(d.getDocumentElement(), "body"), null)), outputEvents(output, sectionCell(result, 2)));
    }
    @Test void remappedDrawingIdsStayUniqueAcrossSectionsAndWrapMutationsAreDetected() throws Exception {
        Path input = root.resolve("examples/image-layout/cases/wrapSquare-left.docx"); var files = helper.files(); files.put("objectives", input); files.put("design", input);
        DocxPackage output = DocxPackage.read(render(files)); Document result = output.xml("word/document.xml"); Set<String> ids = new HashSet<>();
        for (Element e : Xml.all(result, DrawingLayout.WP, "docPr")) assertTrue(ids.add(e.getAttribute("id")));
        DocxPackage source = DocxPackage.read(input); Document d = source.xml("word/document.xml");
        List<Element> blocks = Xml.children(Xml.first(d.getDocumentElement(), "body"), null); var before = ContentIntegrity.snapshot(source, blocks);
        Element wrap = Xml.all(d, DrawingLayout.WP, "wrapSquare").get(0); wrap.setAttribute("wrapText", "left");
        assertEquals("CONTENT_ORDER_MISMATCH", assertThrows(DocumentException.class, () -> ContentIntegrity.compare(2, before, ContentIntegrity.snapshot(source, blocks))).code());
    }
    @Test void oversizedWrapGroupsFailClearlyInsteadOfLettingPicturesJumpAcrossParagraphs() throws Exception {
        DocxPackage input = DocxPackage.read(root.resolve("examples/image-layout/cases/wrapSquare-left.docx")); Document d = input.xml("word/document.xml");
        Element p = containingParagraph(Xml.all(d, DrawingLayout.WP, "anchor").get(0));
        Xml.add(Xml.add(p, "r"), "t").setTextContent("Oversized wrapping paragraph ".repeat(300));
        input.putXml("word/document.xml", d); Path changed = temp.resolve("oversized-wrap.docx"); input.write(changed);
        var files = helper.files(); files.put("objectives", changed);
        assertEquals("UNSUPPORTED_IMAGE_LAYOUT", assertThrows(DocumentException.class, () -> render(files)).code());
    }
    @Test void tallInlineImagesScaleProportionallyAndStayWithTheirCaption() throws Exception {
        DocxPackage input = DocxPackage.read(helper.files().get("objectives")); Document d = input.xml("word/document.xml");
        Element image = Xml.all(d, DrawingLayout.WP, "inline").get(0), outer = extent(image);
        outer.setAttribute("cx", "914400"); outer.setAttribute("cy", "9144000");
        Element inner = DrawingLayout.child(Xml.all(image, DrawingLayout.A, "xfrm").get(0), DrawingLayout.A, "ext");
        inner.setAttribute("cx", "914400"); inner.setAttribute("cy", "9144000");
        input.putXml("word/document.xml", d); Path changed = temp.resolve("tall.docx"); input.write(changed);
        var files = helper.files(); files.put("objectives", changed); Document result = DocxPackage.read(render(files)).xml("word/document.xml");
        Element after = Xml.all(sectionCell(result, 2), DrawingLayout.WP, "inline").get(0), size = extent(after);
        TemplateFormat f = new TemplateFormat(DocxPackage.read(template), DocxPackage.read(template).xml("word/document.xml"));
        assertEquals(f.imageHeight(2), Long.parseLong(size.getAttribute("cy")));
        assertEquals(.1, Double.parseDouble(size.getAttribute("cx")) / Double.parseDouble(size.getAttribute("cy")), .000001);
        for (String attribute : List.of("cx", "cy")) assertEquals(size.getAttribute(attribute), DrawingLayout.child(Xml.all(after, DrawingLayout.A, "xfrm").get(0), DrawingLayout.A, "ext").getAttribute(attribute));
        assertEquals("true", Xml.val(Xml.first(Xml.first(containingParagraph(after), "pPr"), "keepNext")));
    }
    @Test void smallPicturesAreNotEnlargedAndCropRotationAndFlipsSurvive() throws Exception {
        DocxPackage input = DocxPackage.read(root.resolve("examples/image-layout/cases/wrapSquare-left.docx")); Document d = input.xml("word/document.xml");
        Element image = Xml.all(d, DrawingLayout.WP, "anchor").get(0), transform = Xml.all(image, DrawingLayout.A, "xfrm").get(0);
        transform.setAttribute("rot", "5400000"); transform.setAttribute("flipH", "1");
        Element fill = Xml.all(image, "http://schemas.openxmlformats.org/drawingml/2006/picture", "blipFill").get(0);
        Element crop = d.createElementNS(DrawingLayout.A, "a:srcRect"); crop.setAttribute("l", "10000"); crop.setAttribute("r", "10000"); fill.insertBefore(crop, fill.getLastChild());
        input.putXml("word/document.xml", d); Path source = temp.resolve("crop.docx"); input.write(source);
        var files = helper.files(); files.put("objectives", source); Document output = DocxPackage.read(render(files)).xml("word/document.xml");
        Element after = Xml.all(output, DrawingLayout.WP, "anchor").get(0);
        assertEquals(shape(extent(image)), shape(extent(after))); assertEquals(shape(crop), shape(Xml.all(after, DrawingLayout.A, "srcRect").get(0)));
        assertEquals("5400000", Xml.all(after, DrawingLayout.A, "xfrm").get(0).getAttribute("rot")); assertEquals("1", Xml.all(after, DrawingLayout.A, "xfrm").get(0).getAttribute("flipH"));
    }
}
