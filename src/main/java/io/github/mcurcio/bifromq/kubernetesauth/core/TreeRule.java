package io.github.mcurcio.bifromq.kubernetesauth.core;

/**
 * The tree rule: what one login may listen to and send to, from its own trees alone.
 *
 * <ul>
 *   <li>Listen: a filter that lies inside a tree it owns or reads, or that equals the status topic
 *       of a tree it contributes to. Nothing starting with '$' ($share, $SYS).
 *   <li>Send: a plain topic (no '+', '#' or leading '$') inside a tree it owns, matching one of its
 *       command filters, or inside a tree it contributes to other than that tree's status topic.
 * </ul>
 *
 * <p>A filter lies inside a tree when it equals the tree or continues it after a '/': then every
 * topic it can match lies in that tree.
 */
public final class TreeRule {

  private static final String LEVEL = "/";
  private static final String SINGLE_LEVEL = "+";
  private static final String MULTI_LEVEL = "#";
  private static final String SYSTEM_PREFIX = "$";

  private TreeRule() {}

  /** True when {@code login} may listen on {@code filter}. */
  public static boolean mayListen(LoginRecord login, String filter) {
    if (filter == null || filter.isEmpty() || filter.startsWith(SYSTEM_PREFIX)) {
      return false;
    }
    for (String tree : login.owns()) {
      if (inside(tree, filter)) {
        return true;
      }
    }
    for (String tree : login.reads()) {
      if (inside(tree, filter)) {
        return true;
      }
    }
    for (ContributeEntry contribute : login.contributes()) {
      if (filter.equals(contribute.statusTopic())) {
        return true;
      }
    }
    return false;
  }

  /** True when {@code login} may send to {@code topic}. */
  public static boolean maySend(LoginRecord login, String topic) {
    if (topic == null
        || topic.isEmpty()
        || topic.contains(SINGLE_LEVEL)
        || topic.contains(MULTI_LEVEL)
        || topic.startsWith(SYSTEM_PREFIX)) {
      return false;
    }
    for (String tree : login.owns()) {
      if (inside(tree, topic)) {
        return true;
      }
    }
    for (CommandEntry command : login.commands()) {
      for (String filter : command.topics()) {
        if (matches(filter, topic)) {
          return true;
        }
      }
    }
    for (ContributeEntry contribute : login.contributes()) {
      if (inside(contribute.tree(), topic) && !topic.equals(contribute.statusTopic())) {
        return true;
      }
    }
    return false;
  }

  /** {@code x} is {@code tree} itself or lies under it. */
  static boolean inside(String tree, String x) {
    return x.equals(tree) || x.startsWith(tree + LEVEL);
  }

  /**
   * MQTT topic matching: '+' matches exactly one level, a final '#' matches any number of levels,
   * including none (so "a/#" matches "a").
   */
  static boolean matches(String filter, String topic) {
    String[] f = filter.split(LEVEL, -1);
    String[] t = topic.split(LEVEL, -1);
    for (int i = 0; i < f.length; i++) {
      if (f[i].equals(MULTI_LEVEL)) {
        return i == f.length - 1 && t.length >= i;
      }
      if (i >= t.length) {
        return false;
      }
      if (!f[i].equals(SINGLE_LEVEL) && !f[i].equals(t[i])) {
        return false;
      }
    }
    return f.length == t.length;
  }
}
