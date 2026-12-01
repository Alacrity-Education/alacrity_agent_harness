package ro.alacrity.aah.forwarder;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class RunHandleRegistryTest {

    /** A clock the test moves by hand. */
    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-01T10:00:00Z");

        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private final MutableClock clock = new MutableClock();
    private final RunHandleRegistry registry = new RunHandleRegistry(clock);
    private final UUID user = UUID.randomUUID();

    @Test
    void handleResolvesToItsRunForItsServers() {
        String handle = registry.create(user, "req-1", Set.of("kina"), Duration.ofMinutes(2));

        assertThat(registry.resolve(handle, "kina")).hasValueSatisfying(run -> {
            assertThat(run.userKey()).isEqualTo(user);
            assertThat(run.requestId()).isEqualTo("req-1");
        });
        assertThat(registry.resolve(handle, "inventree")).isEmpty();
    }

    @Test
    void handlesAreRandomAndLongEnough() {
        String a = registry.create(user, "req-1", Set.of("kina"), Duration.ofMinutes(2));
        String b = registry.create(user, "req-1", Set.of("kina"), Duration.ofMinutes(2));

        assertThat(a).isNotEqualTo(b).hasSize(43); // 32 random bytes, base64url without padding
    }

    @Test
    void handleExpires() {
        String handle = registry.create(user, "req-1", Set.of("kina"), Duration.ofMinutes(2));

        clock.now = clock.now.plus(Duration.ofMinutes(2));

        assertThat(registry.resolve(handle, "kina")).isEmpty();
    }

    @Test
    void revokedHandleStopsWorking() {
        String handle = registry.create(user, "req-1", Set.of("kina"), Duration.ofMinutes(2));

        registry.revoke(handle);
        registry.revoke(handle); // twice is fine

        assertThat(registry.resolve(handle, "kina")).isEmpty();
    }

    @Test
    void emptyOrUnknownHandleResolvesToNothing() {
        assertThat(registry.resolve(null, "kina")).isEmpty();
        assertThat(registry.resolve("", "kina")).isEmpty();
        assertThat(registry.resolve("unknown", "kina")).isEmpty();
    }
}
