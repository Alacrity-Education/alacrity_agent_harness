package ro.alacrity.aah;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import com.sun.net.httpserver.HttpServer;

/**
 * A minimal OpenID provider that only answers the discovery request Spring makes at startup when
 * {@code issuer-uri} is set. Enough to start the application context in tests; no login is performed.
 */
final class FakeOidcIssuer implements AutoCloseable {

    private static final String ISSUER_PATH = "/application/o/aah/";

    private final HttpServer server;

    private FakeOidcIssuer(HttpServer server) {
        this.server = server;
    }

    static FakeOidcIssuer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeOidcIssuer issuer = new FakeOidcIssuer(server);
            server.createContext("/", exchange -> {
                boolean discovery = exchange.getRequestURI().getPath().endsWith("/.well-known/openid-configuration");
                byte[] body = discovery ? issuer.discoveryDocument().getBytes(StandardCharsets.UTF_8) : new byte[0];
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(discovery ? 200 : 404, discovery ? body.length : -1);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return issuer;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String issuerUri() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + ISSUER_PATH;
    }

    private String discoveryDocument() {
        String base = issuerUri();
        return """
                {
                  "issuer": "%1$s",
                  "authorization_endpoint": "%1$sauthorize/",
                  "token_endpoint": "%1$stoken/",
                  "userinfo_endpoint": "%1$suserinfo/",
                  "jwks_uri": "%1$sjwks/",
                  "response_types_supported": ["code"],
                  "subject_types_supported": ["public"],
                  "id_token_signing_alg_values_supported": ["RS256"],
                  "scopes_supported": ["openid", "profile", "email"]
                }
                """.formatted(base);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
