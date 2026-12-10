package io.github.mcurcio.bifromq.k8s.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds MqttLogin specs (as the API server returns them) for tests. */
public final class Specs {

  private Specs() {}

  public static String sha256(String password) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(password.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  /** The passwordHash of {@code password}: "sha256:" and its SHA-256 in lowercase hex. */
  public static String passwordHash(String password) {
    return "sha256:" + sha256(password);
  }

  /** The session stamp a login with {@code password} gets. */
  public static String stamp(String password) {
    return PasswordHash.parse(passwordHash(password)).sessionStamp();
  }

  /** A valid spec with no rights; password "pw-" + clientId. */
  public static Map<String, Object> login(String clientId) {
    Map<String, Object> spec = new LinkedHashMap<>();
    spec.put("clientId", clientId);
    spec.put("passwordHash", passwordHash("pw-" + clientId));
    return spec;
  }

  public static Map<String, Object> with(Map<String, Object> spec, String field, Object value) {
    Map<String, Object> copy = new LinkedHashMap<>(spec);
    copy.put(field, value);
    return copy;
  }

  public static Map<String, Object> without(Map<String, Object> spec, String field) {
    Map<String, Object> copy = new LinkedHashMap<>(spec);
    copy.remove(field);
    return copy;
  }

  /** An {@code acl[]} entry. */
  public static Map<String, Object> entry(String effect, String filter, String... actions) {
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("filter", filter);
    entry.put("actions", List.of(actions));
    entry.put("effect", effect);
    return entry;
  }

  public static Map<String, Object> allow(String filter, String... actions) {
    return entry("allow", filter, actions);
  }

  public static Map<String, Object> deny(String filter, String... actions) {
    return entry("deny", filter, actions);
  }

  /** {@code spec} with these {@code acl} entries. */
  @SafeVarargs
  public static Map<String, Object> withAcl(Map<String, Object> spec, Map<String, Object>... entries) {
    return with(spec, "acl", List.of(entries));
  }

  public static LoginRecord record(Map<String, Object> spec) {
    Validation v = LoginValidator.validate(spec);
    if (v instanceof Validation.Valid valid) {
      return valid.record();
    }
    throw new AssertionError("invalid spec: " + ((Validation.Invalid) v).reason());
  }
}
