package ro.alacrity.aah.forwarder;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import ro.alacrity.aah.forwarder.ForwarderPolicy.Decision;
import ro.alacrity.aah.forwarder.ForwarderPolicy.Reason;
import ro.alacrity.aah.mcp.McpProperties;

class ForwarderPolicyTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final ForwarderPolicy policy = new ForwarderPolicy(new McpProperties(Map.of(
            "kina", new McpProperties.Server("http://kina/mcp", List.of("search_parts", "get_part"), null),
            "off", new McpProperties.Server("", List.of("search_parts"), null))));

    private JsonNode parse(String text) {
        return json.readTree(text);
    }

    @Test
    void allowedMethodsPass() {
        for (String method : ForwarderPolicy.ALLOWED_METHODS) {
            if (method.equals("tools/call")) {
                continue;
            }
            assertThat(policy.check("kina", parse("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\"}")))
                    .isInstanceOf(Decision.Allow.class);
        }
    }

    @Test
    void everyOtherMethodIsDenied() {
        for (String method : List.of("resources/list", "resources/read", "prompts/get", "sampling/createMessage",
                "logging/setLevel", "completion/complete", "notifications/cancelled", "TOOLS/CALL")) {
            Decision decision = policy.check("kina", parse("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\"}"));
            assertThat(decision).isEqualTo(new Decision.Deny(Reason.METHOD_NOT_ALLOWED, method, java.util.Optional.empty()));
        }
    }

    @Test
    void messagesWithoutAMethodAreDenied() {
        // e.g. a client's reply to a server request (sampling, elicitation)
        assertThat(policy.check("kina", parse("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}")))
                .isInstanceOf(Decision.Deny.class);
        assertThat(policy.check("kina", parse("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":42}")))
                .isInstanceOf(Decision.Deny.class);
    }

    @Test
    void batchesAreDenied() {
        Decision decision = policy.check("kina", parse("[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}]"));
        assertThat(decision).isInstanceOfSatisfying(Decision.Deny.class,
                deny -> assertThat(deny.reason()).isEqualTo(Reason.NOT_AN_OBJECT));
    }

    @Test
    void toolCallsPassOnlyForAllowlistedNames() {
        assertThat(policy.check("kina", call("search_parts"))).isInstanceOf(Decision.Allow.class);
        assertThat(policy.check("kina", call("delete_part")))
                .isInstanceOfSatisfying(Decision.Deny.class, deny -> assertThat(deny.reason()).isEqualTo(Reason.TOOL_NOT_ALLOWED));
        assertThat(policy.check("kina", call("Search_Parts"))).isInstanceOf(Decision.Deny.class);
        assertThat(policy.check("kina", parse("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"}")))
                .isInstanceOf(Decision.Deny.class);
    }

    @Test
    void toolCallsToDisabledOrUnknownServersAreDenied() {
        assertThat(policy.check("off", call("search_parts"))).isInstanceOf(Decision.Deny.class);
        assertThat(policy.check("nope", call("search_parts"))).isInstanceOf(Decision.Deny.class);
    }

    @Test
    void toolsListKeepsOnlyAllowlistedTools() {
        JsonNode message = parse("""
                {"jsonrpc":"2.0","id":3,"result":{"tools":[
                  {"name":"search_parts"},{"name":"delete_part"},{"name":"get_part"},{"noname":true}]}}
                """);

        assertThat(policy.filterToolsList("kina", message)).isTrue();

        assertThat(message.path("result").path("tools").valueStream().map(t -> t.get("name").asString()))
                .containsExactly("search_parts", "get_part");
    }

    @Test
    void toolsListOfAnUnknownServerKeepsNothing() {
        JsonNode message = parse("{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"tools\":[{\"name\":\"search_parts\"}]}}");
        policy.filterToolsList("nope", message);
        assertThat(message.path("result").path("tools").size()).isZero();
    }

    private JsonNode call(String tool) {
        return parse("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\"}}");
    }
}
