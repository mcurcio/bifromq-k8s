package io.github.mcurcio.bifromq.k8s.kube;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import io.github.mcurcio.bifromq.k8s.core.StartUp;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The plugin's read-only status port: {@code /ready} (200 once the first full read is done, and
 * still 200 while the table is stale; 503 before, and 503 with the reason when the plugin could not
 * start) and {@code /metrics} (Prometheus text format).
 * Nothing else is served.
 */
public final class StatusServer implements AutoCloseable {

  public static final String READY_PATH = "/ready";
  public static final String METRICS_PATH = "/metrics";

  private static final int OK = 200;
  private static final int NOT_FOUND = 404;
  private static final int METHOD_NOT_ALLOWED = 405;
  private static final int UNAVAILABLE = 503;

  private final HttpServer server;
  private final ExecutorService executor;

  /**
   * Binds 0.0.0.0:{@code port} ({@code MQTTLOGIN_STATUS_PORT}; 0 picks a free port, for tests) and
   * starts serving on threads made here.
   */
  public StatusServer(LoginTable table, StartUp startUp, PluginMetrics metrics, int port) throws IOException {
    server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
    executor = Executors.newFixedThreadPool(2, new PluginThreads("mqtt-login-status"));
    server.setExecutor(executor);
    server.createContext(
        READY_PATH,
        exchange -> {
          boolean ready = !startUp.failed() && table.firstReadDone();
          String body =
              ready ? "ready" : startUp.failure().map(reason -> "broken: " + reason).orElse("first read not done");
          respond(
              exchange,
              ready ? OK : UNAVAILABLE,
              "text/plain; charset=utf-8",
              (body + "\n").getBytes(StandardCharsets.UTF_8));
        });
    server.createContext(
        METRICS_PATH,
        exchange -> {
          ByteArrayOutputStream body = new ByteArrayOutputStream();
          metrics.writeTo(body);
          respond(exchange, OK, metrics.contentType(), body.toByteArray());
        });
    server.createContext(
        "/",
        exchange ->
            respond(exchange, NOT_FOUND, "text/plain; charset=utf-8", "not found\n".getBytes(StandardCharsets.UTF_8)));
    server.start();
  }

  /** The bound port (differs from the one asked for only when that was 0). */
  int port() {
    return server.getAddress().getPort();
  }

  @Override
  public void close() {
    server.stop(0);
    executor.shutdownNow();
  }

  private static void respond(HttpExchange exchange, int status, String contentType, byte[] body)
      throws IOException {
    try (exchange) {
      String method = exchange.getRequestMethod();
      boolean head = "HEAD".equals(method);
      if (!head && !"GET".equals(method)) {
        exchange.sendResponseHeaders(METHOD_NOT_ALLOWED, -1);
        return;
      }
      String path = exchange.getRequestURI().getPath();
      if (status != NOT_FOUND && !path.equals(exchange.getHttpContext().getPath())) {
        status = NOT_FOUND;
        contentType = "text/plain; charset=utf-8";
        body = "not found\n".getBytes(StandardCharsets.UTF_8);
      }
      exchange.getResponseHeaders().set("Content-Type", contentType);
      exchange.sendResponseHeaders(status, head ? -1 : body.length);
      if (!head) {
        try (OutputStream out = exchange.getResponseBody()) {
          out.write(body);
        }
      }
    }
  }
}
