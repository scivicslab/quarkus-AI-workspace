package com.scivicslab.aiworkspace.rest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * The portal's way out to HTTP: the one place that holds its clients and makes a blocking call.
 *
 * <p>It is the body of the actor {@code http-gateway}. A caller sends a call with {@code askNow}
 * ({@code gateway.askNow(g -> g.proxy(request)).get()}): the call runs on a new virtual thread, which blocks on the
 * network without holding a real thread, and the caller waits on the future it gets back, on a virtual thread of its
 * own. The managed pool is not used: it is for computation, not for waiting on I/O. The clients are thread-safe and the
 * object holds nothing else, so calls need no queue.</p>
 */
public final class HttpGateway {

    /** A tool that does not answer within this is shown as blank rather than as a delay. */
    static final Duration PROBE_TIMEOUT = Duration.ofSeconds(1);

    // Made when the gateway is made, at run time and not in a static initializer: the native image refuses an
    // HttpClient frozen into its heap (HttpClientFacade). HTTP/1.1 only: an h2c upgrade makes Quarkus tools answer
    // with ":status" pseudo-headers, which the proxy's response copy cannot set, so the proxied request hangs.
    private final HttpClient proxyClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private final HttpClient probeClient = HttpClient.newBuilder()
            .connectTimeout(PROBE_TIMEOUT)
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    /** Forwards a request to a tool; the body is kept as bytes. */
    public HttpResponse<byte[]> proxy(HttpRequest request) {
        try {
            return proxyClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while forwarding " + request.uri(), e);
        }
    }

    /** Asks a tool a short question. */
    public HttpResponse<String> probe(HttpRequest request) {
        try {
            return probeClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while asking " + request.uri(), e);
        }
    }
}
