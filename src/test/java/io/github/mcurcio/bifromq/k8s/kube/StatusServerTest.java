package io.github.mcurcio.bifromq.k8s.kube;

import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import io.github.mcurcio.bifromq.k8s.core.MutableClock;
import io.github.mcurcio.bifromq.k8s.core.StartUp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class StatusServerTest {

  private static final Instant T0 = Instant.parse("2026-12-03T12:00:00Z");

  private final StartUp startUp = new StartUp();
  private LoginTable table;
  private StatusServer server;
  private final HttpClient http = HttpClient.newHttpClient();

  @BeforeEach
  void setUp() throws Exception {
    table = new LoginTable(new MutableClock(T0));
    server = new StatusServer(table, startUp, new PluginMetrics(table, startUp), 0);
  }

  @AfterEach
  void tearDown() {
    server.close();
  }

  private HttpResponse<String> get(String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void notReadyBeforeTheFirstRead() throws Exception {
    assertEquals(503, get("/ready").statusCode());
  }

  @Test
  void readyAfterTheFirstReadAndWhileStale() throws Exception {
    table.replaceAll(Map.of("mqtt/a", login("a")), T0);
    assertEquals(200, get("/ready").statusCode());
    table.markStale();
    assertEquals(200, get("/ready").statusCode());
  }

  @Test
  void aFailedStartIsNeverReadyAndSaysWhy() throws Exception {
    table.replaceAll(Map.of("mqtt/a", login("a")), T0);
    startUp.fail("no namespace");
    HttpResponse<String> r = get("/ready");
    assertEquals(503, r.statusCode());
    assertEquals("broken: no namespace\n", r.body());
    assertTrue(get("/metrics").body().contains("mqtt_login_broken 1.0\n"));
  }

  @Test
  void metricsInPrometheusTextFormat() throws Exception {
    table.replaceAll(Map.of("mqtt/a", login("a")), T0);
    table.markStale();
    HttpResponse<String> r = get("/metrics");
    assertEquals(200, r.statusCode());
    assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"), r.headers().toString());
    String body = r.body();
    for (String line :
        new String[] {
          "mqtt_login_broken 0.0",
          "mqtt_login_first_read_done 1.0",
          "mqtt_login_table_confirmed 0.0",
          "mqtt_login_logins 1.0",
          "mqtt_login_invalid_objects 0.0",
          "mqtt_login_conflicting_objects 0.0",
          "mqtt_login_disconnect_check_errors_total 0.0",
          "mqtt_login_full_reads_total{result=\"failure\"} 0.0",
          "mqtt_login_auth_refusals_total{reason=\"not_ready\"} 0.0",
          "mqtt_login_permission_refusals_total{action=\"publish\",reason=\"not_granted\"} 0.0",
          "mqtt_login_permission_refusals_total{action=\"subscribe\",reason=\"not_granted\"} 0.0",
          "mqtt_login_permission_refusals_total{action=\"connect\",reason=\"error\"} 0.0",
          "mqtt_login_disconnects_total{reason=\"rotated\"} 0.0",
        }) {
      assertTrue(body.contains(line + "\n"), "missing '" + line + "' in:\n" + body);
    }
    assertTrue(body.contains("mqtt_login_table_age_seconds "), body);
  }

  @Test
  void nothingElseIsServed() throws Exception {
    assertEquals(404, get("/").statusCode());
    assertEquals(404, get("/readyx").statusCode());
    assertEquals(404, get("/ready/x").statusCode());
    HttpResponse<String> post =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/ready"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(405, post.statusCode());
  }
}
