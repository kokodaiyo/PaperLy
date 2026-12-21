package cn.paperly.summary;

import cn.paperly.files.ReportFiles;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class SummaryPrompt {
    static final String SELECT = load("select-evidence");
    static final String WRITE = load("write-summary");
    static final String VERIFY = load("verify-summary");
    // Bump the prefix when extraction or validation semantics change.
    static final String VERSION = "opening-report-v2.3-" +
            ReportFiles.hash((SELECT + "\n" + WRITE + "\n" + VERIFY).getBytes(StandardCharsets.UTF_8)).substring(0, 16);

    static String versionForWriteBudget(int writeMaxTokens) {
        return VERSION + "-w" + writeMaxTokens;
    }

    static <T> T decode(ObjectMapper json, String supplied, Class<T> type) throws IOException {
        if (supplied == null || supplied.length() > 32_000) throw new IOException("Invalid model result");
        String content = supplied.strip();
        if (content.startsWith("```json") && content.endsWith("```"))
            content = content.substring(7, content.length() - 3).strip();
        try (var parser = json.createParser(content)) {
            parser.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());
            T result = json.readerFor(type)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .readValue(parser);
            if (result == null) throw new IOException("Invalid model result");
            return result;
        }
    }

    private static String load(String name) {
        try (var stream = SummaryPrompt.class.getResourceAsStream("/summary/" + name + ".txt")) {
            if (stream == null) throw new IllegalStateException("Summary prompt is missing");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("Summary prompt is unavailable", error);
        }
    }
}
