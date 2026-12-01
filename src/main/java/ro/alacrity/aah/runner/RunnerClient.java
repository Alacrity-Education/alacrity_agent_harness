package ro.alacrity.aah.runner;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * Calls the runner's {@code POST /run} (CONTEXT.md → The runner → Contract).
 *
 * <p>The call blocks until the run ends. To cancel a run, the caller's timeout closes the connection;
 * the runner notices and aborts.
 */
@Component
@EnableConfigurationProperties(RunnerClient.RunnerProperties.class)
public class RunnerClient {

    /**
     * @param url              the runner's base URL, e.g. {@code http://runner:8787}
     * @param sharedSecret     sent as {@code X-Runner-Secret} on every call
     * @param forwarderBaseUrl how the runner reaches this app's forwarder, e.g. {@code http://app:8080}
     */
    @ConfigurationProperties("app.runner")
    public record RunnerProperties(String url, String sharedSecret, String forwarderBaseUrl) {}

    public record McpServerRef(String name, String url, String handle) {}

    public record HistoryEntry(String role, String text) {}

    public record Limits(int maxTurns, double maxBudgetUsd, long timeoutMs) {}

    public record RunRequest(String requestId, String systemPrompt, List<HistoryEntry> history, String message,
            List<McpServerRef> mcpServers, Limits limits) {}

    public record Usage(long inputTokens, long outputTokens, long cacheReadInputTokens, long cacheCreationInputTokens) {}

    public record RunResult(String requestId, String text, Map<String, String> mcpStatus, List<String> toolsCalled,
            int numTurns, Usage usage, double costUsd, String error) {}

    /** The runner could not be reached or did not answer as agreed. */
    public static class RunnerException extends Exception {
        public RunnerException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final Duration GRACE = Duration.ofSeconds(5);

    private final RunnerProperties properties;
    private final JsonMapper json;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public RunnerClient(RunnerProperties properties, JsonMapper json) {
        this.properties = properties;
        this.json = json;
    }

    /** The forwarder URL the runner should use for {@code server}. */
    public String forwarderUrl(String server) {
        return properties.forwarderBaseUrl().replaceAll("/+$", "") + "/mcp/" + server;
    }

    public RunResult run(RunRequest request) throws RunnerException {
        // A little longer than the run's own timer, so the runner can report "timeout" itself.
        Duration timeout = Duration.ofMillis(request.limits().timeoutMs()).plus(GRACE);
        HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(properties.url().replaceAll("/+$", "") + "/run"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("X-Runner-Secret", properties.sharedSecret())
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(request)))
                .build();
        try {
            HttpResponse<byte[]> response = http.send(httpRequest, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new RunnerException("Runner answered HTTP " + response.statusCode(), null);
            }
            return json.readValue(response.body(), RunResult.class);
        } catch (IOException e) {
            throw new RunnerException("Runner unreachable or timed out: " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RunnerException("Interrupted", e);
        }
    }
}
