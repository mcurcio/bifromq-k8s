package io.github.mcurcio.bifromq.kubernetesauth.core;

import static io.github.mcurcio.bifromq.kubernetesauth.core.Specs.fingerprint;
import static io.github.mcurcio.bifromq.kubernetesauth.core.Specs.login;
import static io.github.mcurcio.bifromq.kubernetesauth.core.Specs.with;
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
    table.upsert("mqtt/a", login("a"), at(0));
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
  void firstReadHasNoHold() {
    // A first read that is far smaller than nothing: nothing to hold, everything as read.
    table.replaceAll(Map.of(), at(0));
    assertEquals(0, table.size());
    assertEquals(Set.of(), table.heldRemovals());
  }

  @Test
  void watchEventsChangeTheTable() {
    table.replaceAll(objects("a"), at(0));
    table.upsert("mqtt/b", login("b"), at(1));
    assertTrue(table.lookup("b").isPresent());
    table.upsert("mqtt/b", with(login("b"), "fingerprint", fingerprint("2")), at(2));
    assertEquals(fingerprint("2"), table.lookup("b").orElseThrow().fingerprint());
    table.remove("mqtt/b", at(3));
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
    read.put("mqtt/bad", with(login("bad"), "owns", List.of("#")));
    table.replaceAll(read, at(0));
    assertEquals(Optional.empty(), table.lookup("bad"));
    assertEquals(Set.of("mqtt/bad"), table.invalidObjects());
    assertTrue(table.lookup("a").isPresent());
  }

  @Test
  void objectTurningInvalidLosesItsRights() {
    table.replaceAll(objects("a", "b", "c", "d"), at(0));
    table.upsert("mqtt/a", with(login("a"), "acl", "x"), at(1));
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
    table.remove("mqtt/a-copy", at(1));
    assertTrue(table.lookup("a").isPresent());
    assertEquals(Set.of(), table.conflictingObjects());
  }

  @Test
  void invalidObjectDoesNotConflict() {
    Map<String, Map<String, Object>> read = objects("a");
    read.put("mqtt/a-bad", with(login("a"), "owns", List.of("+")));
    table.replaceAll(read, at(0));
    assertTrue(table.lookup("a").isPresent());
    assertEquals(Set.of("mqtt/a-bad"), table.invalidObjects());
    assertEquals(Set.of(), table.conflictingObjects());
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

  // ---- mass-removal hold -------------------------------------------------------------------

  @Test
  void holdConstants() {
    assertEquals(Duration.ofSeconds(60), LoginTable.HOLD_WINDOW);
    assertEquals(2, LoginTable.HOLD_MIN_REMOVALS);
    assertEquals(0.5, LoginTable.HOLD_SHARE);
  }

  @Test
  void aSingleRemovalIsNotHeld() {
    table.replaceAll(objects("a", "b", "c", "d"), at(0));
    table.remove("mqtt/a", at(100));
    assertEquals(Optional.empty(), table.lookup("a"));
    assertEquals(Set.of(), table.heldRemovals());
  }

  @Test
  void removalsReachingTheShareAreHeld() {
    // 6 logins: threshold max(2, ceil(3)) = 3. The 1st and 2nd go, the 3rd and later are held.
    table.replaceAll(objects("a", "b", "c", "d", "e", "f"), at(0));
    table.remove("mqtt/a", at(100));
    table.remove("mqtt/b", at(110));
    table.remove("mqtt/c", at(120));
    table.remove("mqtt/d", at(130));
    assertEquals(Optional.empty(), table.lookup("a"));
    assertEquals(Optional.empty(), table.lookup("b"));
    assertTrue(table.lookup("c").isPresent());
    assertTrue(table.lookup("d").isPresent());
    assertEquals(Set.of("c", "d"), table.heldRemovals());
    assertEquals(6 - 2, table.size());
  }

  @Test
  void theMinimumIsTwo() {
    // 2 logins: ceil(0.5 × 2) = 1, so the minimum 2 applies: the 2nd removal is held.
    table.replaceAll(objects("a", "b"), at(0));
    table.remove("mqtt/a", at(100));
    table.remove("mqtt/b", at(101));
    assertEquals(Optional.empty(), table.lookup("a"));
    assertTrue(table.lookup("b").isPresent());
    assertEquals(Set.of("b"), table.heldRemovals());
  }

  @Test
  void removalsSpreadBeyondTheWindowAreNotHeld() {
    table.replaceAll(objects("a", "b", "c", "d"), at(0));
    // threshold max(2, ceil(2)) = 2: one removal per window passes.
    table.remove("mqtt/a", at(100));
    table.remove("mqtt/b", at(161));
    table.remove("mqtt/c", at(222));
    assertEquals(Set.of(), table.heldRemovals());
    assertEquals(1, table.size());
  }

  @Test
  void theThresholdUsesTheSizeAtTheWindowStart() {
    // 10 logins; 2 added 30 s before the removals still count as 10 at the window's start.
    table.replaceAll(objects("a", "b", "c", "d", "e", "f", "g", "h", "i", "j"), at(0));
    table.upsert("mqtt/k", login("k"), at(100));
    table.upsert("mqtt/l", login("l"), at(100));
    // Window start 140 - 60 = 80: size 10, threshold 5.
    for (String c : List.of("a", "b", "c", "d")) {
      table.remove("mqtt/" + c, at(140));
    }
    assertEquals(Set.of(), table.heldRemovals());
    table.remove("mqtt/e", at(140));
    assertEquals(Set.of("e"), table.heldRemovals());
  }

  @Test
  void aFullReadLosingMostLoginsIsHeld() {
    table.replaceAll(objects("a", "b", "c", "d"), at(0));
    table.markStale();
    table.replaceAll(objects(), at(100));
    // threshold 2: the first (in client-id order) goes, the rest are held.
    assertEquals(Optional.empty(), table.lookup("a"));
    assertEquals(Set.of("b", "c", "d"), table.heldRemovals());
    assertEquals(LoginTable.State.CONFIRMED, table.state());
  }

  @Test
  void heldLoginsKeepTheirLastRecord() {
    table.replaceAll(objects("a", "b"), at(0));
    table.remove("mqtt/a", at(1));
    table.upsert("mqtt/b", with(login("b"), "owns", List.of("#")), at(2));
    LoginRecord b = table.lookup("b").orElseThrow();
    assertEquals(List.of(), b.owns());
    assertEquals(Set.of("b"), table.heldRemovals());
    assertEquals(Set.of("mqtt/b"), table.invalidObjects());
  }

  @Test
  void aHoldEndsWhenTheObjectComesBack() {
    table.replaceAll(objects("a", "b"), at(0));
    table.remove("mqtt/a", at(1));
    table.remove("mqtt/b", at(2));
    assertEquals(Set.of("b"), table.heldRemovals());
    table.upsert("mqtt/b2", with(login("b"), "fingerprint", fingerprint("rotated")), at(500));
    assertEquals(Set.of(), table.heldRemovals());
    assertEquals(fingerprint("rotated"), table.lookup("b").orElseThrow().fingerprint());
  }

  @Test
  void aHoldOutlivesTheWindow() {
    table.replaceAll(objects("a", "b"), at(0));
    table.remove("mqtt/a", at(1));
    table.remove("mqtt/b", at(2));
    table.upsert("mqtt/c", login("c"), at(1000));
    table.replaceAll(objects("c"), at(2000));
    assertTrue(table.lookup("b").isPresent());
    assertEquals(Set.of("b"), table.heldRemovals());
  }

  @Test
  void aConflictCountsAsRemoval() {
    table.replaceAll(objects("a", "b"), at(0));
    table.remove("mqtt/a", at(1));
    table.upsert("mqtt/b-copy", login("b"), at(2));
    // b is now conflicting: its leaving is the 2nd in the window, so it is held.
    assertEquals(Set.of("mqtt/b", "mqtt/b-copy"), table.conflictingObjects());
    assertTrue(table.lookup("b").isPresent());
    assertEquals(Set.of("b"), table.heldRemovals());
  }
}
