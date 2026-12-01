package ro.alacrity.aah.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.filter.ForwardedHeaderFilter;

@Configuration
public class SecurityConfig {

    /**
     * The MCP forwarder, called only by the runner over the internal network. It has no browser
     * login: every request carries a per-run handle that the forwarder checks itself. No session, and
     * no CSRF token, because no cookie is ever involved.
     */
    @Bean
    @Order(1)
    public SecurityFilterChain mcpForwarderChain(HttpSecurity http) throws Exception {
        http
            .securityMatcher("/mcp/**")
            .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .requestCache(cache -> cache.disable())
            .securityContext(context -> context.disable());
        return http.build();
    }

    /**
     * DEVELOPMENT ONLY ({@code dev} profile): {@code /dev/run} starts an agent run without WhatsApp.
     * No browser login; the controller itself only answers requests from localhost.
     */
    @Bean
    @Order(0)
    @Profile("dev")
    public SecurityFilterChain devChain(HttpSecurity http) throws Exception {
        http
            .securityMatcher("/dev/**")
            .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
        return http.build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
            .authorizeHttpRequests(auth -> auth
                // Health is public so Docker and the reverse proxy can probe it. Actuator only exposes
                // "health" (see application.yaml) and shows no details to anonymous callers.
                .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                .anyRequest().authenticated())
            .oauth2Login(Customizer.withDefaults())
            .headers(headers -> headers
                // No inline scripts and images only from this origin: this page starts OAuth flows,
                // so injected scripts or tracking images must not run.
                .contentSecurityPolicy(csp -> csp.policyDirectives(
                    "default-src 'self'; " +
                    "script-src 'self'; " +
                    "style-src 'self' 'unsafe-inline'; " +
                    "img-src 'self'; " +
                    "connect-src 'self'; " +
                    "form-action 'self'; " +
                    "frame-ancestors 'none'; " +
                    "base-uri 'self'"
                ))
            );
        return http.build();
    }

    @Bean
    @ConditionalOnProperty(name = "app.trust-proxy-headers", havingValue = "true")
    public FilterRegistrationBean<ForwardedHeaderFilter> forwardedHeaderFilter() {
        var bean = new FilterRegistrationBean<>(new ForwardedHeaderFilter());
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }
}
