package io.github.mcurcio.bifromq.k8s;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mcurcio.bifromq.k8s.core.Settings;
import io.github.mcurcio.bifromq.k8s.kube.PluginMetrics;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.apache.bifromq.plugin.settingprovider.Setting;
import org.junit.jupiter.api.Test;

/**
 * The protocols go on only for the configured tenant, and only once the login check was built: a broker
 * whose login check never loaded keeps them off, so its development login check admits nobody.
 */
class SettingProviderTest {

  private static final Set<Setting> PROTOCOLS =
      EnumSet.of(Setting.MQTT3Enabled, Setting.MQTT4Enabled, Setting.MQTT5Enabled);
  private static final List<String> TENANTS = List.of(TestContexts.TENANT, "other-tenant", "");

  private static void assertNoAnswers(MqttLoginSettingProvider provider) {
    for (Setting setting : Setting.values()) {
      for (String tenant : TENANTS) {
        assertNull(provider.provide(setting, tenant), setting + " for '" + tenant + "'");
      }
      assertNull(provider.provide(setting, null), setting + " for no tenant");
    }
  }

  @Test
  void beforeTheLoginCheckIsBuiltNothingIsAnswered() {
    MqttLoginContext context = TestContexts.context();
    assertNoAnswers(new MqttLoginSettingProvider(context));
  }

  /** The broker skips an extension whose constructor throws, and falls back to its development one. */
  @Test
  void aLoginCheckThatFailsToBuildLeavesTheProtocolsOff() {
    MqttLoginContext context =
        new MqttLoginContext(TestContexts.descriptor()) {
          @Override
          public PluginMetrics metrics() {
            throw new NoClassDefFoundError("a class the login check needs");
          }
        };
    context.settings(TestContexts.SETTINGS);
    MqttLoginSettingProvider provider = new MqttLoginSettingProvider(context);
    assertThrows(NoClassDefFoundError.class, () -> new MqttLoginAuthProvider(context));
    assertNoAnswers(provider);
  }

  @Test
  void onceBuiltTheProtocolsAreOnForTheConfiguredTenantOnly() {
    MqttLoginContext context = TestContexts.context();
    MqttLoginSettingProvider provider = new MqttLoginSettingProvider(context);
    new MqttLoginAuthProvider(context);
    for (Setting setting : PROTOCOLS) {
      assertEquals(Boolean.TRUE, provider.provide(setting, TestContexts.TENANT), setting.name());
      assertNull(provider.provide(setting, "other-tenant"), setting + " for another tenant");
      assertNull(provider.provide(setting, ""), setting + " for an empty tenant");
      assertNull(provider.provide(setting, null), setting + " for no tenant");
    }
    for (Setting setting : EnumSet.complementOf(EnumSet.copyOf(PROTOCOLS))) {
      assertNull(provider.provide(setting, TestContexts.TENANT), setting.name());
    }
  }

  /** An error inside the provider is no answer, never true. */
  @Test
  void anErrorIsNoAnswer() {
    MqttLoginContext context =
        new MqttLoginContext(TestContexts.descriptor()) {
          @Override
          public Settings settings() {
            throw new IllegalStateException("settings unreadable");
          }
        };
    MqttLoginSettingProvider provider = new MqttLoginSettingProvider(context);
    new MqttLoginAuthProvider(context);
    assertTrue(context.loginCheckBuilt().marked());
    for (Setting setting : PROTOCOLS) {
      assertNull(provider.provide(setting, TestContexts.TENANT), setting.name());
    }
  }

  /** A plugin whose settings were never read (it could not start) has no tenant to switch on. */
  @Test
  void withoutSettingsNothingIsAnswered() {
    MqttLoginContext context = new MqttLoginContext(TestContexts.descriptor());
    MqttLoginSettingProvider provider = new MqttLoginSettingProvider(context);
    new MqttLoginAuthProvider(context);
    assertNoAnswers(provider);
  }
}
