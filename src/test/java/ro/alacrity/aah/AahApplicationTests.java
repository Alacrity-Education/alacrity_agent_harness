package ro.alacrity.aah;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The application starts with a complete configuration: real PostgreSQL, a fake OIDC issuer. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AahApplicationTests {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    static final FakeOidcIssuer issuer = FakeOidcIssuer.start();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.security.oauth2.client.provider.oidc.issuer-uri", issuer::issuerUri);
        registry.add("spring.security.oauth2.client.registration.oidc.client-id", () -> "aah-test");
        registry.add("spring.security.oauth2.client.registration.oidc.client-secret", () -> "test-secret");
    }

    @AfterAll
    static void stopIssuer() {
        issuer.close();
    }

    @Autowired
    MockMvc mvc;

    @Test
    void healthIsUpWithoutLogin() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                // Anonymous callers see the status only, never component details.
                .andExpect(jsonPath("$.components").doesNotExist());
    }

    @Test
    void otherActuatorEndpointsAreNotExposed() throws Exception {
        // Not exposed at all, so even the login redirect never leads to them.
        mvc.perform(get("/actuator/env")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/actuator")).andExpect(status().is3xxRedirection());
    }

    @Test
    void everythingElseRequiresTheAuthentikLogin() throws Exception {
        mvc.perform(get("/"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "/oauth2/authorization/oidc"));
    }

    @Test
    void contentSecurityPolicyForbidsInlineScriptsAndForeignImages() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString("script-src 'self';"),
                                org.hamcrest.Matchers.containsString("img-src 'self';"))));
    }
}
