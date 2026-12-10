package io.github.mcurcio.bifromq.k8s.core;

/**
 * The tree rule: what one login may listen to and send to, from its own trees alone.
 *
 * <ul>
 *   <li>Listen: a filter that lies inside a tree it owns or reads, or that equals the status topic
 *       of a tree it contributes to. Nothing starting with '$' ($share, $SYS).
 *   <li>Send: a plain topic (no '+', '#' or leading '$') inside a tree it owns, matching one of its
 *       command filters, or, in a tree it contributes to and other than that tree's status topic,
 *       under its own node: {@code <tree>/<component>/<client id>} or below it (the Home Assistant
 *       discovery layout {@code <prefix>/<component>/<node_id>/...}). An entry with {@code anyNode}
 *       allows anywhere inside the tree instead.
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
      if (!topic.equals(contribute.statusTopic())
          && (contribute.anyNode()
              ? inside(contribute.tree(), topic)
              : underOwnNode(contribute.tree(), login.clientId(), topic))) {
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
   * {@code topic} is {@code <tree>/<component>/<clientId>} or lies under it, for any one non-empty
   * {@code component} level (the filter {@code <tree>/+/<clientId>/#}). The node is exactly one
   * level that equals the client id (a client id holds no '/'), so one login's node never contains
   * another's. Compared literally, never built into a filter, so no character of the client id
   * can act as a wildcard.
   */
  static boolean underOwnNode(String tree, String clientId, String topic) {
    String treePrefix = tree + LEVEL;
    if (!topic.startsWith(treePrefix)) {
      return false;
    }
    String[] levels = topic.substring(treePrefix.length()).split(LEVEL, -1);
    return levels.length >= 2 && !levels[0].isEmpty() && levels[1].equals(clientId);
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
