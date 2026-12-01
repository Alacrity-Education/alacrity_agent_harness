package ro.alacrity.aah.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import ro.alacrity.aah.config.RequiredSettingsValidator.InvalidSettingsException;

class RequiredSettingsValidatorTest {

    private static StandardEnvironment environment(Map<String, Object> properties) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
        return environment;
    }

    @Test
    void missingVariableIsReportedWithItsName() {
        var env = environment(Map.of(
                "spring.security.oauth2.client.registration.oidc.client-secret", "${AAH_TEST_SURELY_MISSING}"));

        InvalidSettingsException e = catchThrowableOfType(InvalidSettingsException.class,
                () -> RequiredSettingsValidator.validate(env));

        assertThat(e.problems()).containsExactly(
                "spring.security.oauth2.client.registration.oidc.client-secret is missing"
                        + " (environment variable AAH_TEST_SURELY_MISSING)");
    }

    @Test
    void exampleValueIsRejected() {
        var env = environment(Map.of(
                "spring.datasource.password", "${AAH_TEST_PASS}",
                "AAH_TEST_PASS", "change-me",
                "app.direct", "change-me"));

        InvalidSettingsException e = catchThrowableOfType(InvalidSettingsException.class,
                () -> RequiredSettingsValidator.validate(env));

        assertThat(e.problems()).containsExactlyInAnyOrder(
                "spring.datasource.password is still 'change-me' (environment variable AAH_TEST_PASS)",
                "app.direct is still 'change-me'");
    }

    @Test
    void onlyVariablesWithoutADefaultAreNamed() {
        var env = environment(Map.of(
                "spring.datasource.url", "jdbc:postgresql://${AAH_TEST_HOST:localhost}:5432/${AAH_TEST_DATABASE}"));

        InvalidSettingsException e = catchThrowableOfType(InvalidSettingsException.class,
                () -> RequiredSettingsValidator.validate(env));

        assertThat(e.problems()).containsExactly(
                "spring.datasource.url is missing (environment variable AAH_TEST_DATABASE)");
    }

    @Test
    void requiredVariableSetToEmptyIsRejected() {
        var env = environment(Map.of(
                "spring.security.oauth2.client.provider.oidc.issuer-uri", "${AAH_TEST_ISSUER}",
                "AAH_TEST_ISSUER", ""));

        InvalidSettingsException e = catchThrowableOfType(InvalidSettingsException.class,
                () -> RequiredSettingsValidator.validate(env));

        assertThat(e.problems()).containsExactly(
                "spring.security.oauth2.client.provider.oidc.issuer-uri is empty (environment variable AAH_TEST_ISSUER)");
    }

    @Test
    void literalPlaceholderLeftInAValueIsRejected() {
        var env = environment(Map.of("app.token", "prefix-${NOT_RESOLVED"));

        InvalidSettingsException e = catchThrowableOfType(InvalidSettingsException.class,
                () -> RequiredSettingsValidator.validate(env));

        assertThat(e.problems()).hasSize(1);
    }

    @Test
    void defaultsAndEmptyOptionalValuesAreAccepted() {
        var env = environment(Map.of(
                "app.trust-proxy-headers", "${AAH_TEST_SURELY_MISSING:false}",
                "app.optional", "${AAH_TEST_SURELY_MISSING:}",
                "spring.datasource.url", "jdbc:postgresql://${AAH_TEST_HOST:localhost}:5432/aah"));

        assertThatCode(() -> RequiredSettingsValidator.validate(env)).doesNotThrowAnyException();
    }

    @Test
    void settingsOutsideTheCheckedPrefixesAreIgnored() {
        var env = environment(Map.of("logging.level.root", "${AAH_TEST_SURELY_MISSING}"));

        assertThatCode(() -> RequiredSettingsValidator.validate(env)).doesNotThrowAnyException();
    }

    @Test
    void valuesAreNeverPartOfTheMessage() {
        var env = environment(Map.of(
                "spring.datasource.password", "${AAH_TEST_PASS}",
                "AAH_TEST_PASS", "s3cret-value",
                "app.other", "change-me"));

        InvalidSettingsException e = catchThrowableOfType(InvalidSettingsException.class,
                () -> RequiredSettingsValidator.validate(env));

        assertThat(e.getMessage()).doesNotContain("s3cret-value");
    }
}
