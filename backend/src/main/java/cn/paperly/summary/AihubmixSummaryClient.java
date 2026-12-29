package cn.paperly.summary;

import cn.paperly.ai.AihubmixChat;
import java.io.IOException;
import java.time.Duration;

final class AihubmixSummaryClient extends AihubmixChat implements SummaryPipeline.Model {
    static final int DEFAULT_WRITE_MAX_TOKENS = 8192;
    private final int writeMaxTokens;

    AihubmixSummaryClient(String baseUrl, String apiKey, Duration timeout) {
        this(baseUrl, apiKey, timeout, DEFAULT_WRITE_MAX_TOKENS);
    }

    AihubmixSummaryClient(String baseUrl, String apiKey, Duration timeout, int writeMaxTokens) {
        super(baseUrl, apiKey, timeout);
        if (writeMaxTokens < 256 || writeMaxTokens > 32768)
            throw new IllegalArgumentException("Summary write token budget must be 256-32768");
        this.writeMaxTokens = writeMaxTokens;
    }

    @Override
    public Response call(String model, String instructions, String payload) throws IOException {
        return call(model, instructions, payload, SummaryPrompt.WRITE.equals(instructions) ? writeMaxTokens : 4096);
    }
}
