package ro.alacrity.aah.forwarder;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import ro.alacrity.aah.mcp.McpProperties;

@Configuration
@EnableConfigurationProperties({McpProperties.class, ForwarderConfig.ForwarderProperties.class})
public class ForwarderConfig {

    /**
     * @param connectTimeout  how long to wait for a TCP connection to an MCP server
     * @param upstreamTimeout how long to wait for an MCP server to start answering a request
     */
    @ConfigurationProperties("app.forwarder")
    public record ForwarderProperties(Duration connectTimeout, Duration upstreamTimeout) {
        public ForwarderProperties {
            connectTimeout = connectTimeout == null ? Duration.ofSeconds(10) : connectTimeout;
            upstreamTimeout = upstreamTimeout == null ? Duration.ofMinutes(2) : upstreamTimeout;
        }
    }

    /**
     * The client used to call MCP servers with users' tokens. Redirects are never followed: a
     * redirect could send the user's token to a host that is not the configured server.
     */
    @Bean
    HttpClient mcpUpstreamHttpClient(ForwarderProperties properties) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(properties.connectTimeout())
                .build();
    }
}
