package io.github.mcurcio.bifromq.k8s.core;

import io.github.mcurcio.bifromq.k8s.core.AclEntry.Action;
import io.github.mcurcio.bifromq.k8s.core.AclEntry.Effect;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Re-applies the MqttLogin schema (deploy/mqttlogin-crd.yaml, version v2) to one object's spec:
 * every pattern, bound, enum, required field, list uniqueness (the schema's {@code set} list type)
 * and its one CEL rule ({@link #FILTER_RULE}). An unknown field is invalid too, so a spec this plugin does
 * not fully understand never grants anything. The constants equal the schema's; SchemaContractTest reads the
 * type definition and fails when they drift.
 */
public final class LoginValidator {

  public static final String FIELD_CLIENT_ID = "clientId";
  public static final String FIELD_PASSWORD_HASH = "passwordHash";
  public static final String FIELD_ACL = "acl";
  public static final String FIELD_FILTER = "filter";
  public static final String FIELD_ACTIONS = "actions";
  public static final String FIELD_EFFECT = "effect";

  /** The spec's required fields. */
  public static final Set<String> REQUIRED_FIELDS = Set.of(FIELD_CLIENT_ID, FIELD_PASSWORD_HASH);

  /** Every field the spec may hold. */
  public static final Set<String> KNOWN_FIELDS =
      Set.of(FIELD_CLIENT_ID, FIELD_PASSWORD_HASH, FIELD_ACL);

  /** Every field (all required) of an {@code acl[]} entry. */
  public static final Set<String> ACL_ENTRY_FIELDS = Set.of(FIELD_FILTER, FIELD_ACTIONS, FIELD_EFFECT);

  /** The values of {@code acl[].actions[]}. */
  public static final Set<String> ACTION_VALUES = values(Action.class);

  /** The values of {@code acl[].effect}. */
  public static final Set<String> EFFECT_VALUES = values(Effect.class);

  /** A client id: anything but control characters (U+0000-U+001F, U+007F-U+009F). */
  public static final String CLIENT_ID_PATTERN = "^[^\\x00-\\x1F\\x7F-\\x9F]+$";
  public static final int CLIENT_ID_MIN_LENGTH = 1;
  public static final int CLIENT_ID_MAX_LENGTH = 128;

  /** An entry's filter: {@link TopicFilters#FILTER_PATTERN}. */
  public static final String FILTER_PATTERN = TopicFilters.FILTER_PATTERN;

  /**
   * The schema's CEL rule on a filter. A subscription is decided on the filter after its group, so an
   * entry that names a shared-subscription prefix would never apply, and a deny would do nothing.
   */
  public static final String FILTER_RULE =
      TopicFilters.SHARE_PREFIXES.stream()
          .map(prefix -> "!self.startsWith('" + prefix + "')")
          .collect(Collectors.joining(" && "));

  public static final int FILTER_MIN_LENGTH = 1;
  public static final int FILTER_MAX_LENGTH = 256;

  public static final int MIN_ACL = 0;
  public static final int MAX_ACL = 64;
  public static final int MIN_ACTIONS = 1;

  private static final Pattern CLIENT_ID = Pattern.compile(CLIENT_ID_PATTERN);
  private static final Pattern PASSWORD_HASH = Pattern.compile(PasswordHash.PATTERN);
  private static final Pattern FILTER = Pattern.compile(FILTER_PATTERN);

  private LoginValidator() {}

  /** Validates one spec (the object's {@code spec} map, as the API server returns it). */
  public static Validation validate(Map<String, Object> spec) {
    try {
      return new Validation.Valid(parse(spec));
    } catch (InvalidSpec e) {
      return new Validation.Invalid(e.getMessage());
    } catch (RuntimeException e) {
      // A shape no rule above names: unreadable, so it gives no rights.
      return new Validation.Invalid("unreadable spec: " + e.getClass().getName());
    }
  }

  private static LoginRecord parse(Map<String, Object> spec) {
    if (spec == null) {
      throw new InvalidSpec("spec is missing");
    }
    requireOnlyFields(spec, KNOWN_FIELDS, REQUIRED_FIELDS, "spec");
    String clientId =
        string(
            spec.get(FIELD_CLIENT_ID),
            FIELD_CLIENT_ID,
            CLIENT_ID,
            CLIENT_ID_MIN_LENGTH,
            CLIENT_ID_MAX_LENGTH);
    PasswordHash passwordHash =
        PasswordHash.parse(
            string(
                spec.get(FIELD_PASSWORD_HASH),
                FIELD_PASSWORD_HASH,
                PASSWORD_HASH,
                PasswordHash.LENGTH,
                PasswordHash.LENGTH));
    return new LoginRecord(clientId, passwordHash, acl(spec));
  }

  private static List<AclEntry> acl(Map<String, Object> spec) {
    if (!spec.containsKey(FIELD_ACL)) {
      return List.of();
    }
    List<?> items = list(spec.get(FIELD_ACL), FIELD_ACL, MIN_ACL, MAX_ACL);
    List<AclEntry> acl = new ArrayList<>(items.size());
    for (int i = 0; i < items.size(); i++) {
      String where = FIELD_ACL + "[" + i + "]";
      Map<String, Object> entry = map(items.get(i), where);
      requireOnlyFields(entry, ACL_ENTRY_FIELDS, ACL_ENTRY_FIELDS, where);
      String filter =
          string(
              entry.get(FIELD_FILTER),
              where + "." + FIELD_FILTER,
              FILTER,
              FILTER_MIN_LENGTH,
              FILTER_MAX_LENGTH);
      if (TopicFilters.isShared(filter)) {
        throw new InvalidSpec(
            where + "." + FIELD_FILTER + " names a shared subscription; name the filter after its group");
      }
      String actionsWhere = where + "." + FIELD_ACTIONS;
      List<?> rawActions = list(entry.get(FIELD_ACTIONS), actionsWhere, MIN_ACTIONS, Integer.MAX_VALUE);
      List<String> actionValues = new ArrayList<>(rawActions.size());
      Set<Action> actions = EnumSet.noneOf(Action.class);
      for (int j = 0; j < rawActions.size(); j++) {
        String value = enumValue(rawActions.get(j), actionsWhere + "[" + j + "]");
        actionValues.add(value);
        actions.add(constant(Action.class, value, actionsWhere + "[" + j + "]"));
      }
      requireUnique(actionValues, actionsWhere);
      String effectWhere = where + "." + FIELD_EFFECT;
      Effect effect =
          constant(Effect.class, enumValue(entry.get(FIELD_EFFECT), effectWhere), effectWhere);
      acl.add(new AclEntry(filter, actions, effect));
    }
    return acl;
  }

  private static String enumValue(Object value, String where) {
    if (!(value instanceof String s)) {
      throw new InvalidSpec(where + " is not a string");
    }
    return s;
  }

  private static <E extends Enum<E>> E constant(Class<E> type, String value, String where) {
    return AclEntry.parse(type, value)
        .orElseThrow(
            () -> new InvalidSpec(where + " is not one of " + values(type)));
  }

  private static <E extends Enum<E>> Set<String> values(Class<E> type) {
    Set<String> values = new LinkedHashSet<>();
    for (E constant : type.getEnumConstants()) {
      values.add(AclEntry.value(constant));
    }
    return Collections.unmodifiableSet(values);
  }

  private static String string(Object value, String where, Pattern pattern, int min, int max) {
    if (!(value instanceof String s)) {
      throw new InvalidSpec(where + " is not a string");
    }
    // The API server counts characters (code points), not UTF-16 units.
    int length = s.codePointCount(0, s.length());
    if (length < min || length > max) {
      throw new InvalidSpec(where + " has " + length + " characters, outside " + min + ".." + max);
    }
    if (!pattern.matcher(s).matches()) {
      throw new InvalidSpec(where + " does not match " + pattern.pattern());
    }
    return s;
  }

  private static List<?> list(Object value, String where, int min, int max) {
    if (!(value instanceof List<?> items)) {
      throw new InvalidSpec(where + " is not a list");
    }
    if (items.size() < min || items.size() > max) {
      throw new InvalidSpec(where + " has " + items.size() + " items, outside " + min + ".." + max);
    }
    return items;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value, String where) {
    if (!(value instanceof Map<?, ?> m)) {
      throw new InvalidSpec(where + " is not an object");
    }
    for (Object key : m.keySet()) {
      if (!(key instanceof String)) {
        throw new InvalidSpec(where + " has a non-string key");
      }
    }
    return (Map<String, Object>) m;
  }

  private static void requireOnlyFields(
      Map<String, Object> object, Set<String> known, Set<String> required, String where) {
    for (String key : object.keySet()) {
      if (!known.contains(key)) {
        throw new InvalidSpec(where + " has an unknown field");
      }
    }
    for (String key : required) {
      if (!object.containsKey(key)) {
        throw new InvalidSpec(where + " lacks required field '" + key + "'");
      }
    }
  }

  private static void requireUnique(List<String> values, String where) {
    Set<String> seen = new HashSet<>();
    for (String value : values) {
      if (!seen.add(value)) {
        throw new InvalidSpec(where + " repeats a value");
      }
    }
  }

  /**
   * Control flow inside {@link #validate}: never escapes it. The reason is logged, so it names fields
   * and rules, never a value or field name from the object: that may be a hash, or forge a log line.
   */
  private static final class InvalidSpec extends RuntimeException {
    private static final long serialVersionUID = 1L;

    InvalidSpec(String reason) {
      super(reason, null, false, false);
    }
  }
}
