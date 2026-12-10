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
    assertEquals(1, versions.size(), "one served version");
    version = versions.get(0);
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
    JsonNode command = field("commands").path("items");
    assertEquals(LoginValidator.COMMAND_FIELDS, names(command.path("properties")));
    assertEquals(LoginValidator.COMMAND_FIELDS, strings(command.path("required")));
    JsonNode contribute = field("contributes").path("items");
    assertEquals(LoginValidator.CONTRIBUTE_FIELDS, names(contribute.path("properties")));
    assertEquals(LoginValidator.CONTRIBUTE_REQUIRED_FIELDS, strings(contribute.path("required")));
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
  void ownsAndReads() {
    assertTreeSet(field("owns"), LoginValidator.MAX_OWNS);
    assertTreeSet(field("reads"), LoginValidator.MAX_READS);
  }

  @Test
  void commands() {
    JsonNode commands = field("commands");
    assertEquals(LoginValidator.MAX_COMMANDS, commands.path("maxItems").asInt());
    assertEquals("map", commands.path("x-kubernetes-list-type").asString());
    assertEquals(Set.of("tree"), strings(commands.path("x-kubernetes-list-map-keys")));
    JsonNode item = commands.path("items");
    assertTree(item.path("properties").path("tree"));
    JsonNode topics = item.path("properties").path("topics");
    assertEquals("set", topics.path("x-kubernetes-list-type").asString());
    assertEquals(LoginValidator.MIN_COMMAND_TOPICS, topics.path("minItems").asInt());
    assertEquals(LoginValidator.MAX_COMMAND_TOPICS, topics.path("maxItems").asInt());
    JsonNode topic = topics.path("items");
    assertEquals(LoginValidator.COMMAND_TOPIC_PATTERN, topic.path("pattern").asString());
    assertEquals(LoginValidator.TOPIC_MIN_LENGTH, topic.path("minLength").asInt());
    assertEquals(LoginValidator.TOPIC_MAX_LENGTH, topic.path("maxLength").asInt());
  }

  @Test
  void contributes() {
    JsonNode contributes = field("contributes");
    assertEquals(LoginValidator.MAX_CONTRIBUTES, contributes.path("maxItems").asInt());
    assertEquals("map", contributes.path("x-kubernetes-list-type").asString());
    assertEquals(Set.of("tree"), strings(contributes.path("x-kubernetes-list-map-keys")));
    assertTree(contributes.path("items").path("properties").path("tree"));
    assertTree(contributes.path("items").path("properties").path("statusTopic"));
    JsonNode anyNode = contributes.path("items").path("properties").path(LoginValidator.FIELD_ANY_NODE);
    assertEquals("boolean", anyNode.path("type").asString());
  }

  @Test
  void celRules() {
    Set<String> rules = new HashSet<>();
    collectRules(crd, rules);
    assertEquals(LoginValidator.CEL_RULES, rules);
    assertEquals(
        LoginValidator.COMMAND_CEL_RULE,
        field("commands").path("items").path("x-kubernetes-validations").get(0).path("rule").asString());
    assertEquals(
        LoginValidator.CONTRIBUTE_CEL_RULE,
        field("contributes").path("items").path("x-kubernetes-validations").get(0).path("rule").asString());
  }

  private static void assertTreeSet(JsonNode node, int max) {
    assertEquals("set", node.path("x-kubernetes-list-type").asString());
    assertEquals(max, node.path("maxItems").asInt());
    assertTree(node.path("items"));
  }

  private static void assertTree(JsonNode node) {
    assertEquals(LoginValidator.TREE_PATTERN, node.path("pattern").asString());
    assertEquals(LoginValidator.TOPIC_MIN_LENGTH, node.path("minLength").asInt());
    assertEquals(LoginValidator.TOPIC_MAX_LENGTH, node.path("maxLength").asInt());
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
