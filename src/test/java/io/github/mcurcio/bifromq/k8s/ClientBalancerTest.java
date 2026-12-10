package io.github.mcurcio.bifromq.k8s;

import static io.github.mcurcio.bifromq.k8s.TestContexts.metric;
import static io.github.mcurcio.bifromq.k8s.TestContexts.session;
import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static io.github.mcurcio.bifromq.k8s.core.Specs.passwordHash;
import static io.github.mcurcio.bifromq.k8s.core.Specs.stamp;
import static io.github.mcurcio.bifromq.k8s.core.Specs.with;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.apache.bifromq.plugin.clientbalancer.Redirection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ClientBalancerTest {

  private static final Instant T0 = Instant.parse("2026-12-03T12:00:00Z");
  private static final String FP = stamp("pw-a");
  private static final Optional<Redirection> CLOSE = Optional.of(new Redirection(false, Optional.empty()));

  private MqttLoginContext context;
  private MqttLoginClientBalancer balancer;

  @BeforeEach
  void setUp() {
    context = TestContexts.context();
    balancer = new MqttLoginClientBalancer(context);
  }

  private void read(String... clientIds) {
    Map<String, Map<String, Object>> objects = new LinkedHashMap<>();
    for (String c : clientIds) {
      objects.put("mqtt/" + c, login(c));
    }
    context.table().replaceAll(objects, T0);
  }

  @Test
  void beforeTheFirstReadNothingCloses() {
    assertEquals(Optional.empty(), balancer.needRedirect(session("ghost", FP)));
  }

  @Test
  void aCurrentLoginStays() {
    read("a", "b");
    assertEquals(Optional.empty(), balancer.needRedirect(session("a", FP)));
  }

  @Test
  void aRemovedLoginCloses() {
    read("a", "b", "c", "d");
    context.table().remove("mqtt/a");
    assertEquals(CLOSE, balancer.needRedirect(session("a", FP)));
    assertEquals(1.0, metric(context.metrics(), "mqtt_login_disconnects_total{reason=\"removed\"}"));
  }

  @Test
  void aRotatedLoginCloses() {
    read("a", "b");
    context.table().upsert("mqtt/a", with(login("a"), "passwordHash", passwordHash("new")));
    assertEquals(CLOSE, balancer.needRedirect(session("a", FP)));
    assertEquals(Optional.empty(), balancer.needRedirect(session("a", stamp("new"))));
    assertEquals(1.0, metric(context.metrics(), "mqtt_login_disconnects_total{reason=\"rotated\"}"));
  }

  @Test
  void aStaleTableClosesNothing() {
    read("a", "b", "c", "d");
    context.table().remove("mqtt/a");
    context.table().markStale();
    assertEquals(Optional.empty(), balancer.needRedirect(session("a", FP)));
    assertEquals(Optional.empty(), balancer.needRedirect(session("b", stamp("other"))));
  }

  @Test
  void removingEveryLoginClosesEveryConnection() {
    read("a", "b");
    context.table().remove("mqtt/a");
    context.table().remove("mqtt/b");
    assertEquals(CLOSE, balancer.needRedirect(session("a", FP)));
    assertEquals(CLOSE, balancer.needRedirect(session("b", stamp("pw-b"))));
    assertEquals(2.0, metric(context.metrics(), "mqtt_login_disconnects_total{reason=\"removed\"}"));
  }

  @Test
  void anErrorKeepsTheConnectionAndIsCounted() {
    MqttLoginContext broken = TestContexts.broken();
    MqttLoginClientBalancer b = new MqttLoginClientBalancer(broken);
    assertEquals(Optional.empty(), b.needRedirect(session("a", FP)));
    assertEquals(1.0, metric(broken.metrics(), "mqtt_login_disconnect_check_errors_total"));
  }
}
