package ro.alacrity.aah.config;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

import ro.alacrity.aah.AahApplication;

/**
 * Starts the real application with one bad setting and checks that it refuses to start, before
 * anything connects to the database or the identity provider.
 */
class StartupRefusesInvalidSettingsTest {

    private static final String CLIENT_ID = "spring.security.oauth2.client.registration.oidc.client-id";
    private static final String CLIENT_SECRET = "spring.security.oauth2.client.registration.oidc.client-secret";

    /** A complete configuration, with {@code override} replacing one entry. Nothing here is ever contacted. */
    private static String[] settingsWith(String key, String value) {
        List<String> args = new ArrayList<>(List.of(
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:1/aah",
                "--spring.datasource.username=aah",
                "--spring.datasource.password=test",
                "--spring.security.oauth2.client.provider.oidc.issuer-uri=http://127.0.0.1:1/application/o/aah/",
                "--" + CLIENT_ID + "=aah-test",
                "--" + CLIENT_SECRET + "=test-secret"));
        args.removeIf(arg -> arg.startsWith("--" + key + "="));
        args.add("--" + key + "=" + value);
        return args.toArray(String[]::new);
    }

    @Test
    void refusesToStartWhenAVariableIsMissing() {
        String[] args = settingsWith(CLIENT_SECRET, "${AAH_TEST_SURELY_MISSING_VARIABLE}");

        assertThatThrownBy(() -> new SpringApplicationBuilder(AahApplication.class).run(args))
                .hasStackTraceContaining(CLIENT_SECRET + " is missing (environment variable AAH_TEST_SURELY_MISSING_VARIABLE)");
    }

    @Test
    void refusesToStartWhenAValueIsStillChangeMe() {
        String[] args = settingsWith(CLIENT_ID, "change-me");

        assertThatThrownBy(() -> new SpringApplicationBuilder(AahApplication.class).run(args))
                .hasStackTraceContaining(CLIENT_ID + " is still 'change-me'");
    }
}
