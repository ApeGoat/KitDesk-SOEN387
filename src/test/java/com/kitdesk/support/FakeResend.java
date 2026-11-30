package com.kitdesk.support;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in for Resend's {@code POST /emails}, on a local port. Tests script its next answers
 * ({@link #answer}, {@link #hang}) and read back what it received. With nothing scripted it
 * accepts the email, like Resend does.
 */
public final class FakeResend implements AutoCloseable {

    /** One request it received. */
    public record Received(String idempotencyKey, String authorization, String body) {
    }

    private record Scripted(int status, String body, long delayMillis) {
    }

    private final HttpServer server;
    private final ConcurrentLinkedQueue<Scripted> script = new ConcurrentLinkedQueue<>();
    private final List<Received> received = new ArrayList<>();
    private final AtomicInteger ids = new AtomicInteger();
    private volatile long defaultDelayMillis;

    public FakeResend() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/emails", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            synchronized (received) {
                received.add(new Received(exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                        exchange.getRequestHeaders().getFirst("Authorization"), body));
            }
            Scripted next = script.poll();
            if (next == null) {
                next = new Scripted(200, "{\"id\":\"re_" + ids.incrementAndGet() + "\"}", defaultDelayMillis);
            }
            sleep(next.delayMillis());
            byte[] out = next.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            try {
                exchange.sendResponseHeaders(next.status(), out.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(out);
                }
            } catch (IOException clientGaveUp) {
                // the sender timed out and closed the connection
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** The next request gets this status and a Resend-style error body. */
    public FakeResend answer(int status, String message) {
        script.add(new Scripted(status, "{\"statusCode\":" + status + ",\"message\":\"" + message + "\"}", 0));
        return this;
    }

    /** The next request gets this status and a Resend error body with this error name. */
    public FakeResend answerNamed(int status, String name, String message) {
        script.add(new Scripted(status, "{\"statusCode\":" + status + ",\"name\":\"" + name
                + "\",\"message\":\"" + message + "\"}", 0));
        return this;
    }

    /** The next request gets no answer for this long (then a success). */
    public FakeResend hang(long millis) {
        script.add(new Scripted(200, "{\"id\":\"re_late\"}", millis));
        return this;
    }

    /** Every unscripted answer waits this long first. */
    public void slowDownBy(long millis) {
        defaultDelayMillis = millis;
    }

    public List<Received> received() {
        synchronized (received) {
            return List.copyOf(received);
        }
    }

    public void reset() {
        script.clear();
        defaultDelayMillis = 0;
        synchronized (received) {
            received.clear();
        }
    }

    public Map<String, Long> countByKey() {
        Map<String, Long> counts = new java.util.HashMap<>();
        for (Received r : received()) {
            counts.merge(r.idempotencyKey(), 1L, Long::sum);
        }
        return counts;
    }

    private static void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
