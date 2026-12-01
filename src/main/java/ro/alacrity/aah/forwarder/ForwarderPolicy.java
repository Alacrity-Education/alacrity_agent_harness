package ro.alacrity.aah.forwarder;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import ro.alacrity.aah.mcp.McpProperties;

/**
 * What the agent may send to an MCP server through the forwarder. Deny by default.
 *
 * <p>This limits what <em>the agent</em> may do (read-only tools, listed by name). What <em>the
 * user</em> may do is still decided by the MCP server itself, from the user's own token.
 */
@Component
public class ForwarderPolicy {

    /** The only JSON-RPC methods forwarded. Everything else (resources, prompts, sampling replies, ...) is refused. */
    static final Set<String> ALLOWED_METHODS = Set.of(
            "initialize",
            "notifications/initialized",
            "ping",
            "tools/list",
            "tools/call");

    static final String TOOLS_LIST = "tools/list";
    static final String TOOLS_CALL = "tools/call";

    private final McpProperties properties;

    public ForwarderPolicy(McpProperties properties) {
        this.properties = properties;
    }

    /** The outcome of checking one client message. */
    public sealed interface Decision {
        /** The message may be forwarded. {@code toolName} is set for {@code tools/call}. */
        record Allow(String method, Optional<String> toolName) implements Decision {}

        /** The message is refused; nothing is sent to the server. */
        record Deny(Reason reason, String method, Optional<String> toolName) implements Decision {}
    }

    public enum Reason {
        NOT_AN_OBJECT,     // a JSON-RPC batch (array) or not JSON-RPC at all
        METHOD_NOT_ALLOWED,
        TOOL_NOT_ALLOWED
    }

    /** Checks one message sent by the runner's MCP client to {@code server}. */
    public Decision check(String server, JsonNode message) {
        if (message == null || !message.isObject()) {
            return new Decision.Deny(Reason.NOT_AN_OBJECT, null, Optional.empty());
        }
        JsonNode methodNode = message.get("method");
        String method = methodNode != null && methodNode.isString() ? methodNode.asString() : null;
        if (method == null || !ALLOWED_METHODS.contains(method)) {
            return new Decision.Deny(Reason.METHOD_NOT_ALLOWED, method, Optional.empty());
        }
        if (!TOOLS_CALL.equals(method)) {
            return new Decision.Allow(method, Optional.empty());
        }
        Optional<String> tool = toolName(message);
        if (tool.isPresent() && allowedTools(server).contains(tool.get())) {
            return new Decision.Allow(method, tool);
        }
        return new Decision.Deny(Reason.TOOL_NOT_ALLOWED, method, tool);
    }

    /**
     * Removes every tool that is not on the server's allowlist from a {@code tools/list} result.
     * Returns {@code true} if the message was a {@code tools/list} result and was changed in place.
     */
    public boolean filterToolsList(String server, JsonNode message) {
        if (message == null || !message.isObject()) {
            return false;
        }
        JsonNode tools = message.path("result").path("tools");
        if (!(tools instanceof ArrayNode array)) {
            return false;
        }
        List<String> allowed = allowedTools(server);
        boolean changed = false;
        for (int i = array.size() - 1; i >= 0; i--) {
            JsonNode name = array.get(i).get("name");
            if (name == null || !name.isString() || !allowed.contains(name.asString())) {
                array.remove(i);
                changed = true;
            }
        }
        return changed;
    }

    private List<String> allowedTools(String server) {
        return properties.enabledServer(server).map(McpProperties.Server::allowedTools).orElse(List.of());
    }

    private static Optional<String> toolName(JsonNode message) {
        JsonNode params = message.get("params");
        if (params instanceof ObjectNode && params.get("name") != null && params.get("name").isString()) {
            return Optional.of(params.get("name").asString());
        }
        return Optional.empty();
    }
}
