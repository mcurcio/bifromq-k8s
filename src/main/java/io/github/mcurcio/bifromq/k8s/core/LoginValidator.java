package io.github.mcurcio.bifromq.k8s.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Re-applies the MqttLogin schema (deploy/mqttlogin-crd.yaml, version v1) to one object's spec:
 * every pattern, bound, required field, list uniqueness (the schema's {@code set} and {@code map}
 * list types) and CEL rule. An unknown field is invalid too, so a spec this plugin does not fully
 * understand never grants anything. The constants equal the schema's; SchemaContractTest reads the
 * type definition and fails when they drift.
 */
public final class LoginValidator {

  public static final String FIELD_CLIENT_ID = "clientId";
  public static final String FIELD_PASSWORD_HASH = "passwordHash";
  public static final String FIELD_OWNS = "owns";
  public static final String FIELD_READS = "reads";
  public static final String FIELD_COMMANDS = "commands";
  public static final String FIELD_CONTRIBUTES = "contributes";
  public static final String FIELD_TREE = "tree";
  public static final String FIELD_TOPICS = "topics";
  public static final String FIELD_STATUS_TOPIC = "statusTopic";
  public static final String FIELD_ANY_NODE = "anyNode";

  /** The spec's required fields. */
  public static final Set<String> REQUIRED_FIELDS =
      Set.of(FIELD_CLIENT_ID, FIELD_PASSWORD_HASH);

  /** Every field the spec may hold. */
  public static final Set<String> KNOWN_FIELDS =
      Set.of(
          FIELD_CLIENT_ID,
          FIELD_PASSWORD_HASH,
          FIELD_OWNS,
          FIELD_READS,
          FIELD_COMMANDS,
          FIELD_CONTRIBUTES);

  /** Every field (all required) of a {@code commands[]} entry. */
  public static final Set<String> COMMAND_FIELDS = Set.of(FIELD_TREE, FIELD_TOPICS);

  /** Every field of a {@code contributes[]} entry. */
  public static final Set<String> CONTRIBUTE_FIELDS =
      Set.of(FIELD_TREE, FIELD_STATUS_TOPIC, FIELD_ANY_NODE);

  /** The required fields of a {@code contributes[]} entry ({@code anyNode} defaults to false). */
  public static final Set<String> CONTRIBUTE_REQUIRED_FIELDS = Set.of(FIELD_TREE, FIELD_STATUS_TOPIC);

  public static final String CLIENT_ID_PATTERN = "^[^+#/]+$";
  public static final int CLIENT_ID_MIN_LENGTH = 1;
  public static final int CLIENT_ID_MAX_LENGTH = 128;

  /** A tree (owns[], reads[], a command or contribute tree, a status topic): no wildcard, no '$'. */
  public static final String TREE_PATTERN = "^[^+#$/]+(/[^+#$/]+)*$";

  /** A command topic: an MQTT filter of whole levels, '+' levels and a final '#'. */
  public static final String COMMAND_TOPIC_PATTERN = "^[^+#$/]+(/([^+#$/]+|\\+))*(/#)?$";

  /** Length bounds of a tree, a status topic and a command topic. */
  public static final int TOPIC_MIN_LENGTH = 1;
  public static final int TOPIC_MAX_LENGTH = 256;

  public static final int MAX_OWNS = 64;
  public static final int MAX_READS = 64;
  public static final int MAX_COMMANDS = 64;
  public static final int MIN_COMMAND_TOPICS = 1;
  public static final int MAX_COMMAND_TOPICS = 64;
  public static final int MAX_CONTRIBUTES = 16;

  /** Every command topic lies inside its tree (on each commands[] entry). */
  public static final String COMMAND_CEL_RULE =
      "self.topics.all(t, t == self.tree || t.startsWith(self.tree + '/'))";

  /** The status topic lies inside its tree (on each contributes[] entry). */
  public static final String CONTRIBUTE_CEL_RULE = "self.statusTopic.startsWith(self.tree + '/')";

  /** The schema's CEL rules, as written in it. */
  public static final Set<String> CEL_RULES = Set.of(COMMAND_CEL_RULE, CONTRIBUTE_CEL_RULE);

  private static final Pattern CLIENT_ID = Pattern.compile(CLIENT_ID_PATTERN);
  private static final Pattern PASSWORD_HASH = Pattern.compile(PasswordHash.PATTERN);
  private static final Pattern TREE = Pattern.compile(TREE_PATTERN);
  private static final Pattern COMMAND_TOPIC = Pattern.compile(COMMAND_TOPIC_PATTERN);

  private LoginValidator() {}

  /** Validates one spec (the object's {@code spec} map, as the API server returns it). */
  public static Validation validate(Map<String, Object> spec) {
    try {
      return new Validation.Valid(parse(spec));
    } catch (InvalidSpec e) {
      return new Validation.Invalid(e.getMessage());
    } catch (RuntimeException e) {
      // A shape no rule above names: unreadable, so it gives no rights.
      return new Validation.Invalid("unreadable spec: " + e);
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
    List<String> owns = treeSet(spec, FIELD_OWNS, MAX_OWNS);
    List<String> reads = treeSet(spec, FIELD_READS, MAX_READS);
    List<CommandEntry> commands = commands(spec);
    List<ContributeEntry> contributes = contributes(spec);
    return new LoginRecord(clientId, passwordHash, owns, reads, commands, contributes);
  }

  private static List<String> treeSet(Map<String, Object> spec, String field, int max) {
    if (!spec.containsKey(field)) {
      return List.of();
    }
    List<?> items = list(spec.get(field), field, 0, max);
    List<String> trees = new ArrayList<>(items.size());
    for (int i = 0; i < items.size(); i++) {
      trees.add(tree(items.get(i), field + "[" + i + "]"));
    }
    requireUnique(trees, field);
    return trees;
  }

  private static List<CommandEntry> commands(Map<String, Object> spec) {
    if (!spec.containsKey(FIELD_COMMANDS)) {
      return List.of();
    }
    List<?> items = list(spec.get(FIELD_COMMANDS), FIELD_COMMANDS, 0, MAX_COMMANDS);
    List<CommandEntry> commands = new ArrayList<>(items.size());
    List<String> trees = new ArrayList<>(items.size());
    for (int i = 0; i < items.size(); i++) {
      String where = FIELD_COMMANDS + "[" + i + "]";
      Map<String, Object> entry = map(items.get(i), where);
      requireOnlyFields(entry, COMMAND_FIELDS, COMMAND_FIELDS, where);
      String tree = tree(entry.get(FIELD_TREE), where + "." + FIELD_TREE);
      String topicsWhere = where + "." + FIELD_TOPICS;
      List<?> rawTopics =
          list(entry.get(FIELD_TOPICS), topicsWhere, MIN_COMMAND_TOPICS, MAX_COMMAND_TOPICS);
      List<String> topics = new ArrayList<>(rawTopics.size());
      for (int j = 0; j < rawTopics.size(); j++) {
        String topic =
            string(
                rawTopics.get(j),
                topicsWhere + "[" + j + "]",
                COMMAND_TOPIC,
                TOPIC_MIN_LENGTH,
                TOPIC_MAX_LENGTH);
        // COMMAND_CEL_RULE
        if (!(topic.equals(tree) || topic.startsWith(tree + "/"))) {
          throw new InvalidSpec(where + ": command topic '" + topic + "' is outside tree '" + tree + "'");
        }
        topics.add(topic);
      }
      requireUnique(topics, topicsWhere);
      trees.add(tree);
      commands.add(new CommandEntry(tree, topics));
    }
    requireUnique(trees, FIELD_COMMANDS + "[].tree");
    return commands;
  }

  private static List<ContributeEntry> contributes(Map<String, Object> spec) {
    if (!spec.containsKey(FIELD_CONTRIBUTES)) {
      return List.of();
    }
    List<?> items = list(spec.get(FIELD_CONTRIBUTES), FIELD_CONTRIBUTES, 0, MAX_CONTRIBUTES);
    List<ContributeEntry> contributes = new ArrayList<>(items.size());
    List<String> trees = new ArrayList<>(items.size());
    for (int i = 0; i < items.size(); i++) {
      String where = FIELD_CONTRIBUTES + "[" + i + "]";
      Map<String, Object> entry = map(items.get(i), where);
      requireOnlyFields(entry, CONTRIBUTE_FIELDS, CONTRIBUTE_REQUIRED_FIELDS, where);
      String tree = tree(entry.get(FIELD_TREE), where + "." + FIELD_TREE);
      String statusTopic = tree(entry.get(FIELD_STATUS_TOPIC), where + "." + FIELD_STATUS_TOPIC);
      // CONTRIBUTE_CEL_RULE
      if (!statusTopic.startsWith(tree + "/")) {
        throw new InvalidSpec(
            where + ": status topic '" + statusTopic + "' is outside tree '" + tree + "'");
      }
      boolean anyNode = optionalBoolean(entry, FIELD_ANY_NODE, where);
      trees.add(tree);
      contributes.add(new ContributeEntry(tree, statusTopic, anyNode));
    }
    requireUnique(trees, FIELD_CONTRIBUTES + "[].tree");
    return contributes;
  }

  private static boolean optionalBoolean(Map<String, Object> object, String field, String where) {
    if (!object.containsKey(field)) {
      return false;
    }
    if (!(object.get(field) instanceof Boolean b)) {
      throw new InvalidSpec(where + "." + field + " is not a boolean");
    }
    return b;
  }

  private static String tree(Object value, String where) {
    return string(value, where, TREE, TOPIC_MIN_LENGTH, TOPIC_MAX_LENGTH);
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
        throw new InvalidSpec(where + " has unknown field '" + key + "'");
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
        throw new InvalidSpec(where + " repeats '" + value + "'");
      }
    }
  }

  /** Control flow inside {@link #validate}: never escapes it. */
  private static final class InvalidSpec extends RuntimeException {
    private static final long serialVersionUID = 1L;

    InvalidSpec(String reason) {
      super(reason, null, false, false);
    }
  }
}
