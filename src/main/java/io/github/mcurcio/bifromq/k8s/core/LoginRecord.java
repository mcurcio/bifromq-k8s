package io.github.mcurcio.bifromq.k8s.core;

import java.util.List;

/**
 * One valid MqttLogin object's spec, as the plugin uses it. Built only by {@link LoginValidator}, so
 * every field already satisfies the schema; the lists are immutable and never null (a missing rights
 * list is an empty one: no rights of that kind).
 */
public record LoginRecord(
    String clientId,
    PasswordHash passwordHash,
    List<String> owns,
    List<String> reads,
    List<CommandEntry> commands,
    List<ContributeEntry> contributes) {

  public LoginRecord {
    owns = List.copyOf(owns);
    reads = List.copyOf(reads);
    commands = List.copyOf(commands);
    contributes = List.copyOf(contributes);
  }

  /** The stamp a session gets at login; it changes exactly when the password does. */
  public String sessionStamp() {
    return passwordHash.sessionStamp();
  }
}
