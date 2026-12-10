package io.github.mcurcio.bifromq.k8s.kube;

import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Logs which MqttLogin objects give no rights and why, once per change: a warning when an object
 * becomes invalid or conflicting (or its reason changes), an info line when it recovers or is gone.
 * The reasons are {@link LoginTable#problems}'s, which never hold a password hash.
 */
final class ProblemLog {

  private final LoginTable table;
  private final Consumer<String> warn;
  private final Consumer<String> info;

  // Guarded by this.
  private Map<String, String> logged = Map.of();

  ProblemLog(LoginTable table, Consumer<String> warn, Consumer<String> info) {
    this.table = table;
    this.warn = warn;
    this.info = info;
  }

  /** Logs what changed since the last call. Called after every change to the table. */
  synchronized void update() {
    Map<String, String> problems = table.problems();
    problems.forEach(
        (key, reason) -> {
          if (!reason.equals(logged.get(key))) {
            warn.accept("MqttLogin " + key + " gives no rights: " + reason);
          }
        });
    for (String key : logged.keySet()) {
      if (!problems.containsKey(key)) {
        info.accept(
            "MqttLogin " + key + (table.holds(key) ? " now gives its rights" : " is gone; it gave no rights"));
      }
    }
    logged = problems;
  }
}
