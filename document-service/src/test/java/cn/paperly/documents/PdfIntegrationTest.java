package cn.paperly.documents;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import java.nio.file.*;
import java.time.Duration;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "PAPERLY_RUN_PDF_TESTS", matches = "true")
class PdfIntegrationTest {
    @TempDir Path temp;
    @Test void longCourseAndPlanTablesRepeatHeadersWithoutLosingRows() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        var mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
        var data = mapper.readValue(root.resolve("examples/report.json").toFile(), ReportData.class);
        var courses = new java.util.ArrayList<ReportData.Course>();
        for (int i = 1; i <= 60; i++) courses.add(new ReportData.Course("跨页测试课程" + i, java.math.BigDecimal.ONE, "85"));
        var plans = new java.util.ArrayList<ReportData.Plan>();
        for (int i = 1; i <= 25; i++) plans.add(new ReportData.Plan(data.reportDate(), data.reportDate().plusDays(i),
                "计划" + i + "：完成文档生成、输入校验、权限管理与历史版本检查。", "成果" + i + "：形成可检查的测试结果与报告文件。"));
        var longData = new ReportData(data.draftRevision(), data.basicInfo(), data.reportDate(), courses, plans, data.sections());
        var generator = new ReportGenerator(new TemplateRenderer(), new LibreOfficeConverter(
                System.getenv().getOrDefault("PAPERLY_SOFFICE", "soffice"), Duration.ofSeconds(120)), mapper);
        var result = generator.generate(root.resolve("word模版.docx"), longData, root.resolve("examples"), temp);
        try (var pdf = Loader.loadPDF(result.pdf().toFile())) {
            String text = new PDFTextStripper().getText(pdf).replaceAll("\\s", "");
            assertTrue(text.contains("跨页测试课程60")); assertTrue(text.contains("成果25"));
            assertTrue(text.split("课程名称", -1).length - 1 >= 2, "Course headers must repeat");
            assertTrue(text.split("预期效果", -1).length - 1 >= 2, "Plan headers must repeat");
        }
    }
    @Test void twoSimultaneousJobsHaveIndependentWordPdfAndManifests() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        var mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
        var data = mapper.readValue(root.resolve("examples/report.json").toFile(), ReportData.class);
        var info = data.basicInfo();
        var other = new ReportData("demo-revision-2", new ReportData.BasicInfo("另一学生", "2026000002", info.college(),
                info.major(), info.className(), "另一课题的报告排版测试", info.supervisor()), data.reportDate(), data.courses(), data.plans(), data.sections());
        var generator = new ReportGenerator(new TemplateRenderer(), new LibreOfficeConverter(
                System.getenv().getOrDefault("PAPERLY_SOFFICE", "soffice"), Duration.ofSeconds(120)), mapper);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> generator.generate(root.resolve("word模版.docx"), data, root.resolve("examples"), temp));
            var second = pool.submit(() -> generator.generate(root.resolve("word模版.docx"), other, root.resolve("examples"), temp));
            var a = first.get(150, TimeUnit.SECONDS); var b = second.get(150, TimeUnit.SECONDS);
            assertNotEquals(a.jobId(), b.jobId()); assertNotEquals(a.inputSha256(), b.inputSha256());
            for (var result : java.util.List.of(a, b)) {
                assertTrue(result.pages() >= 3);
                assertEquals("SUCCEEDED", mapper.readTree(result.directory().resolve("manifest.json").toFile()).get("status").asText());
                try (var pdf = Loader.loadPDF(result.pdf().toFile())) {
                    String raw = new PDFTextStripper().getText(pdf);
                    String text = raw.replaceAll("\\s", "");
                    assertTrue(text.contains(result == a ? "2026000001" : "2026000002"));
                    assertFalse(text.contains(result == a ? "2026000002" : "2026000001"));
                    for (String expected : java.util.List.of("研究背景与意义", "研究内容与目标", "研究方案与技术路线", "课题特色与创新", "研究基础与工作条件", "主要参考文献")) assertTrue(text.contains(expected), expected);
                    int images = 0;
                    for (var page : pdf.getPages()) for (var name : page.getResources().getXObjectNames()) if (page.getResources().isImageXObject(name)) images++;
                    assertTrue(images >= 2);
                    assertEquals(5, java.util.regex.Pattern.compile("(?m)^1\\.\\s+验证输入").matcher(raw).results().count(), () -> "Each uploaded section must start its own list:\n" + raw);
                    assertEquals(595.3, pdf.getPage(0).getMediaBox().getWidth(), 1.0);
                    assertEquals(841.9, pdf.getPage(0).getMediaBox().getHeight(), 1.0);
                    var headingPages = new java.util.HashSet<Integer>();
                    String[] starts = {"一、立题依据", "二、研究内容和目标", "三、研究方案设计", "四、本研究课题", "五、研究基础与工作条件"};
                    for (int page = 1; page <= pdf.getNumberOfPages(); page++) {
                        PDFTextStripper pageReader = new PDFTextStripper(); pageReader.setStartPage(page); pageReader.setEndPage(page); pageReader.setSortByPosition(true);
                        String content = pageReader.getText(pdf).replaceAll("\\s", "");
                        assertFalse(content.replace("开题报告", "").matches("\\d*"), "Unexpected blank page " + page);
                        for (String start : starts) if (content.contains(start)) {
                            assertTrue(content.indexOf(start) < 40, "Each of five sections must start at the top of a new page"); headingPages.add(page);
                        }
                    }
                    assertEquals(5, headingPages.size());
                    assertTrue(text.contains("1.1研究背景与意义")); assertTrue(text.contains("1.2国内外研究现状"));
                    assertTrue(text.contains("（1）国内研究现状"));
                    assertFalse(text.matches("(?s).*第\\d+段[:：].*"));
                }
            }
        } finally { pool.shutdownNow(); }
    }
}
