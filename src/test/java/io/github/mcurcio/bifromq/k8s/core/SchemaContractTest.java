package io.github.mcurcio.bifromq.k8s.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.mcurcio.bifromq.k8s.kube.LoginWatcher;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * The type definition (deploy/mqttlogin-crd.yaml, the one the releases attach) agrees with the
 * plugin: its default group, its names, and every bound and pattern the validator enforces. A drift
 * on either side fails here.
 */
class SchemaContractTest {

  private static JsonNode crd;
  private static JsonNode version;
  private static JsonNode spec;

  @BeforeAll
  static void load() throws IOException {
    try (InputStream in = SchemaContractTest.class.getResourceAsStream("/mqttlogin-crd.yaml")) {
      assertNotNull(in, "mqttlogin-crd.yaml is not on the test classpath");
      crd = YAMLMapper.builder().build().readTree(in);
    }
    JsonNode versions = crd.path("spec").path("versions");
    assertEquals(1, versions.size(), "one version");
    version = versions.get(0);
    assertEquals(true, version.path("served").asBoolean());
    assertEquals(true, version.path("storage").asBoolean());
    spec = version.path("schema").path("openAPIV3Schema").path("properties").path("spec");
  }

  private static JsonNode field(String name) {
    JsonNode node = spec.path("properties").path(name);
    assertEquals(false, node.isMissingNode(), "schema lacks spec." + name);
    return node;
  }

  @Test
  void groupVersionPluralKind() {
    assertEquals(Settings.DEFAULT_GROUP, crd.path("spec").path("group").asString());
    assertEquals(LoginWatcher.VERSION, version.path("name").asString());
    assertEquals(LoginWatcher.PLURAL, crd.path("spec").path("names").path("plural").asString());
    assertEquals(LoginWatcher.KIND, crd.path("spec").path("names").path("kind").asString());
    assertEquals("Namespaced", crd.path("spec").path("scope").asString());
    assertEquals(LoginWatcher.PLURAL + "." + Settings.DEFAULT_GROUP,
        crd.path("metadata").path("name").asString());
    assertEquals("MqttLoginList", crd.path("spec").path("names").path("listKind").asString());
    assertEquals("mqttlogin", crd.path("spec").path("names").path("singular").asString());
  }

  @Test
  void requiredFields() {
    assertEquals(LoginValidator.REQUIRED_FIELDS, strings(spec.path("required")));
  }

  @Test
  void knownFields() {
    assertEquals(LoginValidator.KNOWN_FIELDS, names(spec.path("properties")));
    JsonNode entry = field(LoginValidator.FIELD_ACL).path("items");
    assertEquals(LoginValidator.ACL_ENTRY_FIELDS, names(entry.path("properties")));
    assertEquals(LoginValidator.ACL_ENTRY_FIELDS, strings(entry.path("required")));
  }

  @Test
  void clientId() {
    JsonNode clientId = field("clientId");
    assertEquals(LoginValidator.CLIENT_ID_PATTERN, clientId.path("pattern").asString());
    assertEquals(LoginValidator.CLIENT_ID_MIN_LENGTH, clientId.path("minLength").asInt());
    assertEquals(LoginValidator.CLIENT_ID_MAX_LENGTH, clientId.path("maxLength").asInt());
  }

  @Test
  void passwordHash() {
    JsonNode node = field(LoginValidator.FIELD_PASSWORD_HASH);
    assertEquals(PasswordHash.PATTERN, node.path("pattern").asString());
    assertEquals(PasswordHash.LENGTH, node.path("minLength").asInt());
    assertEquals(PasswordHash.LENGTH, node.path("maxLength").asInt());
  }

  @Test
  void acl() {
    JsonNode acl = field(LoginValidator.FIELD_ACL);
    assertEquals("array", acl.path("type").asString());
    assertEquals(LoginValidator.MIN_ACL, acl.path("minItems").asInt());
    assertEquals(LoginValidator.MAX_ACL, acl.path("maxItems").asInt());
    JsonNode entry = acl.path("items").path("properties");
    JsonNode filter = entry.path(LoginValidator.FIELD_FILTER);
    assertEquals(LoginValidator.FILTER_PATTERN, filter.path("pattern").asString());
    assertEquals(LoginValidator.FILTER_MIN_LENGTH, filter.path("minLength").asInt());
    assertEquals(LoginValidator.FILTER_MAX_LENGTH, filter.path("maxLength").asInt());
    JsonNode actions = entry.path(LoginValidator.FIELD_ACTIONS);
    assertEquals("set", actions.path("x-kubernetes-list-type").asString());
    assertEquals(LoginValidator.MIN_ACTIONS, actions.path("minItems").asInt());
    assertEquals(LoginValidator.ACTION_VALUES, strings(actions.path("items").path("enum")));
    JsonNode effect = entry.path(LoginValidator.FIELD_EFFECT);
    assertEquals(LoginValidator.EFFECT_VALUES, strings(effect.path("enum")));
  }

  /** The validator implements exactly one CEL rule, on an entry's filter. */
  @Test
  void theOneCelRule() {
    Set<String> rules = new HashSet<>();
    collectRules(crd, rules);
    assertEquals(Set.of(LoginValidator.FILTER_RULE), rules);
    JsonNode filter = field(LoginValidator.FIELD_ACL).path("items").path("properties").path(LoginValidator.FIELD_FILTER);
    assertEquals(
        LoginValidator.FILTER_RULE, filter.path("x-kubernetes-validations").path(0).path("rule").asString());
  }

  private static void collectRules(JsonNode node, Set<String> rules) {
    if (node.isObject()) {
      JsonNode validations = node.path("x-kubernetes-validations");
      for (JsonNode v : validations) {
        rules.add(v.path("rule").asString());
      }
      for (JsonNode child : node.values()) {
        collectRules(child, rules);
      }
    } else if (node.isArray()) {
      for (JsonNode child : node) {
        collectRules(child, rules);
      }
    }
  }

  private static Set<String> strings(JsonNode array) {
    Set<String> out = new HashSet<>();
    for (JsonNode n : array) {
      out.add(n.asString());
    }
    return out;
  }

  private static Set<String> names(JsonNode object) {
    return new HashSet<>(object.propertyNames());
  }
}
