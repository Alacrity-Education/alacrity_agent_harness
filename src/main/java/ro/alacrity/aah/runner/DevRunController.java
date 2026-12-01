package ro.alacrity.aah.runner;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import ro.alacrity.aah.forwarder.RunHandleRegistry;
import ro.alacrity.aah.mcp.McpProperties;
import ro.alacrity.aah.runner.RunnerClient.Limits;
import ro.alacrity.aah.runner.RunnerClient.McpServerRef;
import ro.alacrity.aah.runner.RunnerClient.RunRequest;
import ro.alacrity.aah.runner.RunnerClient.RunnerException;

/**
 * DEVELOPMENT ONLY ({@code dev} profile, localhost only): starts one agent run without WhatsApp, to test
 * the Spring app, the forwarder and the runner together. Replaced by the real message flow in task 5.
 *
 * <pre>curl -s localhost:8080/dev/run -H 'Content-Type: application/json' -d '{"message":"Find a 10uF 0805 capacitor"}'</pre>
 */
@RestController
@Profile("dev")
public class DevRunController {

    /** A fixed fake user, so the static development tokens are used. */
    static final UUID DEV_USER = new UUID(0, 1);

    static final String SYSTEM_PROMPT = """
            You are the Alacrity assistant. You answer questions about electronic parts using the tools you have.
            Answer briefly; the answer is read on a phone. If a tool fails, say so plainly.""";

    public record DevRunBody(String message) {}

    private final RunnerClient runner;
    private final RunHandleRegistry handles;
    private final McpProperties mcp;

    public DevRunController(RunnerClient runner, RunHandleRegistry handles, McpProperties mcp) {
        this.runner = runner;
        this.handles = handles;
        this.mcp = mcp;
    }

    @PostMapping("/dev/run")
    public ResponseEntity<?> run(@RequestBody DevRunBody body, HttpServletRequest request) {
        if (!isLoopback(request.getRemoteAddr())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (body == null || body.message() == null || body.message().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "message is required"));
        }

        String requestId = UUID.randomUUID().toString();
        Set<String> servers = new LinkedHashSet<>();
        mcp.servers().forEach((name, server) -> {
            if (server.enabled()) {
                servers.add(name);
            }
        });
        Limits limits = new Limits(5, 0.05, 60_000);
        String handle = handles.create(DEV_USER, requestId, servers, Duration.ofMillis(limits.timeoutMs()).plusSeconds(10));
        try {
            List<McpServerRef> refs = new ArrayList<>();
            for (String name : servers) {
                refs.add(new McpServerRef(name, runner.forwarderUrl(name), handle));
            }
            return ResponseEntity.ok(runner.run(new RunRequest(requestId, SYSTEM_PROMPT, List.of(), body.message(), refs, limits)));
        } catch (RunnerException e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", e.getMessage()));
        } finally {
            handles.revoke(handle); // the handle stops working as soon as the run ends
        }
    }

    private static boolean isLoopback(String address) {
        try {
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
