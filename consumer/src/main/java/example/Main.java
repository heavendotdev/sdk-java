package example;

import com.sun.net.httpserver.HttpServer;
import dev.heaven.sdk.Heaven;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

public final class Main {
    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/sandboxes", exchange -> {
            try (exchange) {
                byte[] response = "{\"sandboxes\":[],\"next_cursor\":null}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            Heaven client = Heaven.builder().apiKey("test-only")
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
            if (!client.sandboxes().list().isEmpty()) throw new AssertionError("unexpected sandbox");
        } finally {
            server.stop(0);
        }
    }
}
