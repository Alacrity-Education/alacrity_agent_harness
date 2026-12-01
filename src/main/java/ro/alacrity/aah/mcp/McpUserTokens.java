package ro.alacrity.aah.mcp;

import java.util.Optional;
import java.util.UUID;

/**
 * Where the forwarder gets a user's current access token for an MCP server.
 *
 * <p>The real implementation (task 4) reads the tokens the user obtained on the connect page and
 * refreshes them under a lock. The forwarder never stores tokens itself.
 */
public interface McpUserTokens {

    /** The user's current access token for {@code server}, or empty if the user has not connected it. */
    Optional<String> accessToken(UUID userKey, String server);

    /**
     * Called when the server rejected {@code rejectedToken} with 401. Returns a fresh token to retry
     * with once, or empty if refreshing failed.
     */
    Optional<String> refreshAfterRejection(UUID userKey, String server, String rejectedToken);

    /** The connection can't be used any more; the user has to reconnect it on the connect page. */
    void markNeedsAttention(UUID userKey, String server, String reason);
}
