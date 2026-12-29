package io.github.isinghayush007.jarhound.advisory;

import io.github.isinghayush007.jarhound.common.diagnostics.RestClientInterceptor;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

@SpringBootApplication
public class AdvisoryServer {

    public static void main(String[] args) {
        SpringApplication.run(AdvisoryServer.class, args);
    }

    @Bean
    ServerHttpHeaderValidator serverHttpHeaderValidator() {
        // The default refuses any Origin but does not check Host; restrict Host to local names
        // so DNS rebinding from a browser page cannot reach the server.
        return DefaultServerTransportSecurityValidator.builder()
                .allowedHost("127.0.0.1:*")
                .allowedHost("localhost:*")
                .build();
    }

    @Bean
    OsvClient osvClient(
            JsonMapper jsonMapper,
            @Value("${jarhound.advisory.osv-url}") String url,
            @Value("${jarhound.advisory.osv-batch-url}") String batchUrl,
            @Value("${jarhound.advisory.timeout}") long timeoutMs) {
        return new OsvClient(restClient(timeoutMs), jsonMapper, url, batchUrl, timeoutMs);
    }

    @Bean
    DepsDevClient depsDevClient(
            JsonMapper jsonMapper,
            @Value("${jarhound.advisory.deps-dev-url}") String url,
            @Value("${jarhound.advisory.timeout}") long timeoutMs) {
        return new DepsDevClient(restClient(timeoutMs), jsonMapper, url, timeoutMs);
    }

    @Bean
    McpSyncToolRepository advisoryToolRepository(ObjectProvider<List<McpSyncTool>> tools) {
        return new AdvisoryToolRepository(tools);
    }

    private static RestClient restClient(long timeoutMs) {
        Duration timeout = Duration.ofMillis(timeoutMs);
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(timeout).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(timeout);
        return RestClient.builder()
                .requestFactory(requestFactory)
                .requestInterceptor(new RestClientInterceptor())
                .build();
    }
}
