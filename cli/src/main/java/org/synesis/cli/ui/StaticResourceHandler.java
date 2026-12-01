package org.synesis.cli.ui;

import static java.util.Map.entry;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Serves the install-bundled web UI without exposing arbitrary classpath or filesystem resources.
 *
 * <p>A request is answered in one of three ways:
 * <ul>
 *     <li>a bundled file, when the path names a file whose extension has a known content type;</li>
 *     <li>the single-page application entry point, for any other path, because it is a client-side route;</li>
 *     <li>404, for reserved backend routes, unsafe paths and missing files.</li>
 * </ul>
 * Only extensions in {@link #CONTENT_TYPES} are ever read from the classpath, so the type table doubles as an
 * allowlist of what this handler can expose.
 */
public final class StaticResourceHandler implements HttpHandler {

    // region Constants

    /**
     * The classpath directory that contains the bundled web UI.
     */
    private static final String RESOURCE_ROOT = "web-ui/";

    /**
     * The single-page application entry point, relative to {@link #RESOURCE_ROOT}.
     */
    private static final String INDEX = "index.html";

    /**
     * The directory of fingerprinted build output. A file there gets a new name whenever its content changes, so it
     * is the only content that may be cached as immutable.
     */
    private static final String ASSETS_PREFIX = "assets/";

    /**
     * Route prefixes that belong to other handlers. A request for one of them reaching this handler is a miss, and
     * must not fall back to the UI entry point, or API clients would receive HTML with a 200 status.
     */
    private static final List<String> RESERVED_ROUTES = List.of("/api", "/command", "/events", "/codex-lifecycle");

    /**
     * Cache policy for fingerprinted assets.
     */
    private static final String CACHE_IMMUTABLE = "public, max-age=31536000, immutable";

    /**
     * Cache policy for files whose name stays the same across releases, so the browser has to revalidate them.
     */
    private static final String CACHE_REVALIDATE = "no-cache";

    /**
     * Cache policy for error responses, which must never be reused.
     */
    private static final String CACHE_NONE = "no-store";

    /**
     * The response length that tells the exchange no body follows. A length of 0 would select chunked encoding.
     */
    private static final long NO_BODY = -1;

    /**
     * The content type of error responses.
     */
    private static final String TEXT_PLAIN = "text/plain; charset=utf-8";

    /**
     * The methods this handler accepts, as advertised in the Allow header of a 405 response.
     */
    private static final String ALLOWED_METHODS = "GET, HEAD";

    /**
     * Content types by lower-case file extension. An extension missing from this table is never served.
     */
    private static final Map<String, String> CONTENT_TYPES = Map.ofEntries(entry("html", "text/html; charset=utf-8"),
            entry("css", "text/css; charset=utf-8"),
            entry("js", "text/javascript; charset=utf-8"),
            entry("mjs", "text/javascript; charset=utf-8"),
            entry("json", "application/json; charset=utf-8"),
            entry("map", "application/json; charset=utf-8"),
            entry("webmanifest", "application/manifest+json; charset=utf-8"),
            entry("txt", "text/plain; charset=utf-8"),
            entry("svg", "image/svg+xml"),
            entry("png", "image/png"),
            entry("jpg", "image/jpeg"),
            entry("jpeg", "image/jpeg"),
            entry("webp", "image/webp"),
            entry("ico", "image/x-icon"),
            entry("woff", "font/woff"),
            entry("woff2", "font/woff2"));

    /**
     * Headers sent with every response, including errors, because an error page is rendered by the browser too.
     */
    private static final Map<String, String> SECURITY_HEADERS = Map.of("Content-Security-Policy",
            String.join("; ",
                    "default-src 'self'",
                    "script-src 'self'",
                    "style-src 'self'",
                    "img-src 'self' data:",
                    "font-src 'self'",
                    "connect-src 'self'",
                    "object-src 'none'",
                    "base-uri 'none'",
                    "frame-ancestors 'none'",
                    "form-action 'self'"),
            "X-Content-Type-Options",
            "nosniff",
            "X-Frame-Options",
            "DENY",
            "Referrer-Policy",
            "no-referrer");

    /**
     * Creates a handler backed by the packaged {@code web-ui} resource root.
     */
    public StaticResourceHandler() {
    }

    /**
     * Serves one static UI resource, or the single-page application entry point for a UI route.
     *
     * @param exchange current HTTP exchange
     * @throws IOException when the resource cannot be read or the response cannot be written
     */
    @Override
    public void handle(HttpExchange exchange) throws IOException {
        // Close on every path, including exceptions, so a failed request does not hold on to its connection
        try (exchange) {
            respond(exchange);
        }
    }

    private static void respond(HttpExchange exchange) throws IOException {
        // Methods are case-sensitive (RFC 9110), so "get" is not GET
        var method = exchange.getRequestMethod();
        var headOnly = "HEAD".equals(method);
        if (!headOnly && !"GET".equals(method)) {
            exchange.getResponseHeaders().set("Allow", ALLOWED_METHODS);
            sendError(exchange, 405);
            return;
        }

        var resource = resolveResource(exchange.getRequestURI().getPath());
        if (resource.isEmpty()) {
            sendError(exchange, 404);
            return;
        }

        var name = resource.get();
        var body = readResource(name);
        if (body.isEmpty()) {
            sendError(exchange, 404);
            return;
        }

        sendResource(exchange, body.get(), contentType(name), cacheControl(name), headOnly);
    }

    /**
     * Map a request path to a resource name relative to {@link #RESOURCE_ROOT}.
     *
     * @param path the decoded request path
     * @return the resource to serve, or empty when the request must be answered with 404
     */
    private static Optional<String> resolveResource(String path) {
        if (path == null || !path.startsWith("/") || isReserved(path)) {
            return Optional.empty();
        }

        var relative = path.substring(1);
        if (relative.isEmpty()) {
            return Optional.of(INDEX);
        }

        if (!isSafeRelativePath(relative)) {
            return Optional.empty();
        }

        // A path ending in a known extension names a file. Anything else, including "/settings/" and
        // "/users/jane.doe", is a client-side route. Inside the assets directory there are no routes, so
        // "/assets/" or "/assets/app" is a miss rather than the entry point.
        var namesFile = extension(relative).filter(CONTENT_TYPES::containsKey).isPresent();
        if (relative.startsWith(ASSETS_PREFIX)) {
            return namesFile ? Optional.of(relative) : Optional.empty();
        }

        return Optional.of(namesFile ? relative : INDEX);
    }

    private static boolean isReserved(String path) {
        return RESERVED_ROUTES.stream().anyMatch(route -> path.equals(route) || path.startsWith(route + "/"));
    }

    /**
     * Check every segment of a relative path, rather than searching the whole string for "..", so that a traversal
     * is rejected wherever it appears while a name such as "app..min.js" is still allowed.
     */
    private static boolean isSafeRelativePath(String relative) {
        // The limit of -1 keeps a trailing empty segment, so "a//b" can be told apart from "a/"
        var segments = relative.split("/", -1);
        for (var i = 0; i < segments.length; i++) {
            var segment = segments[i];
            var isLast = i == segments.length - 1;

            // Only a trailing slash may leave a segment empty. "//" inside the path is not a resource name.
            if (segment.isEmpty() && !isLast) {
                return false;
            }

            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }

            // The path is already percent-decoded, so "%5C" and "%00" arrive here as real characters
            if (segment.chars().anyMatch(c -> c == '\\' || Character.isISOControl(c))) {
                return false;
            }
        }

        return true;
    }

    /**
     * Get the lower-case extension of the last path segment.
     *
     * @return the extension, or empty for a name without one, a trailing slash or a dot file such as ".env"
     */
    private static Optional<String> extension(String relative) {
        var fileName = relative.substring(relative.lastIndexOf('/') + 1);
        var dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) {
            return Optional.empty();
        }

        return Optional.of(fileName.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static Optional<byte[]> readResource(String name) throws IOException {
        var loader = StaticResourceHandler.class.getClassLoader();
        try (InputStream input = loader.getResourceAsStream(RESOURCE_ROOT + name)) {
            return input == null ? Optional.empty() : Optional.of(input.readAllBytes());
        }
    }

    private static String contentType(String name) {
        // The resolver only accepts names with a known extension, so INDEX is the only other case
        return extension(name).map(CONTENT_TYPES::get).orElseThrow(() -> new IllegalStateException("Resolved resource has no known content type: " + name));
    }

    private static String cacheControl(String name) {
        return name.startsWith(ASSETS_PREFIX) ? CACHE_IMMUTABLE : CACHE_REVALIDATE;
    }

    private static void sendResource(HttpExchange exchange, byte[] body, String contentType, String cacheControl, boolean headOnly) throws IOException {
        var headers = exchange.getResponseHeaders();
        applyCommonHeaders(headers, contentType, cacheControl);

        // A HEAD response carries the length of the body it leaves out, so the length is set as a header and the
        // exchange is told that no body follows
        if (headOnly || body.length == 0) {
            headers.set("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(200, NO_BODY);
            return;
        }

        exchange.sendResponseHeaders(200, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private static void sendError(HttpExchange exchange, int status) throws IOException {
        applyCommonHeaders(exchange.getResponseHeaders(), TEXT_PLAIN, CACHE_NONE);
        exchange.sendResponseHeaders(status, NO_BODY);
    }

    private static void applyCommonHeaders(Headers headers, String contentType, String cacheControl) {
        headers.set("Content-Type", contentType);
        headers.set("Cache-Control", cacheControl);
        SECURITY_HEADERS.forEach(headers::set);
    }
}