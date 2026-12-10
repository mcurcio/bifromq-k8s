package io.github.mcurcio.bifromq.k8s.core;

import static io.github.mcurcio.bifromq.k8s.core.Specs.allow;
import static io.github.mcurcio.bifromq.k8s.core.Specs.deny;
import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static io.github.mcurcio.bifromq.k8s.core.Specs.withAcl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AclRuleTest {

  @SafeVarargs
  private static LoginRecord acl(Map<String, Object>... entries) {
    return Specs.record(withAcl(login("c"), entries));
  }

  @Test
  void noEntriesNoRights() {
    LoginRecord r = Specs.record(login("c"));
    assertFalse(AclRule.mayPublish(r, "a"));
    assertFalse(AclRule.maySubscribe(r, "a"));
    LoginRecord empty = acl();
    assertFalse(AclRule.mayPublish(empty, "a"));
    assertFalse(AclRule.maySubscribe(empty, "#"));
  }

  @Test
  void publishNeedsAMatchingAllow() {
    LoginRecord r = acl(allow("dev/+/state", "publish"));
    assertTrue(AclRule.mayPublish(r, "dev/lamp/state"));
    assertFalse(AclRule.mayPublish(r, "dev/lamp/state/x"));
    assertFalse(AclRule.mayPublish(r, "dev/state"));
  }

  @Test
  void subscribeNeedsACoveringAllow() {
    LoginRecord r = acl(allow("dev/#", "subscribe"));
    assertTrue(AclRule.maySubscribe(r, "dev/#"));
    assertTrue(AclRule.maySubscribe(r, "dev"));
    assertTrue(AclRule.maySubscribe(r, "dev/+/state"));
    assertFalse(AclRule.maySubscribe(r, "#"), "wider than the entry");
    assertFalse(AclRule.maySubscribe(r, "+/state"), "matches topics outside dev");
    assertFalse(AclRule.maySubscribe(r, "devx/#"));
  }

  @Test
  void aSubscribeFilterMustFitOneEntry() {
    // a/+ is the union of a/x and a/y only when nothing else exists: never assumed.
    LoginRecord r = acl(allow("a/x", "subscribe"), allow("a/y", "subscribe"));
    assertTrue(AclRule.maySubscribe(r, "a/x"));
    assertFalse(AclRule.maySubscribe(r, "a/+"));
  }

  @Test
  void actionsAreSeparate() {
    LoginRecord pub = acl(allow("t/#", "publish"));
    assertTrue(AclRule.mayPublish(pub, "t/x"));
    assertFalse(AclRule.maySubscribe(pub, "t/x"));
    LoginRecord sub = acl(allow("t/#", "subscribe"));
    assertFalse(AclRule.mayPublish(sub, "t/x"));
    assertTrue(AclRule.maySubscribe(sub, "t/x"));
    LoginRecord both = acl(allow("t/#", "publish", "subscribe"));
    assertTrue(AclRule.mayPublish(both, "t/x"));
    assertTrue(AclRule.maySubscribe(both, "t/x"));
  }

  @Test
  void denyWinsOnPublish() {
    LoginRecord r = acl(allow("disc/#", "publish"), deny("disc/status", "publish"));
    assertTrue(AclRule.mayPublish(r, "disc/light/x/config"));
    assertFalse(AclRule.mayPublish(r, "disc/status"));
    assertTrue(AclRule.mayPublish(r, "disc/status/x"), "the deny names one topic");
  }

  @Test
  void denyWinsWhateverTheOrder() {
    LoginRecord first = acl(deny("a/b", "publish"), allow("a/#", "publish"));
    LoginRecord last = acl(allow("a/#", "publish"), deny("a/b", "publish"));
    for (LoginRecord r : List.of(first, last)) {
      assertFalse(AclRule.mayPublish(r, "a/b"));
      assertTrue(AclRule.mayPublish(r, "a/c"));
    }
  }

  @Test
  void aSubscribeDenyRefusesEveryFilterItMeets() {
    LoginRecord r = acl(allow("#", "subscribe"), deny("home/private/#", "subscribe"));
    assertTrue(AclRule.maySubscribe(r, "home/public/#"));
    assertFalse(AclRule.maySubscribe(r, "home/private/x"));
    assertFalse(AclRule.maySubscribe(r, "home/#"), "would receive from the denied part");
    assertFalse(AclRule.maySubscribe(r, "+/private/+"));
    assertFalse(AclRule.maySubscribe(r, "#"));
    assertFalse(AclRule.maySubscribe(r, "home/private"), "'#' matches its parent level too");
    assertFalse(AclRule.maySubscribe(r, "home/+"), "matches home/private");
    assertTrue(AclRule.maySubscribe(r, "work/+"));
  }

  @Test
  void aDenyOnlyAffectsItsActions() {
    LoginRecord r = acl(allow("a/#", "publish", "subscribe"), deny("a/b", "subscribe"));
    assertTrue(AclRule.mayPublish(r, "a/b"));
    assertFalse(AclRule.maySubscribe(r, "a/b"));
    assertFalse(AclRule.maySubscribe(r, "a/#"));
    assertTrue(AclRule.maySubscribe(r, "a/c"));
  }

  @Test
  void aDenyAloneGrantsNothing() {
    LoginRecord r = acl(deny("a", "publish", "subscribe"));
    assertFalse(AclRule.mayPublish(r, "b"));
    assertFalse(AclRule.maySubscribe(r, "b"));
  }

  @Test
  void wildcardFirstLevelsNeverReachDollarTopics() {
    LoginRecord r = acl(allow("#", "publish", "subscribe"), allow("+/x", "publish", "subscribe"));
    assertTrue(AclRule.mayPublish(r, "a/x"));
    assertFalse(AclRule.mayPublish(r, "$SYS/x"));
    assertFalse(AclRule.mayPublish(r, "$x"));
    assertFalse(AclRule.maySubscribe(r, "$SYS/#"));
    assertTrue(AclRule.maySubscribe(r, "#"));
  }

  @Test
  void aSharedSubscriptionIsDecidedOnItsFilter() {
    LoginRecord r = acl(allow("home/#", "subscribe"), deny("home/secret/#", "subscribe"));
    for (String prefix : List.of("$share/g/", "$oshare/g/")) {
      assertTrue(AclRule.maySubscribe(r, prefix + "home/public/#"), prefix);
      assertFalse(AclRule.maySubscribe(r, prefix + "home/secret/#"), prefix + ": deny wins");
      assertFalse(AclRule.maySubscribe(r, prefix + "home/secret/x"), prefix + ": deny wins");
      assertFalse(AclRule.maySubscribe(r, prefix + "home/#"), prefix + ": meets the deny");
      assertFalse(AclRule.maySubscribe(r, prefix + "work/#"), prefix + ": no allow covers it");
    }
  }

  @Test
  void aSharedSubscriptionIsNotADollarTopic() {
    LoginRecord r = acl(allow("#", "subscribe"));
    assertTrue(AclRule.maySubscribe(r, "$share/g/a"), "receives from a, which '#' covers");
    assertFalse(AclRule.maySubscribe(r, "$share/g/$SYS/#"), "still a '$' filter after the group");
  }

  @Test
  void anEntryNamingTheSharePrefixGrantsNoSharedSubscription() {
    // The group is not part of the filter, so this entry's filter covers no subscription's.
    LoginRecord r = acl(allow("$share/+/home/#", "subscribe"));
    assertFalse(AclRule.maySubscribe(r, "$share/g/home/x"));
    assertFalse(AclRule.maySubscribe(r, "home/x"));
  }

  @Test
  void malformedSharedSubscriptionsAreNeverAllowed() {
    LoginRecord r = acl(allow("#", "subscribe"));
    for (String s : List.of("$share/", "$share/g", "$share//a", "$share/g/", "$share/g+/a", "$share/#/a", "$share/g/a#", "$oshare/g")) {
      assertFalse(AclRule.maySubscribe(r, s), s);
    }
  }

  @Test
  void dollarTopicsNeedAnEntryThatNamesThem() {
    LoginRecord r = acl(allow("$SYS/broker/#", "subscribe"), allow("$app/out", "publish"));
    assertTrue(AclRule.maySubscribe(r, "$SYS/broker/+"));
    assertFalse(AclRule.maySubscribe(r, "$SYS/#"));
    assertTrue(AclRule.mayPublish(r, "$app/out"));
  }

  @Test
  void aWildcardDenyDoesNotReachDollarTopics() {
    LoginRecord r = acl(allow("$SYS/#", "subscribe"), deny("#", "subscribe"));
    assertTrue(AclRule.maySubscribe(r, "$SYS/x"), "'#' never meets a '$' filter");
    assertFalse(AclRule.maySubscribe(r, "a"), "and nothing else is allowed");
  }

  @Test
  void malformedTopicsAndFiltersAreNeverAllowed() {
    LoginRecord r = acl(allow("#", "publish", "subscribe"));
    for (String topic : new String[] {null, "", "a/+", "a/#", "#", "a\0"}) {
      assertFalse(AclRule.mayPublish(r, topic), String.valueOf(topic));
    }
    for (String filter : new String[] {null, "", "a#", "a/#/b", "+a", "a\0"}) {
      assertFalse(AclRule.maySubscribe(r, filter), String.valueOf(filter));
    }
  }

  @Test
  void emptyLevelsAreLevels() {
    LoginRecord r = acl(allow("/+", "publish", "subscribe"));
    assertTrue(AclRule.mayPublish(r, "/a"));
    assertFalse(AclRule.mayPublish(r, "a"));
    assertFalse(AclRule.mayPublish(r, "//a"));
    assertTrue(AclRule.maySubscribe(r, "/a"));
    assertFalse(AclRule.maySubscribe(r, "/#"));
  }

  @Test
  void theMostEntriesAreAllRead() {
    List<Map<String, Object>> entries = new ArrayList<>();
    for (int i = 0; i < LoginValidator.MAX_ACL - 1; i++) {
      entries.add(allow("t" + i + "/#", "publish"));
    }
    entries.add(deny("t0/x", "publish"));
    LoginRecord r = Specs.record(Specs.with(login("c"), "acl", entries));
    assertEquals(LoginValidator.MAX_ACL, r.acl().size());
    assertTrue(AclRule.mayPublish(r, "t62/y"));
    assertFalse(AclRule.mayPublish(r, "t0/x"));
    assertTrue(AclRule.mayPublish(r, "t0/y"));
  }

  @Test
  void aLongFilterAtTheBound() {
    String filter = String.join("/", Collections.nCopies(128, "a"));
    assertEquals(255, filter.length());
    LoginRecord r = acl(allow(filter + "/", "publish"));
    assertTrue(AclRule.mayPublish(r, filter + "/"));
  }
}
