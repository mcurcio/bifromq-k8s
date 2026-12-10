package io.github.mcurcio.bifromq.k8s.core;

import static io.github.mcurcio.bifromq.k8s.core.Specs.allow;
import static io.github.mcurcio.bifromq.k8s.core.Specs.deny;
import static io.github.mcurcio.bifromq.k8s.core.Specs.entry;
import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static io.github.mcurcio.bifromq.k8s.core.Specs.with;
import static io.github.mcurcio.bifromq.k8s.core.Specs.withAcl;
import static io.github.mcurcio.bifromq.k8s.core.Specs.without;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import io.github.mcurcio.bifromq.k8s.core.AclEntry.Action;
import io.github.mcurcio.bifromq.k8s.core.AclEntry.Effect;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LoginValidatorTest {

  private static void valid(Map<String, Object> spec) {
    assertInstanceOf(Validation.Valid.class, LoginValidator.validate(spec), String.valueOf(spec));
  }

  private static void invalid(Map<String, Object> spec) {
    assertInstanceOf(Validation.Invalid.class, LoginValidator.validate(spec), String.valueOf(spec));
  }

  @Test
  void fullSpecGivesTheRecord() {
    Map<String, Object> spec =
        withAcl(
            login("ctl"),
            allow("hub/#", "publish", "subscribe"),
            deny("hub/status", "publish"),
            allow("$SYS/broker/+", "subscribe"));
    LoginRecord r = Specs.record(spec);
    assertEquals("ctl", r.clientId());
    assertEquals(PasswordHash.parse(Specs.passwordHash("pw-ctl")), r.passwordHash());
    assertEquals(
        List.of(
            new AclEntry("hub/#", Set.of(Action.PUBLISH, Action.SUBSCRIBE), Effect.ALLOW),
            new AclEntry("hub/status", Set.of(Action.PUBLISH), Effect.DENY),
            new AclEntry("$SYS/broker/+", Set.of(Action.SUBSCRIBE), Effect.ALLOW)),
        r.acl());
  }

  @Test
  void missingOrEmptyAclIsNoRights() {
    assertEquals(List.of(), Specs.record(login("bare")).acl());
    assertEquals(List.of(), Specs.record(withAcl(login("bare"))).acl());
  }

  @Test
  void nullSpecIsInvalid() {
    invalid(null);
  }

  @Test
  void eachRequiredFieldIsRequired() {
    for (String field : LoginValidator.REQUIRED_FIELDS) {
      invalid(without(login("a"), field));
    }
  }

  @Test
  void unknownFieldIsInvalid() {
    invalid(with(login("a"), "rights", List.of("#")));
    invalid(withAcl(login("a"), with(allow("t", "publish"), "qos", 1)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "a\0", "a\tb", "a\n", "\u001f", "\u007f", "a\u0080", "\u009fb"})
  void badClientIds(String clientId) {
    invalid(with(login("a"), "clientId", clientId));
  }

  @Test
  void clientIdLengthBounds() {
    valid(with(login("a"), "clientId", "x".repeat(LoginValidator.CLIENT_ID_MAX_LENGTH)));
    invalid(with(login("a"), "clientId", "x".repeat(LoginValidator.CLIENT_ID_MAX_LENGTH + 1)));
    // Characters, not UTF-16 units: 128 emoji (256 units) is still within bounds.
    valid(with(login("a"), "clientId", "😀".repeat(LoginValidator.CLIENT_ID_MAX_LENGTH)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"kitchen$1", "dev/kitchen", "/", "a//b", "$x", "a+b", "a#", "a b", "\u00a0", "é"})
  void clientIdMayHoldAnythingPrintable(String clientId) {
    valid(with(login("a"), "clientId", clientId));
  }

  @Test
  void passwordHashIsSha256Hex() {
    valid(with(login("a"), "passwordHash", "sha256:" + "a".repeat(64)));
    for (String bad :
        List.of(
            "a".repeat(64),
            "sha256:" + "A".repeat(64),
            "sha256:" + "a".repeat(63),
            "sha256:" + "a".repeat(65),
            "sha256:" + "g".repeat(64),
            "sha256:" + "a".repeat(64) + "\n",
            "SHA256:" + "a".repeat(64),
            "sha512:" + "a".repeat(64),
            "sha512:" + "a".repeat(128),
            "bcrypt:" + "a".repeat(64))) {
      invalid(with(login("a"), "passwordHash", bad));
    }
    invalid(with(login("a"), "passwordHash", 7));
  }

  @Test
  void theOldFieldsAreUnknown() {
    invalid(with(login("a"), "passwordSha256", "a".repeat(64)));
    invalid(with(login("a"), "fingerprint", "a".repeat(64)));
    for (String field : List.of("owns", "reads", "commands", "contributes")) {
      invalid(with(login("a"), field, List.of()));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"#", "+", "a", "a/+/b/#", "/", "a//b", "$SYS/#", "+/#", "a b"})
  void wellFormedFilters(String filter) {
    valid(withAcl(login("a"), allow(filter, "subscribe")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "a#", "a/#/b", "#/a", "a+", "a/b+", "+a/b", "a\0b"})
  void malformedFilters(String filter) {
    invalid(withAcl(login("a"), allow(filter, "subscribe")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"$share/g/a", "$share/+/a/#", "$share/", "$oshare/g/a", "$oshare/#"})
  void sharedSubscriptionFiltersAreRefused(String filter) {
    invalid(withAcl(login("a"), allow(filter, "subscribe")));
    invalid(withAcl(login("a"), deny(filter, "subscribe")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"$share", "$shared/g", "a/$share/g", "$oshare"})
  void onlyTheSharePrefixesAreRefused(String filter) {
    valid(withAcl(login("a"), allow(filter, "subscribe")));
  }

  /** Reasons are logged, so one never quotes a value: it may be a hash, or forge a log line. */
  @Test
  void aReasonNeverQuotesAValue() {
    String value = "sha256:" + "ab".repeat(32) + "\nFAKE";
    Map<String, Object> ok = allow("t", "publish");
    List<Map<String, Object>> specs =
        List.of(
            with(login("a"), value, "x"),
            with(login("a"), "clientId", value),
            with(login("a"), "passwordHash", value),
            with(login("a"), "acl", value),
            with(login("a"), "acl", List.of(value)),
            with(login("a"), "acl", List.of(Map.of(7, value))),
            withAcl(login("a"), with(ok, value, "x")),
            withAcl(login("a"), with(ok, "filter", value + "#")),
            withAcl(login("a"), with(ok, "filter", "$share/g/" + value)),
            withAcl(login("a"), with(ok, "actions", value)),
            withAcl(login("a"), with(ok, "actions", List.of(value))),
            withAcl(login("a"), with(ok, "actions", List.of(value, value))),
            withAcl(login("a"), with(ok, "effect", value)));
    for (Map<String, Object> spec : specs) {
      String reason =
          assertInstanceOf(Validation.Invalid.class, LoginValidator.validate(spec), spec.toString()).reason();
      assertFalse(reason.contains("abab") || reason.contains("\n") || reason.contains("FAKE"), reason);
    }
  }

  @Test
  void filterLengthBounds() {
    valid(withAcl(login("a"), allow("x".repeat(LoginValidator.FILTER_MAX_LENGTH), "publish")));
    invalid(withAcl(login("a"), allow("x".repeat(LoginValidator.FILTER_MAX_LENGTH + 1), "publish")));
    // Characters, not UTF-16 units.
    valid(withAcl(login("a"), allow("😀".repeat(LoginValidator.FILTER_MAX_LENGTH), "publish")));
  }

  @Test
  void actions() {
    valid(withAcl(login("a"), allow("t", "publish", "subscribe")));
    invalid(withAcl(login("a"), allow("t")));
    invalid(withAcl(login("a"), allow("t", "publish", "publish")));
    for (String bad : List.of("Publish", "pub", "read", "unsubscribe", "")) {
      invalid(withAcl(login("a"), allow("t", bad)));
    }
    invalid(withAcl(login("a"), with(allow("t", "publish"), "actions", "publish")));
    invalid(withAcl(login("a"), with(allow("t", "publish"), "actions", Collections.singletonList(null))));
  }

  @Test
  void effects() {
    valid(withAcl(login("a"), entry("allow", "t", "publish")));
    valid(withAcl(login("a"), entry("deny", "t", "publish")));
    for (String bad : List.of("Allow", "permit", "", "grant")) {
      invalid(withAcl(login("a"), entry(bad, "t", "publish")));
    }
    invalid(withAcl(login("a"), with(allow("t", "publish"), "effect", true)));
  }

  @Test
  void everyEntryFieldIsRequired() {
    for (String field : LoginValidator.ACL_ENTRY_FIELDS) {
      invalid(withAcl(login("a"), without(allow("t", "publish"), field)));
    }
  }

  @Test
  void aclBounds() {
    List<Object> many = new ArrayList<>();
    for (int i = 0; i <= LoginValidator.MAX_ACL; i++) {
      many.add(allow("t" + i, "publish"));
    }
    invalid(with(login("a"), "acl", many));
    valid(with(login("a"), "acl", many.subList(0, LoginValidator.MAX_ACL)));
  }

  @Test
  void repeatedEntriesAreAllowed() {
    valid(withAcl(login("a"), allow("t", "publish"), allow("t", "publish")));
  }

  @Test
  void wrongShapesAreInvalidNotThrown() {
    invalid(with(login("a"), "acl", List.of("z")));
    invalid(with(login("a"), "acl", allow("t", "publish")));
    invalid(with(login("a"), "acl", List.of(List.of())));
    invalid(with(login("a"), "acl", null));
    invalid(with(login("a"), "acl", Collections.singletonList(null)));
    invalid(withAcl(login("a"), with(allow("t", "publish"), "filter", 7)));
    invalid(with(login("a"), "clientId", List.of("a")));
  }
}
