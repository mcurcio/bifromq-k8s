package io.github.mcurcio.bifromq.k8s.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The broker's protocol switches must all be off, read the way the broker reads them. */
class FailSafeSettingsTest {

  private static final List<String> SWITCHES = List.of("MQTT3Enabled", "MQTT4Enabled", "MQTT5Enabled");

  private static Map<String, String> allOff() {
    Map<String, String> properties = new HashMap<>();
    SWITCHES.forEach(name -> properties.put(name, "false"));
    return properties;
  }

  @Test
  void allOffIsSafe() {
    assertEquals(Optional.empty(), FailSafeSettings.problem(SWITCHES, allOff()::get));
  }

  @Test
  void aMissingSwitchIsNamed() {
    for (String name : SWITCHES) {
      Map<String, String> properties = allOff();
      properties.remove(name);
      String reason = FailSafeSettings.problem(SWITCHES, properties::get).orElseThrow();
      assertEquals(
          "the broker's own MQTT protocol switches must be off: add -D" + name
              + "=false to its JVM options (see the README's Fail-safe start)",
          reason);
    }
  }

  @Test
  void everySwitchOnIsNamed() {
    String reason = FailSafeSettings.problem(SWITCHES, name -> null).orElseThrow();
    assertTrue(
        reason.contains("add -DMQTT3Enabled=false -DMQTT4Enabled=false -DMQTT5Enabled=false to"), reason);
  }

  /** The broker uses Boolean.parseBoolean: only "true", in any case, is on. */
  @ParameterizedTest
  @ValueSource(strings = {"true", "TRUE", "True"})
  void trueIsOn(String value) {
    Map<String, String> properties = allOff();
    properties.put("MQTT5Enabled", value);
    assertTrue(FailSafeSettings.problem(SWITCHES, properties::get).isPresent());
  }

  @ParameterizedTest
  @ValueSource(strings = {"false", "FALSE", "no", "0", ""})
  void anythingElseIsOff(String value) {
    Map<String, String> properties = allOff();
    properties.put("MQTT5Enabled", value);
    assertEquals(Optional.empty(), FailSafeSettings.problem(SWITCHES, properties::get));
  }
}
