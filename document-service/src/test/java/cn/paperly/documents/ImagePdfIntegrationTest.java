package cn.paperly.documents;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Assert actual exported coordinates, identity and wrap-side text, rather than merely counting images. */
@EnabledIfEnvironmentVariable(named = "PAPERLY_RUN_PDF_TESTS", matches = "true")
class ImagePdfIntegrationTest {
    @TempDir Path temp;
    final Path root = Path.of("..").toAbsolutePath().normalize();
    final com.fasterxml.jackson.databind.ObjectMapper mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
    LibreOfficeConverter converter() { return new LibreOfficeConverter(System.getenv().getOrDefault("PAPERLY_SOFFICE", "soffice"), Duration.ofSeconds(120)); }
    ReportGenerator.Result generate(ReportData data, Path inputs) throws Exception {
        return new ReportGenerator(new TemplateRenderer(), converter(), mapper).generate(root.resolve("word模版.docx"), data, inputs, temp);
    }
    @Test void mixedInlineFloatingTableAndCrossPagePicturesRenderAtTheirContentLocations() throws Exception {
        ReportData data = mapper.readValue(root.resolve("examples/image-layout/report.json").toFile(), ReportData.class);
        var result = generate(data, root.resolve("examples/image-layout"));
        if (System.getenv("PAPERLY_IMAGE_QA_DIR") != null) {
            Path qa = Path.of(System.getenv("PAPERLY_IMAGE_QA_DIR")); Files.createDirectories(qa);
            Files.copy(result.word(), qa.resolve("scenario.docx"), StandardCopyOption.REPLACE_EXISTING);
            Files.copy(result.pdf(), qa.resolve("scenario.pdf"), StandardCopyOption.REPLACE_EXISTING);
        }
        try (PDDocument pdf = Loader.loadPDF(result.pdf().toFile())) {
            Geometry g = Geometry.read(pdf);
            System.out.println("PDF picture geometry: " + g.pictures);
            assertEquals(8, g.pictures.size());
            assertEquals(List.of("A1", "B2", "C3", "B2", "C3", "A1", "D4", "C3"), g.pictures.stream()
                    .sorted(Comparator.comparingInt(Picture::page).thenComparingDouble(Picture::top).thenComparingDouble(Picture::left)).map(Picture::color).toList(), "Visible image order must match source order");
            Picture first = g.pictures.stream().filter(p -> p.color.equals("A1")).findFirst().orElseThrow();
            assertEquals(6101715 / 12700d, first.right - first.left, .2, "Independent expected value read from template drawing");
            assertBetween(g, "INLINE_BEFORE", first, "图1独立图片A1");
            List<Picture> inline = g.pictures.stream().filter(p -> Set.of("B2", "C3").contains(p.color) && p.right - p.left < 60).toList();
            assertEquals(2, inline.size()); Picture b = inline.stream().filter(p -> p.color.equals("B2")).findFirst().orElseThrow(), c = inline.stream().filter(p -> p.color.equals("C3")).findFirst().orElseThrow();
            Span left = g.span("MIX_LEFT"), middle = g.span("MIX_MIDDLE"), right = g.span("MIX_RIGHT");
            assertEquals(left.page, b.page); assertEquals(b.page, c.page); assertTrue(left.right <= b.left + 1); assertTrue(b.right <= middle.left + 1); assertTrue(middle.right <= c.left + 1); assertTrue(c.right <= right.left + 1);
            Picture floatLeft = g.pictures.stream().filter(p -> p.color.equals("B2") && p.right - p.left > 90).findFirst().orElseThrow();
            Picture floatRight = g.pictures.stream().filter(p -> p.color.equals("C3") && p.right - p.left > 90 && p.right - p.left < 110).findFirst().orElseThrow();
            assertBetween(g, "WRAP_LEFT_BEFORE", floatLeft, "WRAP_LEFT_AFTER"); assertBetween(g, "WRAP_RIGHT_BEFORE", floatRight, "WRAP_RIGHT_AFTER");
            assertWrapSide(g, floatLeft, "right"); assertWrapSide(g, floatRight, "left");
            Picture table = g.pictures.stream().filter(p -> p.color.equals("D4")).findFirst().orElseThrow();
            assertBetween(g, "TABLE_BEFORE", table, "TABLE_AFTER");
            Span cellBefore = g.span("CELL_IMAGE_BEFORE"), cellAfter = g.span("CELL_IMAGE_AFTER");
            assertEquals(cellBefore.left, table.left, .6, "Implicit inline side gaps must not shift a cell image");
            assertTrue(table.right <= cellBefore.left + 263.5 + .6, "Picture exceeds the template third cell's text area (5420-2*75 twips)");
            assertTrue(cellBefore.page < table.page || cellBefore.baseline <= table.top + 1); assertTrue(cellAfter.page > table.page || cellAfter.baseline >= table.bottom - 1);
            Picture last = g.pictures.stream().filter(p -> p.color.equals("C3") && p.right - p.left > 200).findFirst().orElseThrow();
            assertBetween(g, "PAGE_IMAGE_BEFORE", last, "PAGE_IMAGE_AFTER"); assertTrue(last.page > table.page, "Fixture must actually exercise a page transition");
            assertTrue(g.span("图3跨页后的图片C3").page == last.page, "Figure caption must stay with the inline picture");
            for (Picture p : g.pictures) {
                assertTrue(p.left >= 69 && p.right <= 554, "Image outside the template frame: " + p);
                assertTrue(p.top >= 68 && p.bottom < 780, "Image clipped vertically: " + p);
            }
            String retention = System.getenv("PAPERLY_IMAGE_QA_DIR");
            if (retention != null) {
                Path target = Path.of(retention); Files.createDirectories(target);
                mapper.writerWithDefaultPrettyPrinter().writeValue(target.resolve("pdf-geometry.json").toFile(), Map.of("pictures", g.pictures, "pages", pdf.getNumberOfPages()));
            }
        }
    }
    @Test void numberedBodyAndNarrowStandalonePictureRenderWithTemplateWeightAndWidth() throws Exception {
        var fixture = new LayoutRegressionTest(); fixture.temp = temp;
        Path source = fixture.source(true, false);
        ReportData base = mapper.readValue(root.resolve("examples/report.json").toFile(), ReportData.class);
        var sections = new LinkedHashMap<>(base.sections()); sections.put("objectives", source.toString());
        var data = new ReportData("layout-regression",base.basicInfo(),base.reportDate(),base.courses(),base.plans(),sections);
        var result = generate(data,root.resolve("examples"));
        try (PDDocument pdf = Loader.loadPDF(result.pdf().toFile())) {
            Geometry geometry = Geometry.read(pdf);
            Picture image = geometry.pictures.get(0);
            assertEquals(6101715 / 12700d,image.right-image.left,.2,"Narrow source pictures must fill the template figure width");
            assertEquals(1497600d/5760000d,(image.bottom-image.top)/(image.right-image.left),.001);
            var characters = new StringBuilder(); var bold = new ArrayList<Boolean>();
            var reader = new PDFTextStripper() {
                @Override protected void writeString(String text,List<TextPosition> positions) {
                    for (TextPosition position:positions) {
                        boolean weight=position.getFont().getName().toLowerCase(Locale.ROOT).contains("bold") || position.getFont().getFontDescriptor()!=null && position.getFont().getFontDescriptor().isForceBold();
                        for (char c:position.getUnicode().toCharArray()) if (!Character.isWhitespace(c)) { characters.append(c);bold.add(weight); }
                    }
                }
            };
            reader.getText(pdf);
            String prose=LayoutRegressionTest.PROSE.replaceAll("\\s", ""); int start=characters.indexOf(prose);
            assertTrue(start>=0,"Numbered prose must be present in the rendered PDF");
            assertTrue(bold.subList(start,start+prose.length()).stream().noneMatch(Boolean::booleanValue),"Numbered body must render in regular weight");
        }
    }
    @Test void standalonePicturesShareTheFrameEdgeAcrossInheritedCellMargins() throws Exception {
        ReportData data = mapper.readValue(root.resolve("examples/report.json").toFile(), ReportData.class);
        var result = generate(data, root.resolve("examples"));
        try (PDDocument pdf = Loader.loadPDF(result.pdf().toFile())) {
            Geometry g = Geometry.read(pdf); assertEquals(2, g.pictures.size());
            for (Picture image : g.pictures) { assertEquals(6101715 / 12700d, image.right - image.left, .2); assertTrue(image.right <= 553); }
            assertEquals(g.pictures.get(0).left, g.pictures.get(1).left, 1, "Implicit default table-style margins must not move the standalone picture");
        }
    }
    @Test void sameContentTemplateFigureRoundTripKeepsEveryRenderedPageUnchanged() throws Exception {
        Path template = root.resolve("word模版.docx"); DocxPackage pkg = DocxPackage.read(template); Document d = pkg.xml("word/document.xml");
        TemplateFormat f = new TemplateFormat(pkg, d);
        for (Element p : Xml.all(d, "p")) if (DrawingLayout.standaloneInline(p)) {
            // Apply the extracted paragraph and full drawing rules to the original content itself.
            f.applyParagraph(p, f.get(2, TemplateFormat.Role.IMAGE), false);
            f.drawing(2).apply(p, f.columnWidth(2), f.imageHeight(2));
        }
        pkg.putXml("word/document.xml", d); Path copy = temp.resolve("roundtrip.docx"); pkg.write(copy);
        ReportData base = mapper.readValue(root.resolve("examples/report.json").toFile(), ReportData.class);
        var info = base.basicInfo(); var referenceData = new ReportData(base.draftRevision(), new ReportData.BasicInfo("小红", "2025111111", info.college(), info.major(), "计算机1班", "基于xxx的系统", "小鸣"), base.reportDate(), base.courses(), base.plans(), base.sections());
        Path before = temp.resolve("before.pdf"), after = temp.resolve("after.pdf"); converter().convert(template, before, referenceData); converter().convert(copy, after, referenceData);
        try (PDDocument a = Loader.loadPDF(before.toFile()); PDDocument b = Loader.loadPDF(after.toFile())) {
            assertEquals(a.getNumberOfPages(), b.getNumberOfPages());
            Geometry first = Geometry.read(a), second = Geometry.read(b); assertEquals(first.pictures, second.pictures);
            PDFRenderer ar = new PDFRenderer(a), br = new PDFRenderer(b);
            for (int page = 0; page < a.getNumberOfPages(); page++) {
                BufferedImage x = ar.renderImageWithDPI(page, 72), y = br.renderImageWithDPI(page, 72);
                assertEquals(x.getWidth(), y.getWidth()); assertEquals(x.getHeight(), y.getHeight());
                assertArrayEquals(x.getRGB(0, 0, x.getWidth(), x.getHeight(), null, 0, x.getWidth()), y.getRGB(0, 0, y.getWidth(), y.getHeight(), null, 0, y.getWidth()), "Unexpected movement on template page " + (page + 1));
            }
        }
    }
    @Test void tightThroughAndTopBottomWrapKeepTextOutsideThePictureInThePdf() throws Exception {
        ReportData data = mapper.readValue(root.resolve("examples/report.json").toFile(), ReportData.class);
        Map<String, String> sections = new LinkedHashMap<>(data.sections());
        String[] cases = {"wrapTight-left", "wrapThrough-right", "wrapTopAndBottom-left", "cross-paragraph-and-nested"};
        for (int i = 0; i < cases.length; i++) sections.put(ReportData.SECTION_KEYS.get(i + 1), "image-layout/cases/" + cases[i] + ".docx");
        var input = new ReportData("wrap-pdf-cases", data.basicInfo(), data.reportDate(), data.courses(), data.plans(), sections);
        var result = generate(input, root.resolve("examples"));
        try (PDDocument pdf = Loader.loadPDF(result.pdf().toFile())) {
            Geometry g = Geometry.read(pdf); assertEquals(5, g.pictures.size());
            assertWrapSide(g, g.pictures.get(0), "right"); assertWrapSide(g, g.pictures.get(1), "left");
            Picture topBottom = g.pictures.get(2);
            long overlapping = g.glyphs.stream().filter(t -> t.page == topBottom.page && t.baseline > topBottom.top + 2 && t.baseline < topBottom.bottom - 2).count();
            assertEquals(0, overlapping, "Top/bottom wrap must reserve full lines beside the image");
            Picture cross = g.pictures.stream().filter(p -> p.page == g.span("CROSS_BEFORE").page && p.color.equals("B2")).findFirst().orElseThrow();
            assertBetween(g, "CROSS_BEFORE", cross, "CROSS_AFTER"); assertWrapSide(g, cross, "right");
            Picture nested = g.pictures.stream().filter(p -> p.color.equals("D4")).findFirst().orElseThrow();
            Span text = g.span("NESTED_FLOAT_WRAP"); assertEquals(nested.page, text.page); assertTrue(text.left > nested.right + 8);
            assertTrue(text.baseline > nested.top && text.baseline < nested.bottom, "Nested cell text must actually wrap beside its picture");
        }
    }
    private static void assertBetween(Geometry g, String before, Picture image, String after) {
        Span a = g.span(before), b = g.span(after);
        assertTrue(a.page < image.page || a.page == image.page && a.baseline <= image.top + 1, before + " " + a + " => " + image);
        assertTrue(b.page > image.page || b.page == image.page && b.baseline >= image.bottom - 1, image + " => " + after);
    }
    private static void assertWrapSide(Geometry g, Picture p, String side) {
        List<Glyph> beside = g.glyphs.stream().filter(t -> t.page == p.page && t.baseline > p.top + 10 && t.baseline < p.bottom - 2 && !t.text.isBlank()).toList();
        assertTrue(beside.size() > 10, "Fixture must include actual text flowing beside the floating picture: " + p);
        for (Glyph t : beside) if (side.equals("right")) assertTrue(t.left >= p.right + 8, "Text overlaps left-floated picture: " + t + " " + p);
        else assertTrue(t.right <= p.left - 8, "Text overlaps right-floated picture: " + t + " " + p);
    }
    record Picture(int page, String color, double left, double top, double right, double bottom) { }
    record Glyph(int page, String text, double left, double right, double baseline) { }
    record Span(int page, double left, double right, double baseline) { }
    static class Geometry extends PDFTextStripper {
        final List<Picture> pictures = new ArrayList<>(); final List<Glyph> glyphs = new ArrayList<>();
        Geometry() throws IOException { }
        static Geometry read(PDDocument pdf) throws IOException {
            Geometry g = new Geometry(); g.setSortByPosition(true); g.getText(pdf);
            for (int i = 0; i < pdf.getNumberOfPages(); i++) { Images reader = new Images(pdf.getPage(i), i + 1, g.pictures); reader.processPage(pdf.getPage(i)); }
            return g;
        }
        @Override protected void writeString(String text, List<TextPosition> positions) {
            for (TextPosition p : positions) for (int i = 0; i < p.getUnicode().length(); i++) glyphs.add(new Glyph(getCurrentPageNo(), p.getUnicode().substring(i, i + 1), p.getXDirAdj(), p.getXDirAdj() + p.getWidthDirAdj(), p.getYDirAdj()));
        }
        Span span(String token) {
            StringBuilder text = new StringBuilder(); List<Glyph> compact = new ArrayList<>();
            for (Glyph g : glyphs) if (!g.text.isBlank()) { text.append(g.text); compact.add(g); }
            int pos = text.indexOf(token.replaceAll("\\s", "")); assertTrue(pos >= 0, "Missing token " + token);
            List<Glyph> chars = compact.subList(pos, pos + token.replaceAll("\\s", "").length());
            return new Span(chars.get(0).page, chars.stream().mapToDouble(Glyph::left).min().orElseThrow(), chars.stream().mapToDouble(Glyph::right).max().orElseThrow(), chars.get(chars.size() - 1).baseline);
        }
    }
    static class Images extends PDFGraphicsStreamEngine {
        final int page; final List<Picture> out;
        Images(PDPage p, int page, List<Picture> out) { super(p); this.page = page; this.out = out; }
        @Override public void drawImage(PDImage image) throws IOException {
            var transform = getGraphicsState().getCurrentTransformationMatrix();
            Point2D a = transform.transformPoint(0, 0), b = transform.transformPoint(1, 1);
            BufferedImage bitmap = image.getImage();
            // Sample inside the fill, away from the border affected by PDF downsampling/JPEG compression.
            int rgb = bitmap.getRGB(bitmap.getWidth() / 10, bitmap.getHeight() / 10) & 0xffffff;
            int[] colors = {0xe65c5c, 0x4e90dc, 0x61b277, 0xc697db}; String[] names = {"A1", "B2", "C3", "D4"};
            String color = "reference-" + Integer.toHexString(rgb);
            for (int i = 0; i < colors.length; i++) if (Math.abs((rgb >> 16) - (colors[i] >> 16)) < 8 &&
                    Math.abs((rgb >> 8 & 255) - (colors[i] >> 8 & 255)) < 8 && Math.abs((rgb & 255) - (colors[i] & 255)) < 8) color = names[i];
            double height = getPage().getMediaBox().getHeight();
            out.add(new Picture(page, color, Math.min(a.getX(), b.getX()), height - Math.max(a.getY(), b.getY()), Math.max(a.getX(), b.getX()), height - Math.min(a.getY(), b.getY())));
        }
        @Override public void appendRectangle(Point2D a, Point2D b, Point2D c, Point2D d) { }
        @Override public void clip(int rule) { }
        @Override public void moveTo(float x, float y) { }
        @Override public void lineTo(float x, float y) { }
        @Override public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) { }
        @Override public Point2D getCurrentPoint() { return new Point2D.Float(); }
        @Override public void closePath() { }
        @Override public void endPath() { }
        @Override public void strokePath() { }
        @Override public void fillPath(int rule) { }
        @Override public void fillAndStrokePath(int rule) { }
        @Override public void shadingFill(COSName name) { }
    }
}
