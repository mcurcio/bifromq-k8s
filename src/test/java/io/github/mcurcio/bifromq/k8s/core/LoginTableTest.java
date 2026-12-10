package io.github.mcurcio.bifromq.k8s.core;

import static io.github.mcurcio.bifromq.k8s.core.Specs.allow;
import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static io.github.mcurcio.bifromq.k8s.core.Specs.passwordHash;
import static io.github.mcurcio.bifromq.k8s.core.Specs.stamp;
import static io.github.mcurcio.bifromq.k8s.core.Specs.with;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LoginTableTest {

  private static final Instant T0 = Instant.parse("2026-12-03T12:00:00Z");

  private MutableClock clock;
  private LoginTable table;

  @BeforeEach
  void setUp() {
    clock = new MutableClock(T0);
    table = new LoginTable(clock);
  }

  private static Map<String, Map<String, Object>> objects(String... clientIds) {
    Map<String, Map<String, Object>> out = new LinkedHashMap<>();
    for (String c : clientIds) {
      out.put("mqtt/" + c, login(c));
    }
    return out;
  }

  private Instant at(long seconds) {
    return T0.plusSeconds(seconds);
  }

  // ---- first read --------------------------------------------------------------------------

  @Test
  void emptyAndNotReadBeforeTheFirstRead() {
    assertEquals(LoginTable.State.NOT_READ, table.state());
    assertFalse(table.firstReadDone());
    assertEquals(Optional.empty(), table.lookup("a"));
    assertEquals(Optional.empty(), table.lastConfirmed());
    assertEquals(Optional.empty(), table.age());
  }

  @Test
  void watchEventsBeforeTheFirstReadAreIgnored() {
    table.upsert("mqtt/a", login("a"));
    table.confirm(at(0));
    table.markStale();
    assertEquals(LoginTable.State.NOT_READ, table.state());
    assertEquals(Optional.empty(), table.lookup("a"));
  }

  @Test
  void firstReadConfirmsAndFills() {
    table.replaceAll(objects("a", "b"), at(0));
    assertEquals(LoginTable.State.CONFIRMED, table.state());
    assertTrue(table.firstReadDone());
    assertEquals("a", table.lookup("a").orElseThrow().clientId());
    assertEquals(2, table.size());
    assertEquals(Optional.of(at(0)), table.lastConfirmed());
    clock.advance(Duration.ofSeconds(42));
    assertEquals(Optional.of(Duration.ofSeconds(42)), table.age());
  }

  @Test
  void watchEventsChangeTheTable() {
    table.replaceAll(objects("a"), at(0));
    table.upsert("mqtt/b", login("b"));
    assertTrue(table.lookup("b").isPresent());
    table.upsert("mqtt/b", with(login("b"), "passwordHash", passwordHash("new")));
    assertEquals(stamp("new"), table.lookup("b").orElseThrow().sessionStamp());
    table.remove("mqtt/b");
    assertEquals(Optional.empty(), table.lookup("b"));
  }

  @Test
  void bookmarkConfirms() {
    table.replaceAll(objects("a"), at(0));
    table.confirm(at(30));
    assertEquals(Optional.of(at(30)), table.lastConfirmed());
  }

  // ---- invalid and conflicting -------------------------------------------------------------

  @Test
  void invalidObjectGivesNoRightsAndIsCounted() {
    Map<String, Map<String, Object>> read = objects("a");
    read.put("mqtt/bad", with(login("bad"), "acl", List.of(allow("a#", "publish"))));
    table.replaceAll(read, at(0));
    assertEquals(Optional.empty(), table.lookup("bad"));
    assertEquals(Set.of("mqtt/bad"), table.invalidObjects());
    assertTrue(table.lookup("a").isPresent());
  }

  @Test
  void objectTurningInvalidLosesItsRights() {
    table.replaceAll(objects("a", "b", "c", "d"), at(0));
    table.upsert("mqtt/a", with(login("a"), "acl", "x"));
    assertEquals(Optional.empty(), table.lookup("a"));
    assertEquals(Set.of("mqtt/a"), table.invalidObjects());
  }

  @Test
  void everyObjectClaimingOneClientIdGivesNoRights() {
    Map<String, Map<String, Object>> read = objects("a", "b");
    read.put("mqtt/a-copy", login("a"));
    table.replaceAll(read, at(0));
    assertEquals(Optional.empty(), table.lookup("a"));
    assertEquals(Set.of("mqtt/a", "mqtt/a-copy"), table.conflictingObjects());
    assertTrue(table.lookup("b").isPresent());
  }

  @Test
  void conflictEndsWhenOneClaimGoes() {
    Map<String, Map<String, Object>> read = objects("a", "b", "c", "d", "e");
    read.put("mqtt/a-copy", login("a"));
    table.replaceAll(read, at(0));
    table.remove("mqtt/a-copy");
    assertTrue(table.lookup("a").isPresent());
    assertEquals(Set.of(), table.conflictingObjects());
  }

  @Test
  void invalidObjectDoesNotConflict() {
    Map<String, Map<String, Object>> read = objects("a");
    read.put("mqtt/a-bad", with(login("a"), "acl", List.of(allow("+a", "publish"))));
    table.replaceAll(read, at(0));
    assertTrue(table.lookup("a").isPresent());
    assertEquals(Set.of("mqtt/a-bad"), table.invalidObjects());
    assertEquals(Set.of(), table.conflictingObjects());
  }

  @Test
  void problemsNameTheReasonOrTheOtherClaims() {
    Map<String, Map<String, Object>> read = objects("a", "b");
    read.put("mqtt/a-copy", login("a"));
    read.put("mqtt/bad", with(login("bad"), "acl", "x"));
    table.replaceAll(read, at(0));
    assertEquals(
        Map.of(
            "mqtt/a", "its clientId is also claimed by mqtt/a-copy",
            "mqtt/a-copy", "its clientId is also claimed by mqtt/a",
            "mqtt/bad", "acl is not a list"),
        table.problems());
  }

  // ---- stale -------------------------------------------------------------------------------

  @Test
  void staleKeepsTheTable() {
    table.replaceAll(objects("a", "b"), at(0));
    table.markStale();
    assertEquals(LoginTable.State.STALE, table.state());
    assertTrue(table.firstReadDone());
    assertTrue(table.lookup("a").isPresent());
    assertEquals(2, table.size());
    assertEquals(Optional.of(at(0)), table.lastConfirmed());
  }

  @Test
  void aNewFullReadConfirmsAStaleTable() {
    table.replaceAll(objects("a", "b"), at(0));
    table.markStale();
    table.replaceAll(objects("a", "b", "c"), at(10));
    assertEquals(LoginTable.State.CONFIRMED, table.state());
    assertTrue(table.lookup("c").isPresent());
    assertEquals(Optional.of(at(10)), table.lastConfirmed());
  }

  // ---- removal fails closed --------------------------------------------------------------

  @Test
  void everyRemovalAppliesAtOnce() {
    table.replaceAll(objects("a", "b", "c", "d"), at(0));
    for (String c : List.of("a", "b", "c", "d")) {
      table.remove("mqtt/" + c);
    }
    assertEquals(0, table.size());
    assertEquals(Optional.empty(), table.lookup("d"));
  }

  @Test
  void aFullReadLosingEveryLoginEmptiesTheTable() {
    table.replaceAll(objects("a", "b", "c", "d"), at(0));
    table.markStale();
    table.replaceAll(objects(), at(100));
    assertEquals(0, table.size());
    assertEquals(LoginTable.State.CONFIRMED, table.state());
  }

  @Test
  void aConflictRemovesTheLogin() {
    table.replaceAll(objects("a", "b"), at(0));
    table.upsert("mqtt/b-copy", login("b"));
    assertEquals(Set.of("mqtt/b", "mqtt/b-copy"), table.conflictingObjects());
    assertEquals(Optional.empty(), table.lookup("b"));
  }
}
