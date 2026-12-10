package io.github.mcurcio.bifromq.k8s.core;

import java.util.List;
import java.util.Optional;

/**
 * MQTT topic names and topic filters, as pure functions: matching, one filter covering another,
 * two filters sharing a topic, and the filter a (possibly shared) subscription receives from.
 *
 * <p>Levels are split on '/', and an empty level is a level ("a//b" has three, "/a" two). '+'
 * matches exactly one level, a final '#' any number of levels, including none ("a/#" matches
 * "a"). The empty string is no topic, so "#" and "/#" match none through it. The one special
 * matching rule is the standard one: a filter whose first level is '+' or '#' never matches a
 * topic whose first level starts with '$' ({@code $SYS/...}).
 */
public final class TopicFilters {

  /**
   * A topic filter: whole levels separated by '/', each '+', or free of '+', '#', '/' and NUL;
   * then optionally a final '#' level (or '#' alone). The type definition uses this pattern as
   * written; {@link #isFilter} applies the same grammar level by level, because Java's regex
   * engine recurses once per level and overflows the stack on a filter of many thousand levels.
   */
  public static final String FILTER_PATTERN =
      "^(#|(\\+|[^+#/\\x00]*)(/(\\+|[^+#/\\x00]*))*(/#)?)$";

  private static final String LEVEL = "/";
  private static final String SINGLE_LEVEL = "+";
  private static final String MULTI_LEVEL = "#";
  private static final String SYSTEM_PREFIX = "$";

  /**
   * Shared-subscription prefixes: MQTT 5's {@code $share/<group>/} and BifroMQ's ordered {@code
   * $oshare/<group>/}. The group is not part of the filter the subscription receives from.
   */
  private static final List<String> SHARE_PREFIXES = List.of("$share/", "$oshare/");

  private TopicFilters() {}

  /**
   * True for a well-formed topic filter (non-empty, wildcards only as whole levels, '#' only last,
   * no NUL): {@link #FILTER_PATTERN}'s grammar.
   */
  public static boolean isFilter(String filter) {
    if (filter == null || filter.isEmpty()) {
      return false;
    }
    String[] levels = levels(filter);
    for (int i = 0; i < levels.length; i++) {
      String level = levels[i];
      if (level.equals(MULTI_LEVEL)) {
        if (i != levels.length - 1) {
          return false;
        }
      } else if (!level.equals(SINGLE_LEVEL)
          && (level.contains(SINGLE_LEVEL)
              || level.contains(MULTI_LEVEL)
              || level.indexOf('\0') >= 0)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The topic filter a subscription receives from: {@code subscription} itself, or for a shared
   * subscription ({@code $share/<group>/<filter>} or {@code $oshare/<group>/<filter>}) the
   * {@code <filter>} after its group. Empty when the subscription is malformed (a bad filter, or
   * a group that is empty or holds '+', '#' or NUL).
   */
  public static Optional<String> subscribedFilter(String subscription) {
    if (subscription == null) {
      return Optional.empty();
    }
    String filter = subscription;
    for (String prefix : SHARE_PREFIXES) {
      if (subscription.startsWith(prefix)) {
        int end = subscription.indexOf('/', prefix.length());
        String group = end < 0 ? "" : subscription.substring(prefix.length(), end);
        if (group.isEmpty() || group.contains(SINGLE_LEVEL) || group.contains(MULTI_LEVEL)
            || group.indexOf('\0') >= 0) {
          return Optional.empty();
        }
        filter = subscription.substring(end + 1);
        break;
      }
    }
    return isFilter(filter) ? Optional.of(filter) : Optional.empty();
  }

  /** True for a well-formed topic name (non-empty, no '+', '#' or NUL). */
  public static boolean isTopic(String topic) {
    return topic != null
        && !topic.isEmpty()
        && topic.indexOf('+') < 0
        && topic.indexOf('#') < 0
        && topic.indexOf('\0') < 0;
  }

  /** True when {@code filter} matches the topic name {@code topic}. Both must be well formed. */
  public static boolean matches(String filter, String topic) {
    String[] f = levels(filter);
    String[] t = levels(topic);
    if (isWildcard(f[0]) && isSystem(t[0])) {
      return false;
    }
    for (int i = 0; i < f.length; i++) {
      if (f[i].equals(MULTI_LEVEL)) {
        // Reached only when the topic has at least i levels: '#' takes the rest, or none.
        return true;
      }
      if (i >= t.length || !(f[i].equals(SINGLE_LEVEL) || f[i].equals(t[i]))) {
        return false;
      }
    }
    return f.length == t.length;
  }

  /**
   * True when every topic {@code inner} matches is matched by {@code outer} ({@code inner} is a
   * subset of {@code outer}). Both must be well formed.
   */
  public static boolean covers(String outer, String inner) {
    String[] o = levels(outer);
    String[] n = topicLevels(inner);
    // inner's '$' topics (a literal first level starting with '$') escape a wildcard first level.
    if (isWildcard(o[0]) && isSystem(n[0])) {
      return false;
    }
    for (int i = 0; ; i++) {
      if (i < o.length && o[i].equals(MULTI_LEVEL)) {
        return true;
      }
      if (i == n.length) {
        return i == o.length;
      }
      if (i == o.length || n[i].equals(MULTI_LEVEL)) {
        return false;
      }
      if (!(o[i].equals(SINGLE_LEVEL) || o[i].equals(n[i]))) {
        return false;
      }
    }
  }

  /** True when some topic is matched by both {@code a} and {@code b}. Both must be well formed. */
  public static boolean intersects(String a, String b) {
    String[] x = topicLevels(a);
    String[] y = topicLevels(b);
    // A literal '$' first level matches only '$' topics, which a wildcard first level never does.
    if ((isWildcard(x[0]) && isSystem(y[0])) || (isWildcard(y[0]) && isSystem(x[0]))) {
      return false;
    }
    for (int i = 0; ; i++) {
      boolean xEnded = i == x.length;
      boolean yEnded = i == y.length;
      if ((!xEnded && x[i].equals(MULTI_LEVEL)) || (!yEnded && y[i].equals(MULTI_LEVEL))) {
        return true;
      }
      if (xEnded || yEnded) {
        return xEnded && yEnded;
      }
      if (!(x[i].equals(SINGLE_LEVEL) || y[i].equals(SINGLE_LEVEL) || x[i].equals(y[i]))) {
        return false;
      }
    }
  }

  private static String[] levels(String s) {
    return s.split(LEVEL, -1);
  }

  /**
   * A filter's levels, rewritten so a final '#' cannot stand for no topic. '#' taking no level
   * leaves zero levels after "#" and the empty string after "/#", and neither is a topic; so
   * "#" matches exactly what "+/#" does, and "/#" exactly what "/+/#" does.
   */
  private static String[] topicLevels(String filter) {
    if (filter.equals(MULTI_LEVEL)) {
      return new String[] {SINGLE_LEVEL, MULTI_LEVEL};
    }
    if (filter.equals(LEVEL + MULTI_LEVEL)) {
      return new String[] {"", SINGLE_LEVEL, MULTI_LEVEL};
    }
    return levels(filter);
  }

  private static boolean isWildcard(String level) {
    return level.equals(SINGLE_LEVEL) || level.equals(MULTI_LEVEL);
  }

  /** A literal level starting with '$' ('+' and '#' never do). */
  private static boolean isSystem(String level) {
    return level.startsWith(SYSTEM_PREFIX);
  }
}
