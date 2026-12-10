package io.github.mcurcio.bifromq.k8s.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class PasswordHashTest {

  private static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void matchesOnlyItsPassword() {
    PasswordHash hash = PasswordHash.parse(Specs.passwordHash("secret"));
    assertTrue(hash.matches(utf8("secret")));
    assertFalse(hash.matches(utf8("secret ")));
    assertFalse(hash.matches(utf8("")));
  }

  @Test
  void theSessionStampFollowsThePasswordAndIsNotTheHash() {
    PasswordHash a = PasswordHash.parse(Specs.passwordHash("one"));
    assertEquals(a.sessionStamp(), PasswordHash.parse(Specs.passwordHash("one")).sessionStamp());
    assertNotEquals(a.sessionStamp(), PasswordHash.parse(Specs.passwordHash("two")).sessionStamp());
    assertTrue(a.sessionStamp().matches("[0-9a-f]{64}"));
    assertFalse(a.value().contains(a.sessionStamp()));
  }

  @Test
  void onlySha256IsAccepted() {
    assertEquals(PasswordHash.LENGTH, Specs.passwordHash("x").length());
    assertThrows(IllegalArgumentException.class, () -> PasswordHash.parse(Specs.sha256("x")));
    assertThrows(IllegalArgumentException.class, () -> PasswordHash.parse("sha512:" + "a".repeat(128)));
    assertThrows(IllegalArgumentException.class, () -> PasswordHash.parse(null));
  }

  @Test
  void neverPrintsTheHash() {
    PasswordHash hash = PasswordHash.parse(Specs.passwordHash("x"));
    assertFalse(hash.toString().contains(Specs.sha256("x")));
  }
}
