package io.github.mcurcio.bifromq.k8s.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SettingsTest {

  @TempDir Path dir;

  private Path namespaceFile(String content) throws IOException {
    Path file = dir.resolve("namespace");
    Files.writeString(file, content, StandardCharsets.UTF_8);
    return file;
  }

  private Path missing() {
    return dir.resolve("absent");
  }

  private static Map<String, String> env(String... pairs) {
    Map<String, String> env = new HashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      env.put(pairs[i], pairs[i + 1]);
    }
    return env;
  }

  private static void assertRefused(String key, Map<String, String> env, Path namespaceFile) {
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> Settings.fromEnvironment(env, namespaceFile));
    assertTrue(e.getMessage().startsWith(key), e.getMessage());
  }

  // ------------------------------------------------------------------ defaults

  @Test
  void defaults() throws IOException {
    Settings s = Settings.fromEnvironment(env(), namespaceFile("brokers\n"));
    assertEquals(new Settings("mqtt.mcurcio.github.io", "brokers", "default", 9180), s);
  }

  @Test
  void defaultGroupIsTheConstant() throws IOException {
    assertEquals(Settings.DEFAULT_GROUP, Settings.fromEnvironment(env(), namespaceFile("ns")).group());
  }

  @Test
  void defaultNamespaceIsThePodsNamespaceFileTrimmed() throws IOException {
    assertEquals("ns-a", Settings.fromEnvironment(env(), namespaceFile("  ns-a \n")).namespace());
  }

  @Test
  void defaultTenantId() throws IOException {
    assertEquals("default", Settings.fromEnvironment(env(), namespaceFile("ns")).tenantId());
  }

  @Test
  void defaultStatusPort() throws IOException {
    assertEquals(9180, Settings.fromEnvironment(env(), namespaceFile("ns")).statusPort());
  }

  // ------------------------------------------------------------------ overrides

  @Test
  void groupOverride() throws IOException {
    Settings s = Settings.fromEnvironment(env("MQTTLOGIN_API_GROUP", "mqtt.example.com"), namespaceFile("ns"));
    assertEquals("mqtt.example.com", s.group());
  }

  @Test
  void namespaceOverrideWinsOverTheFile() throws IOException {
    Settings s = Settings.fromEnvironment(env("MQTTLOGIN_NAMESPACE", "logins"), namespaceFile("ns"));
    assertEquals("logins", s.namespace());
  }

  @Test
  void namespaceOverrideNeedsNoFile() {
    Settings s = Settings.fromEnvironment(env("MQTTLOGIN_NAMESPACE", "logins"), missing());
    assertEquals("logins", s.namespace());
  }

  @Test
  void tenantOverride() throws IOException {
    Settings s = Settings.fromEnvironment(env("MQTTLOGIN_TENANT_ID", "tenant-a"), namespaceFile("ns"));
    assertEquals("tenant-a", s.tenantId());
  }

  @ParameterizedTest
  @ValueSource(strings = {"1", "8080", "65535", " 9200 "})
  void statusPortOverride(String value) throws IOException {
    Settings s = Settings.fromEnvironment(env("MQTTLOGIN_STATUS_PORT", value), namespaceFile("ns"));
    assertEquals(Integer.parseInt(value.strip()), s.statusPort());
  }

  @Test
  void everyOverrideAtOnce() {
    Settings s =
        Settings.fromEnvironment(
            env(
                "MQTTLOGIN_API_GROUP", "logins.example.com",
                "MQTTLOGIN_NAMESPACE", "mqtt",
                "MQTTLOGIN_TENANT_ID", "t1",
                "MQTTLOGIN_STATUS_PORT", "9999"),
            missing());
    assertEquals(new Settings("logins.example.com", "mqtt", "t1", 9999), s);
  }

  // ------------------------------------------------------------------ refusals

  @ParameterizedTest
  @ValueSource(strings = {"", "nodots", "Mqtt.Example.com", "mqtt..example.com", "-mqtt.example.com",
      "mqtt.example.com.", "mqtt_example.com", "mqtt.example.com/v1"})
  void groupRefused(String value) throws IOException {
    assertRefused("MQTTLOGIN_API_GROUP", env("MQTTLOGIN_API_GROUP", value), namespaceFile("ns"));
  }

  @Test
  void groupTooLongRefused() throws IOException {
    String label = "a".repeat(63);
    String group = String.join(".", label, label, label, label, "com");
    assertRefused("MQTTLOGIN_API_GROUP", env("MQTTLOGIN_API_GROUP", group), namespaceFile("ns"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "Logins", "a.b", "-a", "a-", "a_b"})
  void namespaceRefused(String value) {
    assertRefused("MQTTLOGIN_NAMESPACE", env("MQTTLOGIN_NAMESPACE", value), missing());
  }

  @Test
  void namespaceTooLongRefused() {
    assertRefused("MQTTLOGIN_NAMESPACE", env("MQTTLOGIN_NAMESPACE", "a".repeat(64)), missing());
  }

  @Test
  void namespaceWithNoKeyAndNoFileRefused() {
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> Settings.fromEnvironment(env(), missing()));
    assertTrue(e.getMessage().startsWith("MQTTLOGIN_NAMESPACE is not set"), e.getMessage());
  }

  @Test
  void namespaceWithNoKeyAndAnEmptyFileRefused() throws IOException {
    Path file = namespaceFile(" \n");
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> Settings.fromEnvironment(env(), file));
    assertTrue(e.getMessage().startsWith("MQTTLOGIN_NAMESPACE is not set"), e.getMessage());
  }

  @Test
  void namespaceFileWithABadNameRefused() throws IOException {
    assertRefused("MQTTLOGIN_NAMESPACE", env(), namespaceFile("Not A Namespace"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", " t1", "t1 "})
  void tenantRefused(String value) throws IOException {
    assertRefused("MQTTLOGIN_TENANT_ID", env("MQTTLOGIN_TENANT_ID", value), namespaceFile("ns"));
  }

  @Test
  void aBadStatusPortStillGivesThePortToReportItOn() {
    for (String bad : new String[] {"", "0", "65536", "-1", "http"}) {
      assertEquals(9180, Settings.statusPortOrDefault(env("MQTTLOGIN_STATUS_PORT", bad)), bad);
    }
    assertEquals(9200, Settings.statusPortOrDefault(env("MQTTLOGIN_STATUS_PORT", "9200")));
    assertEquals(9180, Settings.statusPortOrDefault(env()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "0", "65536", "-1", "http", "91 80", "9180.0"})
  void statusPortRefused(String value) throws IOException {
    assertRefused("MQTTLOGIN_STATUS_PORT", env("MQTTLOGIN_STATUS_PORT", value), namespaceFile("ns"));
  }
}
