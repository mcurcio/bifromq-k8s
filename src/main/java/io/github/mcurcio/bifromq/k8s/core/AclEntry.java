package io.github.mcurcio.bifromq.k8s.core;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * One {@code spec.acl[]} entry: a topic filter (split into levels here, once), the actions it names,
 * and whether it allows or denies them.
 */
public record AclEntry(TopicLevels filter, Set<Action> actions, Effect effect) {

  public AclEntry {
    actions = Set.copyOf(actions);
  }

  public AclEntry(String filter, Set<Action> actions, Effect effect) {
    this(TopicLevels.of(filter), actions, effect);
  }

  /** An MQTT action an entry names; its value in the type is the lowercase name. */
  public enum Action {
    PUBLISH,
    SUBSCRIBE
  }

  /** Whether an entry allows or denies its actions; its value in the type is the lowercase name. */
  public enum Effect {
    ALLOW,
    DENY
  }

  /** The value {@code constant} has in the type ({@code publish}, {@code deny}, ...). */
  public static String value(Enum<?> constant) {
    return constant.name().toLowerCase(Locale.ROOT);
  }

  /** The constant of {@code type} whose value in the type is exactly {@code value}. */
  public static <E extends Enum<E>> Optional<E> parse(Class<E> type, String value) {
    for (E constant : type.getEnumConstants()) {
      if (value(constant).equals(value)) {
        return Optional.of(constant);
      }
    }
    return Optional.empty();
  }
}
