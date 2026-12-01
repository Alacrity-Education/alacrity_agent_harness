package ro.alacrity.aah.forwarder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import com.sun.net.httpserver.HttpServer;

/** An MCP server stand-in: records every request it receives and answers with a scripted reply. */
final class FakeMcpServer implements AutoCloseable {

    /** A received request. Header names are lower-case. */
    record Received(String method, Map<String, String> headers, String body) {
        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    record Reply(int status, Map<String, String> headers, String body) {
        static Reply json(String body) {
            return new Reply(200, Map.of("Content-Type", "application/json"), body);
        }

        static Reply events(String body) {
            return new Reply(200, Map.of("Content-Type", "text/event-stream"), body);
        }

        static Reply status(int status) {
            return new Reply(status, Map.of(), "");
        }

        Reply withHeader(String name, String value) {
            Map<String, String> all = new HashMap<>(headers);
            all.put(name, value);
            return new Reply(status, all, body);
        }
    }

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private volatile Function<Received, Reply> responder = request -> Reply.json("{}");

    private FakeMcpServer(HttpServer server) {
        this.server = server;
    }

    static FakeMcpServer start() {
        try {
            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeMcpServer fake = new FakeMcpServer(http);
            http.createContext("/mcp", exchange -> {
                Map<String, String> headers = new HashMap<>();
                exchange.getRequestHeaders().forEach((name, values) ->
                        headers.put(name.toLowerCase(Locale.ROOT), values.getFirst()));
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Received request = new Received(exchange.getRequestMethod(), headers, body);
                fake.received.add(request);

                Reply reply = fake.responder.apply(request);
                reply.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
                byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) {
                    exchange.getResponseBody().write(bytes);
                }
                exchange.close();
            });
            http.start();
            return fake;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    void respond(Function<Received, Reply> responder) {
        this.responder = responder;
    }

    List<Received> received() {
        return received;
    }

    void reset() {
        received.clear();
        responder = request -> Reply.json("{}");
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
