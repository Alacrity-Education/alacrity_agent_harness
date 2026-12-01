package ro.alacrity.aah.mcp;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The MCP servers AAH knows about, by name ({@code kina}, {@code inventree}, ...).
 *
 * <p>A server whose {@code url} is empty is disabled: the forwarder treats it as unknown.
 */
@ConfigurationProperties("app.mcp")
public record McpProperties(Map<String, Server> servers) {

    public McpProperties {
        servers = servers == null ? Map.of() : Map.copyOf(servers);
    }

    /**
     * @param url          the server's MCP endpoint, e.g. {@code https://kina.alacrity.ro/mcp}
     * @param allowedTools the tools the agent may call, by exact name; everything else is blocked
     * @param devToken     development only: one static access token used for every user (see
     *                     {@link DevStaticMcpUserTokens}); empty in production
     */
    public record Server(String url, List<String> allowedTools, String devToken) {

        public Server {
            allowedTools = allowedTools == null ? List.of()
                    : allowedTools.stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
        }

        public boolean enabled() {
            return url != null && !url.isBlank();
        }
    }

    /** The configuration of an enabled server, or empty if the name is unknown or disabled. */
    public Optional<Server> enabledServer(String name) {
        return Optional.ofNullable(servers.get(name)).filter(Server::enabled);
    }
}
