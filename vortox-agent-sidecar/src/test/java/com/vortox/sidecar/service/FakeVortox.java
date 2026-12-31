package com.vortox.sidecar.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.vortox.agent.gateway.VortoxGateway;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** A Vortox that answers every call with {@link #status} and {@link #body}, and keeps what it accepted. */
class FakeVortox implements AutoCloseable {

    record Call(String method, String path, String tenant, Map<String, Object> body) {}

    volatile int status = 200;
    volatile String body = "{}";
    final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    final List<Call> accepted = new CopyOnWriteArrayList<>();
    private final HttpServer server;

    FakeVortox() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] in = ex.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            int answer = status;
            if (answer == 0) { ex.close(); return; }   // no answer at all
            if (answer < 300 && in.length > 0) {
                accepted.add(new Call(ex.getRequestMethod(), ex.getRequestURI().getPath(),
                        ex.getRequestHeaders().getFirst("X-Vortox-Tenant-Code"),
                        new ObjectMapper().readValue(in, Map.class)));
            }
            byte[] out = body.getBytes();
            ex.sendResponseHeaders(answer, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    VortoxGateway gateway() {
        return new VortoxGateway("http://127.0.0.1:" + server.getAddress().getPort(), "vsk_x", "i1");
    }

    @Override public void close() { server.stop(0); }
}
