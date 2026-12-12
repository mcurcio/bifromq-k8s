package io.github.mcurcio.bifromq.k8s.core;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Whether the broker's own MQTT protocol switches are off, as a fail-safe start needs (README, "Fail-safe
 * start"): {@code -DMQTT3Enabled=false -DMQTT4Enabled=false -DMQTT5Enabled=false}. The broker reads each
 * switch from the JVM system property of the same name with {@link Boolean#parseBoolean}, and leaves it
 * on when the property is absent; this reads them the same way, so it agrees with the broker on every
 * value.
 */
public final class FailSafeSettings {

  private FailSafeSettings() {}

  /**
   * Why the broker is not set up to fail safe, or empty.
   *
   * @param switches the broker's names of the protocol switches
   * @param systemProperty the JVM's system properties ({@code System::getProperty})
   */
  public static Optional<String> problem(
      Collection<String> switches, Function<String, String> systemProperty) {
    List<String> on =
        switches.stream()
            .filter(name -> {
              String value = systemProperty.apply(name);
              return value == null || Boolean.parseBoolean(value);
            })
            .toList();
    if (on.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        "the broker's own MQTT protocol switches must be off: add -D"
            + String.join("=false -D", on)
            + "=false to its JVM options (see the README's Fail-safe start)");
  }
}
