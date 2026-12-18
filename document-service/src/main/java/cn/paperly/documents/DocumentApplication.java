package cn.paperly.documents;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

@SpringBootApplication
public class DocumentApplication {
    public static void main(String[] args) {
        var app = new SpringApplication(DocumentApplication.class);
        app.setDefaultProperties(Map.of("spring.main.web-application-type", "none", "spring.main.banner-mode", "off", "logging.level.root", "WARN", "logging.level.org.docx4j", "ERROR"));
        try (var context = app.run(args)) {
            var options = context.getBean(ApplicationArguments.class);
            if (options.containsOption("help") || !options.containsOption("request")) {
                System.out.println("用法：java -jar document-service.jar --request=report.json --template=word模版.docx --output=output");
                return;
            }
            Path request = Path.of(options.getOptionValues("request").get(0)).toAbsolutePath();
            Path template = Path.of(option(options, "template", "word模版.docx")).toAbsolutePath();
            Path output = Path.of(option(options, "output", "output")).toAbsolutePath();
            ObjectMapper mapper = context.getBean(ObjectMapper.class);
            ReportData data = mapper.readValue(request.toFile(), ReportData.class);
            var result = context.getBean(ReportGenerator.class).generate(template, data, request.getParent(), output);
            System.out.println("生成成功，共 " + result.pages() + " 页");
            System.out.println("Word: " + result.word()); System.out.println("PDF: " + result.pdf());
            System.out.println("任务记录: " + result.directory().resolve("manifest.json"));
        } catch (Exception e) {
            System.err.println((e instanceof DocumentException d ? d.code() : "INVALID_REQUEST") + ": " +
                    (e instanceof DocumentException ? e.getMessage() : "请求文件无法读取，请检查 JSON 内容及参数"));
            System.exit(1);
        }
    }
    static String option(ApplicationArguments args, String key, String fallback) {
        return args.containsOption(key) ? args.getOptionValues(key).get(0) : fallback;
    }
    @Bean ObjectMapper objectMapper() { return JsonMapper.builder().addModule(new JavaTimeModule()).build(); }
    @Bean TemplateRenderer templateRenderer() { return new TemplateRenderer(); }
    @Bean LibreOfficeConverter converter() {
        return new LibreOfficeConverter(System.getenv().getOrDefault("PAPERLY_SOFFICE", "soffice"),
                Duration.ofSeconds(Long.parseLong(System.getenv().getOrDefault("PAPERLY_PDF_TIMEOUT_SECONDS", "120"))));
    }
    @Bean ReportGenerator generator(TemplateRenderer renderer, LibreOfficeConverter converter, ObjectMapper mapper) {
        return new ReportGenerator(renderer, converter, mapper);
    }
}
