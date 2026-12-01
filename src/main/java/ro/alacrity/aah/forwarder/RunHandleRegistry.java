package ro.alacrity.aah.forwarder;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * Per-run handles: the only credential the runner ever gets for an MCP server.
 *
 * <p>A handle is random, belongs to one user and one request, works only for the servers listed at
 * creation, and stops working when the run ends ({@link #revoke}) or its lifetime runs out. It is
 * useless outside the forwarder, so the agent process never holds a user's real token.
 *
 * <p>Handles live in memory only: they exist just while a run is in flight.
 */
@Component
public class RunHandleRegistry {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, RunContext> handles = new ConcurrentHashMap<>();
    private final Clock clock;

    public RunHandleRegistry() {
        this(Clock.systemUTC());
    }

    RunHandleRegistry(Clock clock) {
        this.clock = clock;
    }

    /** What a handle stands for. */
    public record RunContext(UUID userKey, String requestId, Set<String> servers, Instant expiresAt) {
        public RunContext {
            servers = Set.copyOf(servers);
        }
    }

    /** Creates a handle for one run. The caller must {@link #revoke} it when the run ends. */
    public String create(UUID userKey, String requestId, Set<String> servers, Duration lifetime) {
        purgeExpired();
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String handle = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        handles.put(handle, new RunContext(userKey, requestId, servers, clock.instant().plus(lifetime)));
        return handle;
    }

    /** The run behind {@code handle}, if the handle is live and valid for {@code server}. */
    public Optional<RunContext> resolve(String handle, String server) {
        if (handle == null || handle.isEmpty()) {
            return Optional.empty();
        }
        RunContext run = handles.get(handle);
        if (run == null) {
            return Optional.empty();
        }
        if (!clock.instant().isBefore(run.expiresAt())) {
            handles.remove(handle, run);
            return Optional.empty();
        }
        return run.servers().contains(server) ? Optional.of(run) : Optional.empty();
    }

    /** Ends the handle immediately. Safe to call more than once. */
    public void revoke(String handle) {
        if (handle != null) {
            handles.remove(handle);
        }
    }

    private void purgeExpired() {
        Instant now = clock.instant();
        handles.values().removeIf(run -> !now.isBefore(run.expiresAt()));
    }
}
