package com.kitdesk.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Gives every request a correlation ID: reuses the caller's {@code X-Correlation-Id} if it is a
 * valid UUID, otherwise makes a new one. The ID goes into every log line for the request (via the
 * logging MDC), into the response header, and into every error body.
 *
 * <p>It also writes one log line per request when it's done: method, path, status and duration,
 * as fields of the JSON log line as well as in the message. That line is what ties a client's
 * correlation id to what the service did with the request. The query string isn't logged, and
 * health-check requests are logged at DEBUG only.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(CorrelationIdFilter.class);

    public static final String HEADER = "X-Correlation-Id";
    public static final String MDC_KEY = "correlationId";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String id = validUuidOrNull(request.getHeader(HEADER));
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        MDC.put(MDC_KEY, id);
        response.setHeader(HEADER, id);
        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            long millis = (System.nanoTime() - start) / 1_000_000;
            // Health checks are polled every few seconds by whatever runs the app: DEBUG, so
            // they don't bury the requests that matter.
            boolean probe = request.getRequestURI().startsWith("/health/");
            (probe ? log.atDebug() : log.atInfo())
                    .addKeyValue("http.method", request.getMethod())
                    .addKeyValue("url.path", request.getRequestURI())
                    .addKeyValue("http.status", response.getStatus())
                    .addKeyValue("durationMs", millis)
                    .log("{} {} -> {} in {} ms", request.getMethod(), request.getRequestURI(),
                            response.getStatus(), millis);
            MDC.remove(MDC_KEY);
        }
    }

    /** Only accept a UUID from the caller, so a client can't inject arbitrary text into our logs. */
    private static String validUuidOrNull(String value) {
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static String current() {
        String id = MDC.get(MDC_KEY);
        return id != null ? id : UUID.randomUUID().toString();
    }
}
