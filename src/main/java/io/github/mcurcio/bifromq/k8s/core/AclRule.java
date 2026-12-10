package io.github.mcurcio.bifromq.k8s.core;

import io.github.mcurcio.bifromq.k8s.core.AclEntry.Action;
import io.github.mcurcio.bifromq.k8s.core.AclEntry.Effect;
import java.util.function.Predicate;

/**
 * The ACL rule: what one login may publish and subscribe to, from its {@code acl} entries alone.
 * Deny wins, and the order of the entries does not matter.
 *
 * <ul>
 *   <li>Publish to topic T: some {@code allow} entry naming {@code publish} has a filter that
 *       matches T, and no {@code deny} entry naming {@code publish} has one that matches T.
 *   <li>Subscribe to filter F: F is covered by (a subset of) the filter of some {@code allow}
 *       entry naming {@code subscribe}, and no {@code deny} entry naming {@code subscribe} has a
 *       filter that shares a topic with F.
 * </ul>
 *
 * <p>Matching is {@link TopicFilters}'s. A malformed topic or filter is never allowed.
 */
public final class AclRule {

  private AclRule() {}

  /** True when {@code login} may publish to {@code topic}. */
  public static boolean mayPublish(LoginRecord login, String topic) {
    if (!TopicFilters.isTopic(topic)) {
      return false;
    }
    Predicate<String> matchesTopic = f -> TopicFilters.matches(f, topic);
    return decide(login, Action.PUBLISH, matchesTopic, matchesTopic);
  }

  /** True when {@code login} may subscribe to {@code filter}. */
  public static boolean maySubscribe(LoginRecord login, String filter) {
    if (!TopicFilters.isFilter(filter)) {
      return false;
    }
    return decide(
        login,
        Action.SUBSCRIBE,
        f -> TopicFilters.covers(f, filter),
        f -> TopicFilters.intersects(f, filter));
  }

  private static boolean decide(
      LoginRecord login, Action action, Predicate<String> allows, Predicate<String> denies) {
    boolean allowed = false;
    for (AclEntry entry : login.acl()) {
      if (!entry.actions().contains(action)) {
        continue;
      }
      if (entry.effect() == Effect.DENY) {
        if (denies.test(entry.filter())) {
          return false;
        }
      } else if (!allowed && allows.test(entry.filter())) {
        allowed = true;
      }
    }
    return allowed;
  }
}
