package cn.paperly.documents;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.text.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import java.awt.geom.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Regression checks the actual exported glyph and underline coordinates, not just OOXML presence. */
@EnabledIfEnvironmentVariable(named = "PAPERLY_RUN_PDF_TESTS", matches = "true")
class CoverPdfAlignmentTest {
    @TempDir Path temp;
    final Path root = Path.of("..").toAbsolutePath().normalize();

    @Test void detectsTheReportedOffsetInThePriorPdf() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(root.resolve("examples/generated-v2/report.pdf").toFile())) {
            Geometry g = geometry(pdf); Span major = g.value("计算机科学与技术");
            assertFalse(g.covered(major), "The archived PDF must expose the original alignment bug");
            System.out.println("Prior major value coordinates: " + major + "; nearby underlines=" + g.nearby(major));
        }
    }

    @Test void everyValueIncludingItsFirstAndLastGlyphIsUnderlinedForDifferentLengths() throws Exception {
        var mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
        ReportData data = mapper.readValue(root.resolve("examples/report.json").toFile(), ReportData.class);
        var alt = new ReportData("cover-short-values", new ReportData.BasicInfo("王明", "2026000002", "信息学院", "人工智能", "2026级二班", "文档排版研究", "赵老师"),
                data.reportDate(), data.courses(), data.plans(), data.sections());
        var generator = new ReportGenerator(new TemplateRenderer(), new LibreOfficeConverter(
                System.getenv().getOrDefault("PAPERLY_SOFFICE", "soffice"), Duration.ofSeconds(120)), mapper);
        for (ReportData input : List.of(data, alt)) {
            var result = generator.generate(root.resolve("word模版.docx"), input, root.resolve("examples"), temp);
            try (PDDocument pdf = Loader.loadPDF(result.pdf().toFile())) {
                Geometry g = geometry(pdf); var info = input.basicInfo();
                double minStart = Double.POSITIVE_INFINITY, maxStart = 0;
                for (String value : List.of(info.topic(), info.studentNumber(), info.name(), info.college(), info.major(), info.className(), info.supervisor())) {
                    Span span = g.value(value);
                    assertTrue(g.covered(span), () -> "Value does not lie entirely over its underline: " + value + " " + span + " lines=" + g.nearby(span));
                    minStart = Math.min(minStart, span.left()); maxStart = Math.max(maxStart, span.left());
                    System.out.println("Aligned cover value: " + value + " " + span + "; underline=" + g.nearby(span));
                }
                assertTrue(maxStart - minStart < 1, "All cover values must start in the extracted template column");
            }
        }
    }
    private Geometry geometry(PDDocument pdf) throws IOException {
        PositionedText text = new PositionedText(); text.setStartPage(1); text.setEndPage(1); text.setSortByPosition(true); text.getText(pdf);
        Lines lines = new Lines(pdf.getPage(0)); lines.processPage(pdf.getPage(0)); return new Geometry(text.glyphs, lines.lines);
    }
    record Glyph(String text, double x, double y, double width) { }
    record Span(double left, double right, double baseline) { }
    record Rule(double left, double right, double y) { }
    static class PositionedText extends PDFTextStripper {
        final List<Glyph> glyphs = new ArrayList<>();
        PositionedText() throws IOException { }
        @Override protected void writeString(String s, List<TextPosition> positions) {
            for (TextPosition p : positions) {
                String unicode = p.getUnicode();
                for (int i = 0; i < unicode.length(); i++) if (!Character.isWhitespace(unicode.charAt(i)))
                    glyphs.add(new Glyph(unicode.substring(i, i + 1), p.getXDirAdj() + p.getWidthDirAdj() * i / unicode.length(), p.getYDirAdj(), p.getWidthDirAdj() / unicode.length()));
            }
        }
    }
    record Geometry(List<Glyph> glyphs, List<Rule> rules) {
        Span value(String text) {
            String all = glyphs.stream().map(Glyph::text).reduce("", String::concat), compact = text.replaceAll("\\s", "");
            int start = all.indexOf(compact); assertTrue(start >= 0, text);
            List<Glyph> selected = glyphs.subList(start, start + compact.length());
            assertTrue(selected.stream().mapToDouble(Glyph::y).max().orElseThrow() - selected.stream().mapToDouble(Glyph::y).min().orElseThrow() < 1,
                    "The example cover value unexpectedly wrapped: " + text);
            return new Span(selected.stream().mapToDouble(Glyph::x).min().orElseThrow(),
                    selected.stream().mapToDouble(g -> g.x() + g.width()).max().orElseThrow(), selected.get(0).y());
        }
        List<Rule> nearby(Span span) {
            return rules.stream().filter(l -> l.y() > span.baseline() && l.y() - span.baseline() < 6).sorted(Comparator.comparingDouble(Rule::left)).toList();
        }
        boolean covered(Span span) {
            double covered = span.left();
            for (Rule line : nearby(span)) {
                if (line.left() <= covered + 0.6 && line.right() > covered) covered = line.right();
                if (covered >= span.right() - 0.6) return true;
            }
            return false;
        }
    }
    static class Lines extends PDFGraphicsStreamEngine {
        final List<Rule> lines = new ArrayList<>(); final Path2D.Double path = new Path2D.Double(); final double pageHeight;
        Lines(PDPage page) { super(page); pageHeight = page.getMediaBox().getHeight(); }
        @Override public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {
            path.moveTo(p0.getX(), p0.getY()); path.lineTo(p1.getX(), p1.getY()); path.lineTo(p2.getX(), p2.getY()); path.lineTo(p3.getX(), p3.getY()); path.closePath();
        }
        @Override public void drawImage(PDImage image) { }
        @Override public void clip(int rule) { }
        @Override public void moveTo(float x, float y) { path.moveTo(x, y); }
        @Override public void lineTo(float x, float y) { path.lineTo(x, y); }
        @Override public void curveTo(float a, float b, float c, float d, float e, float f) { path.curveTo(a, b, c, d, e, f); }
        @Override public Point2D getCurrentPoint() { return path.getCurrentPoint(); }
        @Override public void closePath() { path.closePath(); }
        @Override public void endPath() { path.reset(); }
        @Override public void strokePath() { record(); path.reset(); }
        @Override public void fillPath(int rule) { record(); path.reset(); }
        @Override public void fillAndStrokePath(int rule) { record(); path.reset(); }
        @Override public void shadingFill(COSName name) { }
        private void record() {
            Rectangle2D b = path.getBounds2D();
            if (b.getHeight() < 2 && b.getWidth() > 1) lines.add(new Rule(b.getMinX(), b.getMaxX(), pageHeight - b.getCenterY()));
        }
    }
}
