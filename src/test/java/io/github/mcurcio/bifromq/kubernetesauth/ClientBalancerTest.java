package io.github.mcurcio.bifromq.kubernetesauth;

import static io.github.mcurcio.bifromq.kubernetesauth.TestContexts.metric;
import static io.github.mcurcio.bifromq.kubernetesauth.TestContexts.session;
import static io.github.mcurcio.bifromq.kubernetesauth.core.Specs.fingerprint;
import static io.github.mcurcio.bifromq.kubernetesauth.core.Specs.login;
import static io.github.mcurcio.bifromq.kubernetesauth.core.Specs.with;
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
  private static final String FP = fingerprint("1");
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
    context.table().remove("mqtt/a", T0.plusSeconds(1));
    assertEquals(CLOSE, balancer.needRedirect(session("a", FP)));
    assertEquals(1.0, metric(context.metrics(), "mqtt_login_disconnects_total{reason=\"removed\"}"));
  }

  @Test
  void aRotatedLoginCloses() {
    read("a", "b");
    context.table().upsert("mqtt/a", with(login("a"), "fingerprint", fingerprint("2")), T0.plusSeconds(1));
    assertEquals(CLOSE, balancer.needRedirect(session("a", FP)));
    assertEquals(Optional.empty(), balancer.needRedirect(session("a", fingerprint("2"))));
    assertEquals(1.0, metric(context.metrics(), "mqtt_login_disconnects_total{reason=\"rotated\"}"));
  }

  @Test
  void aStaleTableClosesNothing() {
    read("a", "b", "c", "d");
    context.table().remove("mqtt/a", T0.plusSeconds(1));
    context.table().markStale();
    assertEquals(Optional.empty(), balancer.needRedirect(session("a", FP)));
    assertEquals(Optional.empty(), balancer.needRedirect(session("b", fingerprint("other"))));
  }

  @Test
  void aHeldRemovalIsNeverClosed() {
    read("a", "b");
    context.table().remove("mqtt/a", T0.plusSeconds(1));
    context.table().remove("mqtt/b", T0.plusSeconds(2));
    assertEquals(java.util.Set.of("b"), context.table().heldRemovals());
    assertEquals(Optional.empty(), balancer.needRedirect(session("b", FP)));
  }

  @Test
  void anErrorKeepsTheConnectionAndIsCounted() {
    MqttLoginContext broken = TestContexts.broken();
    MqttLoginClientBalancer b = new MqttLoginClientBalancer(broken);
    assertEquals(Optional.empty(), b.needRedirect(session("a", FP)));
    assertEquals(1.0, metric(broken.metrics(), "mqtt_login_disconnect_check_errors_total"));
  }
}
