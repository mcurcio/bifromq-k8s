package io.github.mcurcio.bifromq.k8s.kube;

import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static io.github.mcurcio.bifromq.k8s.core.Specs.with;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import io.github.mcurcio.bifromq.k8s.core.MutableClock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ProblemLogTest {

  private static final Instant T0 = Instant.parse("2026-12-03T12:00:00Z");

  private final LoginTable table = new LoginTable(new MutableClock(T0));
  private final List<String> lines = new ArrayList<>();
  private final ProblemLog log =
      new ProblemLog(table, line -> lines.add("WARN " + line), line -> lines.add("INFO " + line));

  @BeforeEach
  void setUp() {
    table.replaceAll(Map.of("mqtt/a", login("a"), "mqtt/b", login("b")), T0);
  }

  private List<String> logged() {
    lines.clear();
    log.update();
    return List.copyOf(lines);
  }

  @Test
  void aValidTableLogsNothing() {
    assertEquals(List.of(), logged());
  }

  @Test
  void anInvalidObjectIsLoggedOncePerChangeThenItsRecovery() {
    table.upsert("mqtt/a", with(login("a"), "acl", "x"));
    assertEquals(List.of("WARN MqttLogin mqtt/a gives no rights: acl is not a list"), logged());
    assertEquals(List.of(), logged(), "no change");
    table.upsert("mqtt/a", with(login("a"), "more", "x"));
    assertEquals(List.of("WARN MqttLogin mqtt/a gives no rights: spec has unknown field 'more'"), logged());
    table.upsert("mqtt/a", login("a"));
    assertEquals(List.of("INFO MqttLogin mqtt/a now gives its rights"), logged());
    assertEquals(List.of(), logged());
  }

  @Test
  void aConflictNamesTheObjectsThenEndsWhenOneGoes() {
    table.upsert("mqtt/a-copy", login("a"));
    assertEquals(
        List.of(
            "WARN MqttLogin mqtt/a gives no rights: its clientId is also claimed by mqtt/a-copy",
            "WARN MqttLogin mqtt/a-copy gives no rights: its clientId is also claimed by mqtt/a"),
        logged());
    table.remove("mqtt/a-copy");
    assertEquals(
        List.of(
            "INFO MqttLogin mqtt/a now gives its rights",
            "INFO MqttLogin mqtt/a-copy is gone; it gave no rights"),
        logged());
  }
}
