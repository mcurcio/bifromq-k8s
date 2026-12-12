package io.github.mcurcio.bifromq.k8s;

import io.github.mcurcio.bifromq.k8s.core.Built;
import io.github.mcurcio.bifromq.k8s.core.Settings;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.bifromq.plugin.settingprovider.ISettingProvider;
import org.apache.bifromq.plugin.settingprovider.Setting;
import org.pf4j.Extension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Switches the MQTT protocols on, and only once this plugin's login check runs. The broker is started
 * with the three protocol settings off ({@code -DMQTT3Enabled=false -DMQTT4Enabled=false
 * -DMQTT5Enabled=false}, the README's broker settings, which {@link MqttLoginContext} checks at start);
 * this extension answers {@code true} for {@link #PROTOCOLS}, for the configured tenant ({@code
 * MQTTLOGIN_TENANT_ID}) only, once {@link MqttLoginAuthProvider} has been built ({@link
 * MqttLoginContext#loginCheckBuilt()}). Every other question, and every question before then, gets no
 * answer ({@code null}), so the broker's own value stands.
 *
 * <p>So a broker whose login check never loaded (no plugin, or a login check that failed to build)
 * keeps every protocol off, and refuses every connection after its development login check has let it
 * in (the broker checks the protocol version after the login).
 *
 * <p>Its constructor's last step marks it as built ({@link MqttLoginContext#settingProviderBuilt()}).
 *
 * <p>Fails closed: an error is no answer, never {@code true}, and the first one is logged.
 */
@Extension
public final class MqttLoginSettingProvider implements ISettingProvider {

  /** The broker's protocol switches (MQTT 3.1, 3.1.1, 5): the only settings this answers. */
  static final Set<Setting> PROTOCOLS =
      Collections.unmodifiableSet(
          EnumSet.of(Setting.MQTT3Enabled, Setting.MQTT4Enabled, Setting.MQTT5Enabled));

  private static final Logger LOG = LoggerFactory.getLogger(MqttLoginSettingProvider.class);

  private final MqttLoginContext context;
  private final Built loginCheckBuilt;
  private final AtomicBoolean errorLogged = new AtomicBoolean();

  public MqttLoginSettingProvider(MqttLoginContext context) {
    this.context = context;
    this.loginCheckBuilt = context.loginCheckBuilt();
    context.settingProviderBuilt().mark();
  }

  @Override
  @SuppressWarnings("unchecked")
  public <R> R provide(Setting setting, String tenantId) {
    try {
      if (!loginCheckBuilt.marked()) {
        return null;
      }
      Settings settings = context.settings();
      if (settings == null || !settings.tenantId().equals(tenantId)) {
        return null;
      }
      return PROTOCOLS.contains(setting) ? (R) Boolean.TRUE : null;
    } catch (Throwable t) {
      logOnce(t);
      return null;
    }
  }

  private void logOnce(Throwable t) {
    try {
      if (errorLogged.compareAndSet(false, true)) {
        LOG.error(
            "bifromq-k8s's setting provider failed, so it leaves every MQTT protocol off (logged once)", t);
      }
    } catch (Throwable ignored) {
      // A logging failure never turns no answer into anything else.
    }
  }
}
