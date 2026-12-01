package ro.alacrity.aah.mcp;

import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Development stand-in for the real token service (task 4): every user gets the same static token
 * configured in {@code MCP_<SERVER>_DEV_TOKEN} (for KINA, a static token created in its web UI).
 *
 * <p>This breaks the rule that each MCP call carries the user's own token, so it is only for the
 * runner spike and local development. It logs a warning at startup for every server that uses it,
 * and is replaced by the connect-page tokens in task 4.
 */
@Component
public class DevStaticMcpUserTokens implements McpUserTokens {

    private static final Logger log = LoggerFactory.getLogger(DevStaticMcpUserTokens.class);

    private final McpProperties properties;

    public DevStaticMcpUserTokens(McpProperties properties) {
        this.properties = properties;
        properties.servers().forEach((name, server) -> {
            if (server.enabled() && hasDevToken(server)) {
                log.warn("MCP server '{}' uses a static development token for every user. Never use this in production.", name);
            }
        });
    }

    @Override
    public Optional<String> accessToken(UUID userKey, String server) {
        return properties.enabledServer(server).filter(DevStaticMcpUserTokens::hasDevToken).map(McpProperties.Server::devToken);
    }

    @Override
    public Optional<String> refreshAfterRejection(UUID userKey, String server, String rejectedToken) {
        return Optional.empty(); // a static token can't be refreshed
    }

    @Override
    public void markNeedsAttention(UUID userKey, String server, String reason) {
        log.warn("Static development token for MCP server '{}' was rejected: {}", server, reason);
    }

    private static boolean hasDevToken(McpProperties.Server server) {
        return server.devToken() != null && !server.devToken().isBlank();
    }
}
