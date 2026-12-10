package io.github.mcurcio.bifromq.k8s.core;

import java.util.List;

/**
 * One valid MqttLogin object's spec, as the plugin uses it. Built only by {@link LoginValidator}, so
 * every field already satisfies the schema; the ACL is immutable and never null (a missing {@code
 * acl} is an empty one: no rights).
 */
public record LoginRecord(String clientId, PasswordHash passwordHash, List<AclEntry> acl) {

  public LoginRecord {
    acl = List.copyOf(acl);
  }

  /** The stamp a session gets at login; it changes exactly when the password does. */
  public String sessionStamp() {
    return passwordHash.sessionStamp();
  }
}
