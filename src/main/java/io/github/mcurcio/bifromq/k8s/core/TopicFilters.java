package io.github.mcurcio.bifromq.k8s.core;

import java.util.regex.Pattern;

/**
 * MQTT topic names and topic filters, as pure functions: matching, one filter covering another,
 * and two filters sharing a topic.
 *
 * <p>Levels are split on '/', and an empty level is a level ("a//b" has three, "/a" two). '+'
 * matches exactly one level, a final '#' any number of levels, including none ("a/#" matches
 * "a"). The one special rule is the standard one: a filter whose first level is '+' or '#' never
 * matches a topic whose first level starts with '$' ({@code $SYS/...}, {@code $share/...}).
 */
public final class TopicFilters {

  /**
   * A topic filter: whole levels separated by '/', each '+', or free of '+', '#', '/' and NUL;
   * then optionally a final '#' level (or '#' alone). The type definition uses this pattern as
   * written.
   */
  public static final String FILTER_PATTERN =
      "^(#|(\\+|[^+#/\\x00]*)(/(\\+|[^+#/\\x00]*))*(/#)?)$";

  private static final Pattern FILTER = Pattern.compile(FILTER_PATTERN);
  private static final String LEVEL = "/";
  private static final String SINGLE_LEVEL = "+";
  private static final String MULTI_LEVEL = "#";
  private static final String SYSTEM_PREFIX = "$";

  private TopicFilters() {}

  /** True for a well-formed topic filter (non-empty, wildcards only as whole levels, no NUL). */
  public static boolean isFilter(String filter) {
    return filter != null && !filter.isEmpty() && FILTER.matcher(filter).matches();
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
    // No topic has zero levels, so '#' alone matches exactly what '+/#' does (and '+/#' covers it).
    String[] n = inner.equals(MULTI_LEVEL) ? new String[] {SINGLE_LEVEL, MULTI_LEVEL} : levels(inner);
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
    String[] x = levels(a);
    String[] y = levels(b);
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

  private static boolean isWildcard(String level) {
    return level.equals(SINGLE_LEVEL) || level.equals(MULTI_LEVEL);
  }

  /** A literal level starting with '$' ('+' and '#' never do). */
  private static boolean isSystem(String level) {
    return level.startsWith(SYSTEM_PREFIX);
  }
}
