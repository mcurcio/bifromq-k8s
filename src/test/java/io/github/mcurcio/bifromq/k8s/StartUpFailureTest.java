package io.github.mcurcio.bifromq.k8s;

import static io.github.mcurcio.bifromq.k8s.TestContexts.metric;
import static io.github.mcurcio.bifromq.k8s.TestContexts.session;
import static io.github.mcurcio.bifromq.k8s.core.Specs.allow;
import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static io.github.mcurcio.bifromq.k8s.core.Specs.stamp;
import static io.github.mcurcio.bifromq.k8s.core.Specs.withAcl;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.bifromq.plugin.authprovider.type.CheckResult;
import org.apache.bifromq.plugin.authprovider.type.ConnAction;
import org.apache.bifromq.plugin.authprovider.type.MQTT3AuthData;
import org.apache.bifromq.plugin.authprovider.type.MQTT3AuthResult;
import org.apache.bifromq.plugin.authprovider.type.MQTTAction;
import org.apache.bifromq.plugin.authprovider.type.PubAction;
import org.apache.bifromq.plugin.authprovider.type.Reject;
import org.apache.bifromq.plugin.authprovider.type.SubAction;
import org.apache.bifromq.plugin.authprovider.type.UnsubAction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Every start-up error leaves the plugin running and refusing: a plugin that fails to start makes the
 * broker fall back to its development auth provider, which accepts everyone.
 */
class StartUpFailureTest {

  private static final Path NO_FILE = Path.of("/nonexistent/namespace");
  /** The JVM options of a fail-safe broker (README, Fail-safe start). */
  private static final Map<String, String> FAIL_SAFE =
      Map.of("MQTT3Enabled", "false", "MQTT4Enabled", "false", "MQTT5Enabled", "false");

  private MqttLoginContext context = new MqttLoginContext(TestContexts.descriptor());

  @AfterEach
  void tearDown() {
    context.close();
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static HttpResponse<String> get(int port, String path) throws Exception {
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build(),
            HttpResponse.BodyHandlers.ofString());
  }

  /** Refuses even a login that is in the table, with its right password and stamp. */
  private void assertRefusesEverything(MqttLoginContext broken) {
    assertTrue(broken.startUp().failed());
    broken
        .table()
        .replaceAll(
            Map.of("mqtt/a", withAcl(login("a"), allow("#", "publish", "subscribe"))), Instant.EPOCH);
    MqttLoginAuthProvider provider = new MqttLoginAuthProvider(broken);
    MQTT3AuthResult r =
        provider
            .auth(
                MQTT3AuthData.newBuilder()
                    .setUsername("a")
                    .setClientId("a")
                    .setPassword(ByteString.copyFromUtf8("pw-a"))
                    .build())
            .join();
    assertTrue(r.hasReject(), r.toString());
    assertEquals(Reject.Code.Error, r.getReject().getCode());
    assertEquals("broken", r.getReject().getReason());
    List<MQTTAction> actions =
        List.of(
            MQTTAction.newBuilder().setPub(PubAction.newBuilder().setTopic("a")).build(),
            MQTTAction.newBuilder().setSub(SubAction.newBuilder().setTopicFilter("a")).build(),
            MQTTAction.newBuilder().setUnsub(UnsubAction.newBuilder().setTopicFilter("a")).build(),
            MQTTAction.newBuilder().setConn(ConnAction.getDefaultInstance()).build());
    for (MQTTAction action : actions) {
      CheckResult check = provider.checkPermission(session("a", stamp("pw-a")), action).join();
      assertTrue(check.hasDenied(), action + " " + check);
      assertEquals("broken", check.getDenied().getReason());
    }
    MqttLoginClientBalancer balancer = new MqttLoginClientBalancer(broken);
    assertEquals(Optional.empty(), balancer.needRedirect(session("ghost", "x")));
    assertEquals(1.0, metric(broken.metrics(), "mqtt_login_broken"));
    assertEquals(1.0, metric(broken.metrics(), "mqtt_login_auth_refusals_total{reason=\"broken\"}"));
  }

  /** Through the broker's own entry point. The test JVM has no namespace setting and no namespace file. */
  @Test
  void aFailedStartNeverFailsThePlugin() {
    MqttLoginPlugin plugin = new MqttLoginPlugin(TestContexts.descriptor());
    try {
      assertDoesNotThrow(plugin::start);
      assertRefusesEverything(plugin.context());
    } finally {
      plugin.stop();
    }
  }

  @Test
  void aMissingNamespaceIsReportedOnReady() throws Exception {
    int port = freePort();
    context.start(Map.of("MQTTLOGIN_STATUS_PORT", String.valueOf(port)), NO_FILE, FAIL_SAFE::get);
    HttpResponse<String> ready = get(port, "/ready");
    assertEquals(503, ready.statusCode());
    assertTrue(ready.body().startsWith("broken: MQTTLOGIN_NAMESPACE is not set"), ready.body());
    assertTrue(get(port, "/metrics").body().contains("mqtt_login_broken 1.0\n"));
    assertRefusesEverything(context);
  }

  @Test
  void aTakenStatusPortRefusesEverything() throws Exception {
    try (ServerSocket taken = new ServerSocket()) {
      taken.bind(new InetSocketAddress("0.0.0.0", 0));
      context.start(
          Map.of("MQTTLOGIN_STATUS_PORT", String.valueOf(taken.getLocalPort()), "MQTTLOGIN_NAMESPACE", "mqtt"),
          NO_FILE,
          FAIL_SAFE::get);
      String reason = context.startUp().failure().orElseThrow();
      assertTrue(reason.contains("port " + taken.getLocalPort()), reason);
      assertRefusesEverything(context);
    }
  }

  @Test
  void aFailedClientRefusesEverythingAndDoesNotQuoteItsError() throws Exception {
    // An Error, not an Exception: a class the client needs may be missing.
    context =
        new MqttLoginContext(TestContexts.descriptor()) {
          @Override
          KubernetesClient client() {
            throw new NoClassDefFoundError("token-abc");
          }
        };
    int port = freePort();
    context.start(
        Map.of("MQTTLOGIN_STATUS_PORT", String.valueOf(port), "MQTTLOGIN_NAMESPACE", "mqtt"),
        NO_FILE,
        FAIL_SAFE::get);
    String body = get(port, "/ready").body();
    assertTrue(body.startsWith("broken: the Kubernetes client could not start"), body);
    assertFalse(body.contains("token-abc"), body);
    assertRefusesEverything(context);
  }

  /**
   * A broker started without one of the protocol switches off admits everyone whenever the login check
   * does not load; the plugin cannot close that, so it refuses its own logins and says why on /ready.
   */
  @Test
  void aProtocolSwitchLeftOnRefusesEverythingAndIsReportedOnReady() throws Exception {
    int port = freePort();
    Map<String, String> properties = new HashMap<>(FAIL_SAFE);
    properties.remove("MQTT5Enabled");
    context.start(
        Map.of("MQTTLOGIN_STATUS_PORT", String.valueOf(port), "MQTTLOGIN_NAMESPACE", "mqtt"),
        NO_FILE,
        properties::get);
    HttpResponse<String> ready = get(port, "/ready");
    assertEquals(503, ready.statusCode());
    assertTrue(
        ready.body().startsWith("broken: the broker's own MQTT protocol switches must be off: add -DMQTT5Enabled=false"),
        ready.body());
    assertTrue(get(port, "/metrics").body().contains("mqtt_login_broken 1.0\n"));
    assertRefusesEverything(context);
    // The first reason is kept: the login check built in assertRefusesEverything found no setting
    // provider either.
    assertTrue(context.startUp().failure().orElseThrow().contains("-DMQTT5Enabled=false"));
  }

  /** Its protocols would stay off whatever the login check says: an outage /ready must show. */
  @Test
  void aLoginCheckBuiltWithoutTheSettingProviderRefusesEverything() {
    context.settings(TestContexts.SETTINGS);
    new MqttLoginAuthProvider(context);
    String reason = context.startUp().failure().orElseThrow();
    assertTrue(reason.startsWith("the broker did not build MqttLoginSettingProvider"), reason);
    assertRefusesEverything(context);
  }

  /** The broker's order: the setting provider, then the login check. Nothing fails. */
  @Test
  void theSettingProviderThenTheLoginCheckStartClean() {
    context.settings(TestContexts.SETTINGS);
    new MqttLoginSettingProvider(context);
    new MqttLoginAuthProvider(context);
    assertEquals(Optional.empty(), context.startUp().failure());
  }

  @Test
  void aFailureWithoutAMessageStillRefuses() {
    context.startUp().fail(null);
    assertRefusesEverything(context);
  }
}
