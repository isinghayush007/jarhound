package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class HostConfigTest {

    private static HostConfig config(String baseUrl, String apiKey) {
        return new HostConfig(
                new HostConfig.Llm(baseUrl, apiKey, "model", 1000), Map.of(), 1000, 10, 200000, "auto");
    }

    @Test
    void localhostAddressesNeedNoKey() {
        assertThat(config("http://localhost:11434/v1", "").llm().isLocalhost()).isTrue();
        assertThat(config("http://127.0.0.1:11434/v1", "").llm().isLocalhost()).isTrue();
        assertThat(config("http://[::1]:11434/v1", "").llm().isLocalhost()).isTrue();
        assertThat(config("http://LOCALHOST:11434/v1", "").llm().isLocalhost()).isTrue();
    }

    @Test
    void otherAddressesAreNotLocalhost() {
        assertThat(config("https://generativelanguage.googleapis.com/v1beta/openai", "").llm().isLocalhost())
                .isFalse();
        assertThat(config("not a url", "").llm().isLocalhost()).isFalse();
        assertThat(config(null, "").llm().isLocalhost()).isFalse();
    }

    @Test
    void hasApiKeyRequiresNonBlankText() {
        assertThat(config("http://localhost", "key").llm().hasApiKey()).isTrue();
        assertThat(config("http://localhost", "").llm().hasApiKey()).isFalse();
        assertThat(config("http://localhost", "  ").llm().hasApiKey()).isFalse();
        assertThat(config("http://localhost", null).llm().hasApiKey()).isFalse();
    }
}
