package com.portfolio.ratelimiter.playground;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A real playground on a random port, driven over raw sockets so that tests control every header. */
final class PlaygroundInstance implements AutoCloseable {

    record Reply(int status, String head, String body) {
        JsonNode json() {
            return JsonMapper.shared().readTree(body);
        }

        String header(String name) {
            return head.lines().filter(l -> l.toLowerCase().startsWith(name.toLowerCase() + ":"))
                    .map(l -> l.substring(name.length() + 1).trim()).findFirst().orElse(null);
        }
    }

    /** The service's Redis library is on the test classpath only; the packaged playground has no such check. */
    static final String NO_REDIS_HEALTH = "--management.health.redis.enabled=false";

    /** So is RateGuard's starter, which would otherwise ask for paths to protect in the playground itself. */
    static final String NO_RATEGUARD = "--rateguard.enabled=false";

    final int port;
    private final ConfigurableApplicationContext context;

    PlaygroundInstance(URI target, List<String> keys, String... extraProperties) {
        BackendClient.disableAutomaticRetries();
        // A map, so that an extra property replaces a default; repeated arguments would be merged.
        Map<String, String> properties = new LinkedHashMap<>(Map.of("server.port", "0",
                "playground.target-base-url", target.toString(), "playground.api-keys", String.join(",", keys)));
        for (String property : extraProperties) {
            String[] nameAndValue = property.split("=", 2);
            properties.put(nameAndValue[0], nameAndValue[1]);
        }
        List<String> args = new ArrayList<>(List.of(NO_REDIS_HEALTH, NO_RATEGUARD));
        properties.forEach((name, value) -> args.add("--" + name + "=" + value));
        context = new SpringApplicationBuilder(PlaygroundApplication.class).run(args.toArray(String[]::new));
        port = Integer.parseInt(context.getEnvironment().getProperty("local.server.port"));
    }

    Reply get(String path) throws IOException {
        return send("GET " + path, "", "Host: localhost:" + port);
    }

    /** What the page itself sends. */
    Reply post(String path, String json) throws IOException {
        return send("POST " + path, json, "Host: localhost:" + port, "Origin: http://localhost:" + port,
                "Sec-Fetch-Site: same-origin", "X-Playground-Request: 1", "Content-Type: application/json");
    }

    Reply run(String client, int count, int concurrency) throws IOException {
        return post("/playground/api/runs", "{\"client\":\"%s\",\"count\":%d,\"concurrency\":%d}"
                .formatted(client, count, concurrency));
    }

    Reply send(String methodAndPath, String body, String... headers) throws IOException {
        return send(port, methodAndPath, body, headers);
    }

    static Reply send(int port, String methodAndPath, String body, String... headers) throws IOException {
        // HTTP/1.0 keeps the reply unchunked and closes the connection at its end.
        String request = methodAndPath + " HTTP/1.0\r\n" + String.join("\r\n", headers)
                + (body.isEmpty() ? "" : "\r\nContent-Length: " + body.getBytes(StandardCharsets.UTF_8).length)
                + "\r\n\r\n" + body;
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(30_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            String reply = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int split = reply.indexOf("\r\n\r\n");
            return new Reply(Integer.parseInt(reply.split(" ")[1]), reply.substring(0, split), reply.substring(split + 4));
        }
    }

    @Override
    public void close() {
        context.close();
    }
}
