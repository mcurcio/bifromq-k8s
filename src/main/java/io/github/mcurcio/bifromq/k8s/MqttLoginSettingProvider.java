package io.github.mcurcio.bifromq.k8s;

import io.github.mcurcio.bifromq.k8s.core.LoginCheck;
import io.github.mcurcio.bifromq.k8s.core.Settings;
import org.apache.bifromq.plugin.settingprovider.ISettingProvider;
import org.apache.bifromq.plugin.settingprovider.Setting;
import org.pf4j.Extension;

/**
 * Switches the MQTT protocols on, and only once this plugin's login check runs. The broker is started
 * with the three protocol settings off ({@code -DMQTT3Enabled=false -DMQTT4Enabled=false
 * -DMQTT5Enabled=false}, the README's broker settings); this extension answers {@code true} for {@link
 * Setting#MQTT3Enabled}, {@link Setting#MQTT4Enabled} and {@link Setting#MQTT5Enabled}, for the
 * configured tenant ({@code MQTTLOGIN_TENANT_ID}) only, once {@link MqttLoginAuthProvider} has been
 * built ({@link LoginCheck}). Every other question, and every question before then, gets no answer
 * ({@code null}), so the broker's own value stands.
 *
 * <p>So a broker whose login check never loaded (no plugin, or a login check that failed to build)
 * keeps every protocol off, and refuses every connection after its development login check has let it
 * in (the broker checks the protocol version after the login).
 *
 * <p>Fails closed: an error is no answer, never {@code true}.
 */
@Extension
public final class MqttLoginSettingProvider implements ISettingProvider {

  private final MqttLoginContext context;
  private final LoginCheck loginCheck;

  public MqttLoginSettingProvider(MqttLoginContext context) {
    this.context = context;
    this.loginCheck = context.loginCheck();
  }

  @Override
  @SuppressWarnings("unchecked")
  public <R> R provide(Setting setting, String tenantId) {
    try {
      if (!loginCheck.running()) {
        return null;
      }
      Settings settings = context.settings();
      if (settings == null || !settings.tenantId().equals(tenantId)) {
        return null;
      }
      return switch (setting) {
        case MQTT3Enabled, MQTT4Enabled, MQTT5Enabled -> (R) Boolean.TRUE;
        default -> null;
      };
    } catch (Throwable t) {
      return null;
    }
  }
}
