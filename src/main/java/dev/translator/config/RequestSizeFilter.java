package dev.translator.config;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.Semaphore;

/** Admits bounded bodies without holding a servlet worker while the client uploads. */
public class RequestSizeFilter extends OncePerRequestFilter {
    static final String BODY = RequestSizeFilter.class.getName() + ".body";
    private final int limit;
    private final long timeoutMillis;
    // Separate pools: long translations must not starve sign-in and account requests.
    private final Semaphore translationUploads;
    private final Semaphore accountUploads;

    public RequestSizeFilter(TranslatorProperties properties) {
        limit = properties.limits().maxRequestBytes();
        timeoutMillis = properties.limits().bodyTimeout().toMillis();
        translationUploads = new Semaphore(properties.limits().concurrentBodies());
        accountUploads = new Semaphore(properties.limits().concurrentAuthBodies());
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getAttribute(BODY) instanceof byte[] body) {
            chain.doFilter(new BufferedBodyRequest(request, body), response);
            return;
        }
        if (!requiresBodyLimit(request)) {
            chain.doFilter(request, response);
            return;
        }
        Semaphore uploads = uploadsFor(request);
        if (!admit(request, response, uploads)) {
            return;
        }
        AsyncContext async = startAsync(request, response, uploads);
        async.setTimeout(timeoutMillis);
        new RequestBodyUpload(request, response, async, limit, uploads).start();
    }

    private boolean requiresBodyLimit(HttpServletRequest request) {
        String path = request.getServletPath();
        return "POST".equals(request.getMethod())
                && ("/v1/translations".equals(path)
                        || path.startsWith("/v1/auth/")
                        || path.startsWith("/v1/admin/"));
    }

    private Semaphore uploadsFor(HttpServletRequest request) {
        return "/v1/translations".equals(request.getServletPath()) ? translationUploads : accountUploads;
    }

    private boolean admit(
            HttpServletRequest request, HttpServletResponse response, Semaphore uploads)
            throws IOException {
        if (request.getContentLengthLong() > limit) {
            reject(
                    request,
                    response,
                    413,
                    "REQUEST_TOO_LARGE",
                    "Request body exceeds the configured limit.");
            return false;
        }
        if (!uploads.tryAcquire()) {
            reject(
                    request,
                    response,
                    503,
                    "UPLOAD_CAPACITY",
                    "Too many request bodies are being received.");
            return false;
        }
        return true;
    }

    private AsyncContext startAsync(
            HttpServletRequest request, HttpServletResponse response, Semaphore uploads) {
        try {
            return request.startAsync(request, response);
        } catch (RuntimeException exception) {
            uploads.release();
            throw exception;
        }
    }

    static void reject(
            HttpServletRequest request,
            HttpServletResponse response,
            int status,
            String code,
            String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setHeader("Connection", "close");
        // Codes, messages, and generated request IDs contain no characters needing escapes.
        String requestId = RequestIdFilter.current(request);
        String id = requestId == null ? "" : ",\"requestId\":\"" + requestId + "\"";
        response.getWriter()
                .write("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"" + id + "}");
    }
}
