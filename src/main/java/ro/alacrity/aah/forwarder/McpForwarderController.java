package ro.alacrity.aah.forwarder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import ro.alacrity.aah.forwarder.ForwarderConfig.ForwarderProperties;
import ro.alacrity.aah.forwarder.ForwarderPolicy.Decision;
import ro.alacrity.aah.forwarder.RunHandleRegistry.RunContext;
import ro.alacrity.aah.mcp.McpProperties;
import ro.alacrity.aah.mcp.McpUserTokens;

/**
 * The only path from the agent to an MCP server (Streamable HTTP transport).
 *
 * <p>The runner calls {@code /mcp/{server}} with a per-run handle as its bearer token. The forwarder
 * checks the handle, applies {@link ForwarderPolicy}, replaces the handle with the user's real access
 * token and sends the message to the server configured under that name. The upstream URL never
 * comes from the request.
 *
 * <p>This endpoint must only be reachable from the runner's internal network: the reverse proxy never
 * routes {@code /mcp/**}.
 */
@RestController
@RequestMapping("/mcp/{server}")
public class McpForwarderController {

    private static final Logger log = LoggerFactory.getLogger(McpForwarderController.class);
    /** One line per tool call: who, which server and tool, how long, outcome. Never arguments or results. */
    private static final Logger audit = LoggerFactory.getLogger("aah.audit.mcp");

    static final int MAX_REQUEST_BYTES = 1024 * 1024;
    static final int MAX_TOOLS_LIST_BYTES = 10 * 1024 * 1024;

    /** Request headers passed on to the server. Everything else, {@code Authorization} included, is dropped. */
    static final List<String> FORWARDED_REQUEST_HEADERS = List.of("Mcp-Session-Id", "MCP-Protocol-Version", "Last-Event-ID");
    /** Response headers passed back to the runner. */
    static final List<String> RETURNED_RESPONSE_HEADERS = List.of("Content-Type", "Mcp-Session-Id", "MCP-Protocol-Version");
    static final String DEFAULT_ACCEPT = "application/json, text/event-stream";

    private final RunHandleRegistry handles;
    private final ForwarderPolicy policy;
    private final McpProperties properties;
    private final McpUserTokens tokens;
    private final HttpClient http;
    private final ForwarderProperties forwarderProperties;
    private final JsonMapper json;

    public McpForwarderController(RunHandleRegistry handles, ForwarderPolicy policy, McpProperties properties,
            McpUserTokens tokens, HttpClient mcpUpstreamHttpClient, ForwarderProperties forwarderProperties,
            JsonMapper json) {
        this.handles = handles;
        this.policy = policy;
        this.properties = properties;
        this.tokens = tokens;
        this.http = mcpUpstreamHttpClient;
        this.forwarderProperties = forwarderProperties;
        this.json = json;
    }

    /** Everything about the message being handled, for responses and the audit line. */
    private record Call(String server, RunContext run, String method, Optional<String> tool, JsonNode id, long startedNanos) {
        boolean isToolCall() {
            return ForwarderPolicy.TOOLS_CALL.equals(method);
        }
    }

    @PostMapping
    public void post(@PathVariable String server, HttpServletRequest request, HttpServletResponse response) throws IOException {
        long started = System.nanoTime();
        Optional<RunContext> run = authenticate(request, server);
        if (run.isEmpty()) {
            unauthorized(response);
            return;
        }
        Optional<McpProperties.Server> config = properties.enabledServer(server);
        if (config.isEmpty()) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) {
            writeJson(response, 413, jsonRpcError(null, -32600, "Request too large"));
            return;
        }
        JsonNode message;
        try {
            message = json.readTree(body);
        } catch (JacksonException e) {
            writeJson(response, 400, jsonRpcError(null, -32700, "Parse error"));
            return;
        }

        Decision decision = policy.check(server, message);
        JsonNode id = message.isObject() ? message.get("id") : null;
        if (decision instanceof Decision.Deny deny) {
            Call call = new Call(server, run.get(), deny.method(), deny.toolName(), id, started);
            refuse(call, deny, response);
            return;
        }
        Decision.Allow allow = (Decision.Allow) decision;
        Call call = new Call(server, run.get(), allow.method(), allow.toolName(), id, started);

        String token = tokens.accessToken(run.get().userKey(), server).orElse(null);
        if (token == null) {
            needsAttention(call, response, "not connected");
            return;
        }

        HttpResponse<InputStream> upstream;
        try {
            upstream = send(config.get(), "POST", body, token, request);
            if (upstream.statusCode() == 401) {
                // The token was rejected: refresh once (under the token service's lock) and retry.
                upstream.body().close();
                Optional<String> fresh = tokens.refreshAfterRejection(run.get().userKey(), server, token);
                if (fresh.isEmpty()) {
                    tokens.markNeedsAttention(run.get().userKey(), server, "refresh failed after 401");
                    needsAttention(call, response, "refresh failed");
                    return;
                }
                upstream = send(config.get(), "POST", body, fresh.get(), request);
                if (upstream.statusCode() == 401) {
                    upstream.body().close();
                    tokens.markNeedsAttention(run.get().userKey(), server, "rejected after refresh");
                    needsAttention(call, response, "rejected after refresh");
                    return;
                }
            }
        } catch (IOException e) {
            log.warn("MCP server '{}' unreachable: {}", server, e.toString());
            toolOrRpcError(call, response, -32002, "The " + server + " server is unreachable right now.", "unreachable");
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            toolOrRpcError(call, response, -32002, "The request was interrupted.", "interrupted");
            return;
        }

        if (upstream.statusCode() == 403) {
            // The user is not allowed to do this. Refreshing would not help.
            upstream.body().close();
            toolOrRpcError(call, response, -32003,
                    "Your account is not allowed to use this on " + server + ".", "forbidden");
            return;
        }
        relay(call, upstream, response);
    }

    /** Ends an MCP session on the server. */
    @DeleteMapping
    public void delete(@PathVariable String server, HttpServletRequest request, HttpServletResponse response) throws IOException {
        Optional<RunContext> run = authenticate(request, server);
        if (run.isEmpty()) {
            unauthorized(response);
            return;
        }
        Optional<McpProperties.Server> config = properties.enabledServer(server);
        Optional<String> token = tokens.accessToken(run.get().userKey(), server);
        if (config.isEmpty() || token.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        try {
            HttpResponse<InputStream> upstream = send(config.get(), "DELETE", null, token.get(), request);
            upstream.body().close();
            response.setStatus(upstream.statusCode());
        } catch (IOException e) {
            response.setStatus(HttpServletResponse.SC_BAD_GATEWAY);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            response.setStatus(HttpServletResponse.SC_BAD_GATEWAY);
        }
    }

    /** Server-to-client streams (GET) are not offered: the agent only makes requests. */
    @GetMapping
    public void get(HttpServletResponse response) {
        response.setHeader(HttpHeaders.ALLOW, "POST, DELETE");
        response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
    }

    // --- authentication -------------------------------------------------------------------------

    private Optional<RunContext> authenticate(HttpServletRequest request, String server) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Optional.empty();
        }
        return handles.resolve(header.substring(7).strip(), server);
    }

    private static void unauthorized(HttpServletResponse response) {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    }

    // --- upstream -------------------------------------------------------------------------------

    private HttpResponse<InputStream> send(McpProperties.Server config, String method, byte[] body, String token,
            HttpServletRequest request) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.url()))
                .timeout(forwarderProperties.upstreamTimeout())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header(HttpHeaders.ACCEPT, Optional.ofNullable(request.getHeader(HttpHeaders.ACCEPT)).orElse(DEFAULT_ACCEPT));
        for (String name : FORWARDED_REQUEST_HEADERS) {
            String value = request.getHeader(name);
            if (value != null) {
                builder.header(name, value);
            }
        }
        if (body != null) {
            builder.header(HttpHeaders.CONTENT_TYPE, "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    /** Passes the server's answer back: streamed as it arrives, except tools/list, which is filtered. */
    private void relay(Call call, HttpResponse<InputStream> upstream, HttpServletResponse response) throws IOException {
        int status = upstream.statusCode();
        response.setStatus(status);
        for (String name : RETURNED_RESPONSE_HEADERS) {
            upstream.headers().firstValue(name).ifPresent(value -> response.setHeader(name, value));
        }
        String contentType = upstream.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElse("");
        boolean success = status >= 200 && status < 300;

        try (InputStream in = upstream.body()) {
            if (success && ForwarderPolicy.TOOLS_LIST.equals(call.method())) {
                byte[] filtered = filterToolsList(call.server(), in, contentType);
                if (filtered == null) {
                    // Fail closed: an answer we can't parse could hide tools that are not allowed.
                    response.reset();
                    writeJson(response, 502, jsonRpcError(call.id(), -32002, "Unreadable tools/list answer"));
                    return;
                }
                response.getOutputStream().write(filtered);
            } else {
                stream(in, response.getOutputStream());
            }
        } finally {
            if (call.isToolCall()) {
                audit(call, success ? "ok" : "upstream_" + status);
            }
        }
    }

    private static void stream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            out.flush(); // server-sent events must reach the runner as they arrive
        }
    }

    // --- tools/list filtering -------------------------------------------------------------------

    /** The filtered body, or {@code null} if it could not be parsed. */
    private byte[] filterToolsList(String server, InputStream in, String contentType) throws IOException {
        byte[] raw = in.readNBytes(MAX_TOOLS_LIST_BYTES + 1);
        if (raw.length > MAX_TOOLS_LIST_BYTES) {
            return null;
        }
        if (contentType.toLowerCase().startsWith("text/event-stream")) {
            String filtered = filterEventStream(server, new String(raw, StandardCharsets.UTF_8));
            return filtered == null ? null : filtered.getBytes(StandardCharsets.UTF_8);
        }
        try {
            JsonNode message = json.readTree(raw);
            policy.filterToolsList(server, message);
            return json.writeValueAsBytes(message);
        } catch (JacksonException e) {
            return null;
        }
    }

    /**
     * Filters every JSON-RPC message in a server-sent event stream. An event whose data can't be parsed
     * is dropped (fail closed). Returns {@code null} if nothing parseable was found.
     */
    String filterEventStream(String server, String text) {
        String[] events = text.replace("\r\n", "\n").split("\n\n");
        List<String> out = new ArrayList<>();
        for (String event : events) {
            if (event.isBlank()) {
                continue;
            }
            List<String> otherLines = new ArrayList<>();
            StringBuilder data = new StringBuilder();
            boolean hasData = false;
            for (String line : event.split("\n")) {
                if (line.startsWith("data:")) {
                    String value = line.substring(5);
                    if (value.startsWith(" ")) {
                        value = value.substring(1);
                    }
                    if (hasData) {
                        data.append('\n');
                    }
                    data.append(value);
                    hasData = true;
                } else {
                    otherLines.add(line);
                }
            }
            if (!hasData) {
                out.add(event);
                continue;
            }
            try {
                JsonNode message = json.readTree(data.toString());
                policy.filterToolsList(server, message);
                otherLines.add("data: " + json.writeValueAsString(message));
                out.add(String.join("\n", otherLines));
            } catch (JacksonException e) {
                log.warn("Dropped an unparseable event from the tools/list answer of '{}'", server);
            }
        }
        return out.isEmpty() ? null : String.join("\n\n", out) + "\n\n";
    }

    // --- refusals and errors --------------------------------------------------------------------

    private void refuse(Call call, Decision.Deny deny, HttpServletResponse response) throws IOException {
        switch (deny.reason()) {
            case NOT_AN_OBJECT -> {
                log.warn("Forwarder refused a JSON-RPC batch or non-object message for '{}' (request {})",
                        call.server(), call.run().requestId());
                writeJson(response, 400, jsonRpcError(null, -32600, "Batches and non-object messages are not supported"));
            }
            case METHOD_NOT_ALLOWED -> {
                log.warn("Forwarder refused method '{}' for '{}' (request {})",
                        call.method(), call.server(), call.run().requestId());
                writeJson(response, call.id() == null ? 400 : 200, jsonRpcError(call.id(), -32601, "Method not allowed"));
            }
            case TOOL_NOT_ALLOWED -> {
                audit(call, "blocked");
                writeJson(response, 200, jsonRpcError(call.id(), -32602,
                        "Tool not available: " + call.tool().orElse("(none)")));
            }
        }
    }

    private void needsAttention(Call call, HttpServletResponse response, String outcome) throws IOException {
        toolOrRpcError(call, response, -32001,
                "The connection to " + call.server() + " needs attention. The user has to reconnect it on the connect page.",
                "needs_attention_" + outcome.replace(' ', '_'));
    }

    /**
     * For a tool call, a tool result with {@code isError} (the agent reads it and tells the user);
     * for any other request, a JSON-RPC error.
     */
    private void toolOrRpcError(Call call, HttpServletResponse response, int code, String text, String outcome)
            throws IOException {
        if (call.isToolCall()) {
            audit(call, outcome);
            ObjectNode result = json.createObjectNode();
            result.putArray("content").addObject().put("type", "text").put("text", text);
            result.put("isError", true);
            ObjectNode message = jsonRpcBase(call.id());
            message.set("result", result);
            writeJson(response, 200, message);
        } else {
            writeJson(response, call.id() == null ? 502 : 200, jsonRpcError(call.id(), code, text));
        }
    }

    private ObjectNode jsonRpcError(JsonNode id, int code, String message) {
        ObjectNode node = jsonRpcBase(id);
        node.putObject("error").put("code", code).put("message", message);
        return node;
    }

    private ObjectNode jsonRpcBase(JsonNode id) {
        ObjectNode node = json.createObjectNode();
        node.put("jsonrpc", "2.0");
        if (id != null) {
            node.set("id", id);
        } else {
            node.putNull("id");
        }
        return node;
    }

    private void writeJson(HttpServletResponse response, int status, JsonNode body) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getOutputStream().write(json.writeValueAsBytes(body));
    }

    private void audit(Call call, String outcome) {
        long millis = (System.nanoTime() - call.startedNanos()) / 1_000_000;
        audit.info("mcp_tool_call user={} request={} server={} tool={} outcome={} duration_ms={}",
                call.run().userKey(), call.run().requestId(), call.server(), call.tool().orElse("-"), outcome, millis);
    }
}
