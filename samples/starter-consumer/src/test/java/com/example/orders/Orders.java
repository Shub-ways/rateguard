package com.example.orders;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The application on a real port, started with extra command-line settings.
 *
 * @param exchanges what was asked and answered so far, for failure messages: path without its query, status, time
 *                  and, for answers other than 2xx, the start of the body. Never headers, which carry API keys.
 */
record Orders(ConfigurableApplicationContext context, List<String> exchanges) implements AutoCloseable {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final int BODY_EXCERPT = 300;

    static Orders start(String... settings) {
        return start(List.of(), settings);
    }

    /** With further configuration classes. */
    static Orders start(List<Class<?>> more, String... settings) {
        List<Class<?>> sources = new ArrayList<>(more);
        sources.add(OrdersApplication.class);
        List<String> args = new ArrayList<>(List.of("--server.port=0"));
        args.addAll(List.of(settings));
        return new Orders(new SpringApplicationBuilder(sources.toArray(Class<?>[]::new)).run(args.toArray(String[]::new)),
                Collections.synchronizedList(new ArrayList<>()));
    }

    HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + context.getEnvironment().getProperty("local.server.port") + path));
        if (headers.length > 0) {
            request.headers(headers);
        }
        String shown = path.split("\\?", 2)[0];
        long started = System.nanoTime();
        try {
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            exchanges.add(shown + " " + status + " in " + millisSince(started) + " ms"
                    + (status >= 200 && status < 300 ? "" : ", body " + excerpt(response.body())));
            return response;
        } catch (IOException e) {
            exchanges.add(shown + " " + e.getClass().getSimpleName() + " after " + millisSince(started) + " ms");
            throw e;
        }
    }

    List<Integer> statuses(int requests, String path, String... headers) throws Exception {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            statuses.add(get(path, headers).statusCode());
        }
        return statuses;
    }

    /** The requests so far on one line, e.g. {@code [/api/orders 503 in 2949 ms, body {...}]}. */
    String history() {
        synchronized (exchanges) {
            return "[" + String.join("; ", exchanges) + "]";
        }
    }

    private static long millisSince(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static String excerpt(String body) {
        String flat = body == null ? "" : body.replaceAll("\\s+", " ").strip();
        return flat.length() <= BODY_EXCERPT ? flat : flat.substring(0, BODY_EXCERPT) + "...";
    }

    @Override
    public void close() {
        context.close();
    }
}
