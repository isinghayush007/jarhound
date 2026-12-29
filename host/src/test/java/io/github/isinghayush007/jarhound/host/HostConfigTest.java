package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

class HostConfigTest {

    private static HostConfig config(String baseUrl, String apiKey) {
        return new HostConfig(
                new HostConfig.Llm(baseUrl, apiKey, "model", 1000),
                Map.of(),
                1000,
                10,
                200000,
                "auto",
                "auto",
                "auto",
                128000,
                null,
                null);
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

    private static HostConfig load(String profile) {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(HostApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .run("--spring.profiles.active=" + profile)) {
            return context.getBean(HostConfig.class);
        }
    }

    @Test
    void defaultConfigurationHasWorkspaceAndAdvisoryAlwaysLoadedAndAutoSearch() {
        HostConfig config = load("");

        assertThat(config.toolSearchMode()).isEqualTo(HostConfig.ToolSearchMode.AUTO);
        assertThat(config.contextBudget()).isEqualTo(128000);
        assertThat(config.servers()).containsOnlyKeys("workspace", "advisory");
        assertThat(config.servers().get("workspace").alwaysLoaded()).isTrue();
        assertThat(config.servers().get("advisory").alwaysLoaded()).isTrue();
        assertThat(config.servers().get("workspace").env()).isNull();
        assertThat(config.servers().get("workspace").approvalTools())
                .containsExactly("apply_upgrade", "check_build");
        assertThat(config.servers().get("workspace").toolTimeouts()).containsEntry("check_build", 660000L);
    }

    @Test
    void githubProfileAddsDockerServerWithTokenEnvPatternsAndNoAlwaysLoadedTools() {
        HostConfig config = load("github");

        assertThat(config.servers()).containsOnlyKeys("workspace", "advisory", "github");
        HostConfig.Server github = config.servers().get("github");
        assertThat(github.command())
                .containsExactly(
                        "docker",
                        "run",
                        "-i",
                        "--rm",
                        "--name",
                        github.command().get(5),
                        "-v",
                        "./config/certificates:/etc/jarhound-certificates:ro",
                        "-e",
                        "SSL_CERT_DIR=/etc/ssl/certs:/etc/jarhound-certificates",
                        "-e",
                        "GITHUB_PERSONAL_ACCESS_TOKEN",
                        "-e",
                        "GITHUB_TOOLSETS=all",
                        "-e",
                        "GITHUB_EXCLUDE_TOOLS=get_secret_scanning_alert,list_secret_scanning_alerts",
                        "ghcr.io/github/github-mcp-server:v2.4.2",
                        "stdio");
        assertThat(github.command().get(5)).matches("jarhound-github-[0-9a-f-]{36}");
        assertThat(github.env()).containsExactly("GITHUB_PERSONAL_ACCESS_TOKEN");
        assertThat(github.readOnlyTools())
                .containsExactlyElementsOf(ServerConnectionsTest.GITHUB_READ_ONLY_PATTERNS);
        assertThat(github.approvalTools()).containsExactly("issue_write", "add_issue_comment");
        assertThat(github.alwaysLoaded()).isFalse();
    }

    @Test
    void cacheAndNoticesAreOnByDefaultAndBothCanBeSwitchedOff() {
        HostConfig defaults = load("");
        assertThat(defaults.cacheEnabled()).isTrue();
        assertThat(defaults.noticesEnabled()).isTrue();

        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(HostApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .run("--jarhound.cache=false", "--jarhound.notices=false")) {
            HostConfig config = context.getBean(HostConfig.class);
            assertThat(config.cacheEnabled()).isFalse();
            assertThat(config.noticesEnabled()).isFalse();
        }
    }

    @Test
    void unknownToolSearchValueIsRefusedWithTheAllowedValues() {
        HostConfig config = new HostConfig(
                new HostConfig.Llm("http://localhost:1", "", "model", 1000),
                Map.of(),
                1000,
                10,
                200000,
                "auto",
                "sometimes",
                128000,
                null,
                null);

        org.assertj.core.api.Assertions.assertThatThrownBy(config::toolSearchMode)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("auto, on or off");
    }
}
