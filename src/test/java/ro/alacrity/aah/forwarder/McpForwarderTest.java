package ro.alacrity.aah.forwarder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import ro.alacrity.aah.IntegrationTest;
import ro.alacrity.aah.forwarder.FakeMcpServer.Reply;
import ro.alacrity.aah.mcp.McpUserTokens;

@Import(McpForwarderTest.TokensConfig.class)
class McpForwarderTest extends IntegrationTest {

    static final FakeMcpServer KINA = FakeMcpServer.start();

    @DynamicPropertySource
    static void mcpServers(DynamicPropertyRegistry registry) {
        registry.add("app.mcp.servers.kina.url", KINA::url);
        registry.add("app.mcp.servers.kina.allowed-tools", () -> "search_parts,get_part");
        registry.add("app.mcp.servers.inventree.url", () -> ""); // disabled
    }

    @AfterAll
    static void stopServer() {
        KINA.close();
    }

    /** Stands in for the token service of task 4. */
    static class FakeTokens implements McpUserTokens {
        volatile String current;
        volatile String refreshed;
        final AtomicInteger refreshCalls = new AtomicInteger();
        final List<String> needsAttention = new CopyOnWriteArrayList<>();

        void reset() {
            current = "user-token-1";
            refreshed = null;
            refreshCalls.set(0);
            needsAttention.clear();
        }

        @Override
        public Optional<String> accessToken(UUID userKey, String server) {
            return Optional.ofNullable(current);
        }

        @Override
        public Optional<String> refreshAfterRejection(UUID userKey, String server, String rejectedToken) {
            refreshCalls.incrementAndGet();
            if (refreshed != null) {
                current = refreshed;
            }
            return Optional.ofNullable(refreshed);
        }

        @Override
        public void markNeedsAttention(UUID userKey, String server, String reason) {
            needsAttention.add(server + ": " + reason);
        }
    }

    @TestConfiguration
    static class TokensConfig {
        @Bean
        @Primary
        FakeTokens fakeTokens() {
            return new FakeTokens();
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    RunHandleRegistry handles;

    @Autowired
    FakeTokens tokens;

    final UUID user = UUID.randomUUID();
    String handle;

    @BeforeEach
    void setUp() {
        KINA.reset();
        tokens.reset();
        handle = handles.create(user, "req-1", Set.of("kina"), Duration.ofMinutes(5));
    }

    private ResultActions send(String body) throws Exception {
        return send(body, handle);
    }

    private ResultActions send(String body, String bearer) throws Exception {
        var request = post("/mcp/kina").contentType(MediaType.APPLICATION_JSON).content(body);
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        return mvc.perform(request);
    }

    private static String call(String tool) {
        return """
                {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"%s","arguments":{"q":"10uF"}}}
                """.formatted(tool);
    }

    private static final String TOOLS_LIST = """
            {"jsonrpc":"2.0","id":3,"method":"tools/list"}
            """;

    private static final String TOOLS_LIST_RESULT = """
            {"jsonrpc":"2.0","id":3,"result":{"tools":[
              {"name":"search_parts","inputSchema":{"type":"object"}},
              {"name":"delete_part","inputSchema":{"type":"object"}},
              {"name":"get_part","inputSchema":{"type":"object"}}],"nextCursor":"page-2"}}
            """;

    // --- handles ----------------------------------------------------------------------------------

    @Test
    void requestWithoutHandleIsRejectedAndNeverForwarded() throws Exception {
        send(call("search_parts"), null)
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"));
        assertThat(KINA.received()).isEmpty();
    }

    @Test
    void unknownHandleIsRejected() throws Exception {
        send(call("search_parts"), "not-a-real-handle").andExpect(status().isUnauthorized());
        assertThat(KINA.received()).isEmpty();
    }

    @Test
    void handleForAnotherServerIsRejected() throws Exception {
        String otherHandle = handles.create(user, "req-2", Set.of("inventree"), Duration.ofMinutes(5));
        send(call("search_parts"), otherHandle).andExpect(status().isUnauthorized());
        assertThat(KINA.received()).isEmpty();
    }

    @Test
    void handleStopsWorkingWhenTheRunEnds() throws Exception {
        handles.revoke(handle);
        send(call("search_parts")).andExpect(status().isUnauthorized());
        assertThat(KINA.received()).isEmpty();
    }

    @Test
    void disabledServerIsNotFound() throws Exception {
        String inventreeHandle = handles.create(user, "req-3", Set.of("inventree"), Duration.ofMinutes(5));
        mvc.perform(post("/mcp/inventree").contentType(MediaType.APPLICATION_JSON).content(call("get_part"))
                        .header("Authorization", "Bearer " + inventreeHandle))
                .andExpect(status().isNotFound());
    }

    // --- policy -----------------------------------------------------------------------------------

    @Test
    void batchIsRejectedAndNeverForwarded() throws Exception {
        send("[" + call("search_parts") + "]")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value(-32600));
        assertThat(KINA.received()).isEmpty();
    }

    @Test
    void unparseableBodyIsRejected() throws Exception {
        send("{not json").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value(-32700));
        assertThat(KINA.received()).isEmpty();
    }

    @Test
    void methodOutsideThePolicyIsRefused() throws Exception {
        send("""
                {"jsonrpc":"2.0","id":4,"method":"resources/list"}
                """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(4))
                .andExpect(jsonPath("$.error.code").value(-32601));
        assertThat(KINA.received()).isEmpty();
    }

    @Test
    void toolOutsideTheAllowlistIsRefusedWithoutContactingTheServer() throws Exception {
        send(call("delete_part"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(7))
                .andExpect(jsonPath("$.error.code").value(-32602))
                .andExpect(jsonPath("$.error.message").value("Tool not available: delete_part"));
        assertThat(KINA.received()).isEmpty();
    }

    // --- forwarding -------------------------------------------------------------------------------

    @Test
    void allowedToolCallIsForwardedWithTheUsersTokenNotTheHandle() throws Exception {
        KINA.respond(request -> Reply.json("""
                {"jsonrpc":"2.0","id":7,"result":{"content":[{"type":"text","text":"found"}]}}
                """).withHeader("Mcp-Session-Id", "session-42"));

        mvc.perform(post("/mcp/kina").contentType(MediaType.APPLICATION_JSON).content(call("search_parts"))
                        .header("Authorization", "Bearer " + handle)
                        .header("Mcp-Session-Id", "session-42")
                        .header("MCP-Protocol-Version", "2025-06-18")
                        .header("X-Unrelated", "must-not-pass"))
                .andExpect(status().isOk())
                .andExpect(header().string("Mcp-Session-Id", "session-42"))
                .andExpect(jsonPath("$.result.content[0].text").value("found"));

        assertThat(KINA.received()).hasSize(1);
        FakeMcpServer.Received forwarded = KINA.received().getFirst();
        assertThat(forwarded.header("Authorization")).isEqualTo("Bearer user-token-1");
        assertThat(forwarded.header("Authorization")).doesNotContain(handle);
        assertThat(forwarded.header("Mcp-Session-Id")).isEqualTo("session-42");
        assertThat(forwarded.header("MCP-Protocol-Version")).isEqualTo("2025-06-18");
        assertThat(forwarded.header("X-Unrelated")).isNull();
        assertThat(forwarded.header("Accept")).isEqualTo(McpForwarderController.DEFAULT_ACCEPT);
        assertThat(forwarded.body()).contains("\"name\":\"search_parts\"");
    }

    @Test
    void eventStreamAnswersArePassedThrough() throws Exception {
        String events = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{\"content\":[]}}\n\n";
        KINA.respond(request -> Reply.events(events));

        send(call("get_part"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "text/event-stream"))
                .andExpect(content().string(events));
    }

    @Test
    void initializeAndNotificationsAreForwarded() throws Exception {
        KINA.respond(request -> request.body().contains("notifications/initialized")
                ? Reply.status(202)
                : Reply.json("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-06-18\"}}"));

        send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.protocolVersion").value("2025-06-18"));
        send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")
                .andExpect(status().isAccepted());
        assertThat(KINA.received()).hasSize(2);
    }

    // --- tools/list filtering ---------------------------------------------------------------------

    @Test
    void toolsListHidesToolsOutsideTheAllowlist() throws Exception {
        KINA.respond(request -> Reply.json(TOOLS_LIST_RESULT));

        send(TOOLS_LIST)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.tools.length()").value(2))
                .andExpect(jsonPath("$.result.tools[0].name").value("search_parts"))
                .andExpect(jsonPath("$.result.tools[1].name").value("get_part"))
                .andExpect(jsonPath("$.result.nextCursor").value("page-2"));
    }

    @Test
    void toolsListIsFilteredInEventStreamsToo() throws Exception {
        String compact = TOOLS_LIST_RESULT.replace("\n", "");
        KINA.respond(request -> Reply.events("event: message\nid: 1\ndata: " + compact + "\n\n"));

        String body = send(TOOLS_LIST).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(body).startsWith("event: message\nid: 1\ndata: ");
        assertThat(body).contains("search_parts", "get_part").doesNotContain("delete_part");
    }

    @Test
    void unreadableToolsListFailsClosed() throws Exception {
        KINA.respond(request -> Reply.json("{\"tools\": [ broken"));

        send(TOOLS_LIST).andExpect(status().isBadGateway()).andExpect(jsonPath("$.error.code").value(-32002));
    }

    // --- tokens -----------------------------------------------------------------------------------

    @Test
    void rejectedTokenIsRefreshedOnceAndTheCallRetried() throws Exception {
        tokens.refreshed = "user-token-2";
        KINA.respond(request -> request.header("Authorization").equals("Bearer user-token-1")
                ? Reply.status(401)
                : Reply.json("{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{\"content\":[]}}"));

        send(call("search_parts")).andExpect(status().isOk()).andExpect(jsonPath("$.result.content").isArray());

        assertThat(tokens.refreshCalls).hasValue(1);
        assertThat(KINA.received()).extracting(r -> r.header("Authorization"))
                .containsExactly("Bearer user-token-1", "Bearer user-token-2");
    }

    @Test
    void failedRefreshTellsTheAgentToHaveTheConnectionFixed() throws Exception {
        tokens.refreshed = null;
        KINA.respond(request -> Reply.status(401));

        send(call("search_parts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].text").value(org.hamcrest.Matchers.containsString("needs attention")));

        assertThat(tokens.needsAttention).containsExactly("kina: refresh failed after 401");
        assertThat(KINA.received()).hasSize(1);
    }

    @Test
    void forbiddenIsReportedWithoutRefreshing() throws Exception {
        KINA.respond(request -> Reply.status(403));

        send(call("search_parts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].text").value(org.hamcrest.Matchers.containsString("not allowed")));

        assertThat(tokens.refreshCalls).hasValue(0);
        assertThat(tokens.needsAttention).isEmpty();
    }

    @Test
    void userWhoNeverConnectedTheServerGetsANeedsAttentionError() throws Exception {
        tokens.current = null;

        send(call("search_parts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true));
        assertThat(KINA.received()).isEmpty();
    }

    @Test
    void nonToolRequestsGetAJsonRpcErrorWhenTheConnectionNeedsAttention() throws Exception {
        tokens.current = null;

        send(TOOLS_LIST)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(3))
                .andExpect(jsonPath("$.error.code").value(-32001));
    }

    // --- other HTTP methods -----------------------------------------------------------------------

    @Test
    void getIsNotOffered() throws Exception {
        mvc.perform(get("/mcp/kina").header("Authorization", "Bearer " + handle))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", "POST, DELETE"));
    }

    @Test
    void deleteEndsTheSessionOnTheServer() throws Exception {
        KINA.respond(request -> Reply.status(204));

        mvc.perform(delete("/mcp/kina").header("Authorization", "Bearer " + handle).header("Mcp-Session-Id", "session-42"))
                .andExpect(status().isNoContent());

        assertThat(KINA.received()).singleElement().satisfies(r -> {
            assertThat(r.method()).isEqualTo("DELETE");
            assertThat(r.header("Mcp-Session-Id")).isEqualTo("session-42");
            assertThat(r.header("Authorization")).isEqualTo("Bearer user-token-1");
        });
    }

    @Test
    void deleteWithoutHandleIsRejected() throws Exception {
        mvc.perform(delete("/mcp/kina")).andExpect(status().isUnauthorized());
        assertThat(KINA.received()).isEmpty();
    }
}
