package io.github.mcurcio.bifromq.k8s.core;

import static io.github.mcurcio.bifromq.k8s.core.Specs.command;
import static io.github.mcurcio.bifromq.k8s.core.Specs.contribute;
import static io.github.mcurcio.bifromq.k8s.core.Specs.contributeAnyNode;
import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static io.github.mcurcio.bifromq.k8s.core.Specs.with;
import static io.github.mcurcio.bifromq.k8s.core.Specs.without;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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
    Map<String, Object> spec = login("ctl");
    spec.put("owns", List.of("hub"));
    spec.put("reads", List.of("devices", "camera/events"));
    spec.put("commands", List.of(command("bridge", "bridge/+/set", "bridge/#")));
    spec.put("contributes", List.of(contribute("hub", "hub/status"), contributeAnyNode("zb", "zb/status")));
    LoginRecord r = Specs.record(spec);
    assertEquals("ctl", r.clientId());
    assertEquals(PasswordHash.parse(Specs.passwordHash("pw-ctl")), r.passwordHash());
    assertEquals(List.of("hub"), r.owns());
    assertEquals(List.of("devices", "camera/events"), r.reads());
    assertEquals(List.of(new CommandEntry("bridge", List.of("bridge/+/set", "bridge/#"))), r.commands());
    assertEquals(
        List.of(new ContributeEntry("hub", "hub/status", false), new ContributeEntry("zb", "zb/status", true)),
        r.contributes());
  }

  @Test
  void missingRightsListsAreEmpty() {
    LoginRecord r = Specs.record(login("bare"));
    assertEquals(List.of(), r.owns());
    assertEquals(List.of(), r.reads());
    assertEquals(List.of(), r.commands());
    assertEquals(List.of(), r.contributes());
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
    invalid(with(login("a"), "acl", List.of("#")));
    invalid(with(login("a"), "commands", List.of(with(command("t", "t/x"), "qos", 1))));
    invalid(with(login("a"), "contributes", List.of(with(contribute("t", "t/s"), "extra", "x"))));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "a+b", "a#", "#", "+", "dev/kitchen", "/", "a/"})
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

  @Test
  void clientIdMayHoldDollar() {
    valid(with(login("a"), "clientId", "kitchen$1"));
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
  }

  @ParameterizedTest
  @ValueSource(strings = {"owns", "reads"})
  void treeLists(String field) {
    valid(with(login("a"), field, List.of("a", "a/b/c")));
    for (String bad : List.of("", "#", "a/#", "a/+", "+", "$SYS", "a/$x", "/a", "a/", "a//b")) {
      invalid(with(login("a"), field, List.of(bad)));
    }
    invalid(with(login("a"), field, List.of("x".repeat(LoginValidator.TOPIC_MAX_LENGTH + 1))));
    valid(with(login("a"), field, List.of("x".repeat(LoginValidator.TOPIC_MAX_LENGTH))));
    invalid(with(login("a"), field, List.of("a", "a")));
    invalid(with(login("a"), field, "a"));
    invalid(with(login("a"), field, null));
    invalid(with(login("a"), field, Collections.singletonList(null)));
    List<String> many = new ArrayList<>();
    for (int i = 0; i <= LoginValidator.MAX_OWNS; i++) {
      many.add("t" + i);
    }
    invalid(with(login("a"), field, many));
    valid(with(login("a"), field, many.subList(0, LoginValidator.MAX_OWNS)));
  }

  @Test
  void commandTopics() {
    valid(with(login("a"), "commands", List.of(command("z", "z", "z/+/set", "z/#", "z/+/#"))));
    for (String bad : List.of("#", "z/a+", "z/#/x", "$z", "z/", "z//x", "z/$x")) {
      invalid(with(login("a"), "commands", List.of(command("z", bad))));
    }
    invalid(with(login("a"), "commands", List.of(command("z"))));
    invalid(with(login("a"), "commands", List.of(command("z", "z/a", "z/a"))));
    invalid(with(login("a"), "commands", List.of(command("z", "z/a"), command("z", "z/b"))));
    invalid(with(login("a"), "commands", List.of(command("z/+", "z/a"))));
  }

  @Test
  void commandCelRule() {
    invalid(with(login("a"), "commands", List.of(command("z", "zz/a"))));
    invalid(with(login("a"), "commands", List.of(command("z", "y/a"))));
    invalid(with(login("a"), "commands", List.of(command("z", "+/a"))));
    valid(with(login("a"), "commands", List.of(command("z", "z"))));
  }

  @Test
  void commandBounds() {
    List<Object> many = new ArrayList<>();
    for (int i = 0; i <= LoginValidator.MAX_COMMANDS; i++) {
      many.add(command("t" + i, "t" + i + "/x"));
    }
    invalid(with(login("a"), "commands", many));
    valid(with(login("a"), "commands", many.subList(0, LoginValidator.MAX_COMMANDS)));
    String[] topics = new String[LoginValidator.MAX_COMMAND_TOPICS + 1];
    for (int i = 0; i < topics.length; i++) {
      topics[i] = "t/" + i;
    }
    invalid(with(login("a"), "commands", List.of(command("t", topics))));
  }

  @Test
  void contributes() {
    valid(with(login("a"), "contributes", List.of(contribute("hub", "hub/status"))));
    // CONTRIBUTE_CEL_RULE: strictly inside, never the tree itself.
    invalid(with(login("a"), "contributes", List.of(contribute("ctl", "ctl"))));
    invalid(with(login("a"), "contributes", List.of(contribute("ctl", "ctlx/status"))));
    invalid(with(login("a"), "contributes", List.of(contribute("ctl", "ctl/+"))));
    invalid(with(login("a"), "contributes", List.of(contribute("ctl", "ctl/s"), contribute("ctl", "ctl/t"))));
    invalid(with(login("a"), "contributes", List.of(without(contribute("ctl", "ctl/s"), "statusTopic"))));
    // anyNode: optional, a boolean, false when missing.
    valid(with(login("a"), "contributes", List.of(contributeAnyNode("ctl", "ctl/s"))));
    valid(with(login("a"), "contributes", List.of(with(contribute("ctl", "ctl/s"), "anyNode", false))));
    invalid(with(login("a"), "contributes", List.of(with(contribute("ctl", "ctl/s"), "anyNode", "true"))));
    invalid(with(login("a"), "contributes", List.of(with(contribute("ctl", "ctl/s"), "anyNode", 1))));
    assertEquals(false, Specs.record(with(login("a"), "contributes", List.of(contribute("ctl", "ctl/s"))))
        .contributes().get(0).anyNode());
    List<Object> many = new ArrayList<>();
    for (int i = 0; i <= LoginValidator.MAX_CONTRIBUTES; i++) {
      many.add(contribute("t" + i, "t" + i + "/s"));
    }
    invalid(with(login("a"), "contributes", many));
    valid(with(login("a"), "contributes", many.subList(0, LoginValidator.MAX_CONTRIBUTES)));
  }

  @Test
  void wrongShapesAreInvalidNotThrown() {
    invalid(with(login("a"), "commands", List.of("z")));
    invalid(with(login("a"), "commands", Map.of("tree", "z")));
    invalid(with(login("a"), "contributes", List.of(List.of())));
    invalid(with(login("a"), "clientId", List.of("a")));
  }
}
