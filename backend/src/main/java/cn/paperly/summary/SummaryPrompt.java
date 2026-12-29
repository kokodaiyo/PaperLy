package cn.paperly.summary;

import cn.paperly.files.ReportFiles;
import cn.paperly.ai.StructuredJson;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class SummaryPrompt {
    static final String SELECT = load("select-evidence");
    static final String SELECT_BATCH = SELECT + "\n本次只为输入 categories 列出的类别选择证据，其他类别不得输出。"
            + "仍须检查输入的全部章节，保留跨章节限制与冲突。类别没有依据时返回空 groups，不得编造。";
    static final String WRITE = load("write-summary");
    static final String VERIFY = load("verify-summary");
    // Bump the prefix when extraction or validation semantics change.
    static final String VERSION = "opening-report-v2.3-" +
            ReportFiles.hash((SELECT + "\n" + WRITE + "\n" + VERIFY).getBytes(StandardCharsets.UTF_8)).substring(0, 16);

    static String versionForWriteBudget(int writeMaxTokens) {
        return VERSION + "-w" + writeMaxTokens;
    }

    static String versionForDelivery(int writeMaxTokens, SummaryPipeline.Delivery delivery) {
        return versionForWriteBudget(writeMaxTokens) + (delivery == SummaryPipeline.Delivery.BULK ? ""
                : "-staged-v1-" + ReportFiles.hash(SELECT_BATCH.getBytes(StandardCharsets.UTF_8)).substring(0, 8));
    }

    static <T> T decode(ObjectMapper json, String supplied, Class<T> type) throws IOException {
        return StructuredJson.decode(json, supplied, type);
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
