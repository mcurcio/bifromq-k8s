package io.github.mcurcio.bifromq.k8s.core;

import static io.github.mcurcio.bifromq.k8s.core.Specs.command;
import static io.github.mcurcio.bifromq.k8s.core.Specs.contribute;
import static io.github.mcurcio.bifromq.k8s.core.Specs.contributeAnyNode;
import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TreeRuleTest {

  private static LoginRecord lamp() {
    Map<String, Object> spec = login("lamp");
    spec.put("owns", List.of("lamp"));
    spec.put("reads", List.of("camera/events"));
    spec.put("commands", List.of(command("bridge", "bridge/+/set", "bridge/scene/#")));
    spec.put("contributes", List.of(contribute("hub", "hub/status")));
    return Specs.record(spec);
  }

  @Test
  void listenInsideOwnedTree() {
    assertTrue(TreeRule.mayListen(lamp(), "lamp"));
    assertTrue(TreeRule.mayListen(lamp(), "lamp/#"));
    assertTrue(TreeRule.mayListen(lamp(), "lamp/+/state"));
    assertTrue(TreeRule.mayListen(lamp(), "lamp/a/b"));
  }

  @Test
  void listenRefusesSiblingPrefix() {
    assertFalse(TreeRule.mayListen(lamp(), "lampx/#"));
    assertFalse(TreeRule.mayListen(lamp(), "lampx"));
    assertFalse(TreeRule.mayListen(lamp(), "camera/eventsx"));
  }

  @Test
  void listenInsideReadTree() {
    assertTrue(TreeRule.mayListen(lamp(), "camera/events"));
    assertTrue(TreeRule.mayListen(lamp(), "camera/events/#"));
    assertFalse(TreeRule.mayListen(lamp(), "camera/#"));
    assertFalse(TreeRule.mayListen(lamp(), "camera/+"));
    assertFalse(TreeRule.mayListen(lamp(), "camera"));
  }

  @Test
  void listenRefusesWildcardsReachingOutside() {
    assertFalse(TreeRule.mayListen(lamp(), "#"));
    assertFalse(TreeRule.mayListen(lamp(), "+/#"));
    assertFalse(TreeRule.mayListen(lamp(), "+"));
    assertFalse(TreeRule.mayListen(lamp(), "lam+"));
  }

  @Test
  void listenRefusesDollarTopics() {
    assertFalse(TreeRule.mayListen(lamp(), "$share/g/lamp/#"));
    assertFalse(TreeRule.mayListen(lamp(), "$SYS/#"));
    assertFalse(TreeRule.mayListen(lamp(), "$SYS"));
  }

  @Test
  void listenRefusesDollarTopicsEvenWhereARecordWouldAllowThem() {
    // The validator never builds such a record (trees and status topics hold no '$'); the guard is
    // the rule's own, so it holds whatever record it is given.
    LoginRecord odd =
        new LoginRecord(
            "odd",
            PasswordHash.parse(Specs.passwordHash("x")),
            List.of("$SYS"),
            List.of("$share"),
            List.of(),
            List.of(new ContributeEntry("$q", "$q/status", true)));
    assertFalse(TreeRule.mayListen(odd, "$SYS"));
    assertFalse(TreeRule.mayListen(odd, "$SYS/#"));
    assertFalse(TreeRule.mayListen(odd, "$share/g/x"));
    assertFalse(TreeRule.mayListen(odd, "$q/status"));
  }

  @Test
  void listenOnContributedStatusTopicOnly() {
    assertTrue(TreeRule.mayListen(lamp(), "hub/status"));
    assertFalse(TreeRule.mayListen(lamp(), "hub/#"));
    assertFalse(TreeRule.mayListen(lamp(), "hub/status/#"));
    assertFalse(TreeRule.mayListen(lamp(), "hub/light/x/config"));
  }

  @Test
  void listenDoesNotFollowCommands() {
    assertFalse(TreeRule.mayListen(lamp(), "bridge/1/set"));
  }

  @Test
  void listenEmptyIsRefused() {
    assertFalse(TreeRule.mayListen(lamp(), ""));
    assertFalse(TreeRule.mayListen(lamp(), null));
  }

  @Test
  void sendInsideOwnedTree() {
    assertTrue(TreeRule.maySend(lamp(), "lamp"));
    assertTrue(TreeRule.maySend(lamp(), "lamp/a/b"));
    assertFalse(TreeRule.maySend(lamp(), "lampx/a"));
  }

  @Test
  void sendNeverToReadTree() {
    assertFalse(TreeRule.maySend(lamp(), "camera/events"));
    assertFalse(TreeRule.maySend(lamp(), "camera/events/x"));
  }

  @Test
  void sendMatchingCommandFilters() {
    assertTrue(TreeRule.maySend(lamp(), "bridge/kitchen/set"));
    assertFalse(TreeRule.maySend(lamp(), "bridge/kitchen/get"));
    assertFalse(TreeRule.maySend(lamp(), "bridge/a/b/set"));
    assertFalse(TreeRule.maySend(lamp(), "bridge/set"));
    // A final '#' also matches its parent level.
    assertTrue(TreeRule.maySend(lamp(), "bridge/scene"));
    assertTrue(TreeRule.maySend(lamp(), "bridge/scene/1/on"));
    assertFalse(TreeRule.maySend(lamp(), "bridge/scenex"));
    assertFalse(TreeRule.maySend(lamp(), "bridge"));
  }

  @Test
  void sendIntoContributedTreeUnderItsOwnNodeOnly() {
    // <tree>/<component>/<client id>/#: the Home Assistant discovery layout, node_id = client id.
    assertTrue(TreeRule.maySend(lamp(), "hub/light/lamp/config"));
    assertTrue(TreeRule.maySend(lamp(), "hub/light/lamp/main/config"));
    assertTrue(TreeRule.maySend(lamp(), "hub/sensor/lamp"));
    // Another node's entries, the tree itself, and topics too short to hold a node are refused.
    assertFalse(TreeRule.maySend(lamp(), "hub/light/heater/config"));
    assertFalse(TreeRule.maySend(lamp(), "hub/light/lampx/config"));
    assertFalse(TreeRule.maySend(lamp(), "hub/lamp/config"));
    assertFalse(TreeRule.maySend(lamp(), "hub/lamp"));
    assertFalse(TreeRule.maySend(lamp(), "hub/light"));
    assertFalse(TreeRule.maySend(lamp(), "hub"));
    assertFalse(TreeRule.maySend(lamp(), "hub/light/x/lamp/config"));
    assertFalse(TreeRule.maySend(lamp(), "hub/status"));
    assertFalse(TreeRule.maySend(lamp(), "hubx/light/lamp/config"));
  }

  @Test
  void ownNodeNeverSendsToTheStatusTopic() {
    Map<String, Object> spec = login("status");
    spec.put("contributes", List.of(contribute("hub", "hub/x/status")));
    LoginRecord r = Specs.record(spec);
    assertFalse(TreeRule.maySend(r, "hub/x/status"));
    assertTrue(TreeRule.maySend(r, "hub/x/status/config"));
  }

  @Test
  void ownNodeIsExactlyOneLevelEqualToTheClientId() {
    // Login "a" never reaches the node a login "a/b" would have: the level after the component
    // must equal the client id (a client id holds no '/', so no node contains another).
    Map<String, Object> spec = login("a");
    spec.put("contributes", List.of(contribute("hub", "hub/status")));
    LoginRecord a = Specs.record(spec);
    assertTrue(TreeRule.maySend(a, "hub/light/a/b/config"));
    assertFalse(TreeRule.maySend(a, "hub/light/ab/config"));
    assertFalse(TreeRule.maySend(a, "hub/light/b/a/config"));
    // The component level may not be empty.
    assertFalse(TreeRule.maySend(lamp(), "hub//lamp/config"));
    assertFalse(TreeRule.maySend(lamp(), "hub//lamp"));
  }

  @Test
  void anyNodeSendsAnywhereInTheTreeExceptStatus() {
    Map<String, Object> spec = login("bridge");
    spec.put("contributes", List.of(contributeAnyNode("hub", "hub/status")));
    LoginRecord bridge = Specs.record(spec);
    assertTrue(TreeRule.maySend(bridge, "hub/light/0x1234/config"));
    assertTrue(TreeRule.maySend(bridge, "hub/light/lamp/config"));
    assertTrue(TreeRule.maySend(bridge, "hub"));
    assertTrue(TreeRule.maySend(bridge, "hub/status/x"));
    assertFalse(TreeRule.maySend(bridge, "hub/status"));
    assertFalse(TreeRule.maySend(bridge, "hubx/a"));
    assertTrue(TreeRule.mayListen(bridge, "hub/status"));
    assertFalse(TreeRule.mayListen(bridge, "hub/#"));
  }

  @Test
  void sendRefusesWildcardsAndDollar() {
    assertFalse(TreeRule.maySend(lamp(), "lamp/+"));
    assertFalse(TreeRule.maySend(lamp(), "lamp/#"));
    assertFalse(TreeRule.maySend(lamp(), "lamp/a+b"));
    assertFalse(TreeRule.maySend(lamp(), "$SYS/lamp"));
    assertFalse(TreeRule.maySend(lamp(), ""));
    assertFalse(TreeRule.maySend(lamp(), null));
  }

  @Test
  void noRightsGrantsNothing() {
    LoginRecord bare = Specs.record(login("bare"));
    assertFalse(TreeRule.mayListen(bare, "bare/#"));
    assertFalse(TreeRule.maySend(bare, "bare"));
  }

  @Test
  void mqttMatching() {
    assertTrue(TreeRule.matches("a/+/c", "a/b/c"));
    assertTrue(TreeRule.matches("a/+", "a/"));
    assertFalse(TreeRule.matches("a/+", "a"));
    assertTrue(TreeRule.matches("a/#", "a"));
    assertTrue(TreeRule.matches("a/#", "a/"));
    assertFalse(TreeRule.matches("a/b", "a/b/c"));
    assertFalse(TreeRule.matches("a/b/c", "a/b"));
  }
}
