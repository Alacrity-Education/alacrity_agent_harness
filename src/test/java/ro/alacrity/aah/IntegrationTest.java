package ro.alacrity.aah;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Base for tests that start the whole application: a real PostgreSQL (shared by all test classes,
 * started once) and a fake OIDC issuer so the login configuration can be discovered.
 */
@SpringBootTest
@AutoConfigureMockMvc
public abstract class IntegrationTest {

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");
    protected static final FakeOidcIssuer ISSUER;

    static {
        POSTGRES.start();
        ISSUER = FakeOidcIssuer.start();
        // Testcontainers' Ryuk removes the container when the JVM exits; the issuer dies with the JVM.
    }

    @DynamicPropertySource
    static void applicationSettings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.security.oauth2.client.provider.oidc.issuer-uri", ISSUER::issuerUri);
        registry.add("spring.security.oauth2.client.registration.oidc.client-id", () -> "aah-test");
        registry.add("spring.security.oauth2.client.registration.oidc.client-secret", () -> "test-secret");
        registry.add("app.runner.shared-secret", () -> "test-runner-secret");
    }
}
