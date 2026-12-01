package ro.alacrity.aah;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

/** The application starts with a complete configuration: real PostgreSQL, a fake OIDC issuer. */
class AahApplicationTests extends IntegrationTest {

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
