package io.github.mcurcio.bifromq.k8s;

import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import io.github.mcurcio.bifromq.k8s.core.Settings;
import io.github.mcurcio.bifromq.k8s.kube.MetricsText;
import io.github.mcurcio.bifromq.k8s.kube.PluginMetrics;
import java.nio.file.Path;
import org.apache.bifromq.plugin.BifroMQPluginDescriptor;
import org.apache.bifromq.type.ClientInfo;
import org.pf4j.DefaultPluginDescriptor;

/**
 * A plugin context as BifroMQ makes one, without init() (no cluster, no port), with the settings
 * init would read, and with its setting provider built (the broker builds it before any auth
 * provider).
 */
final class TestContexts {

  static final String TENANT = "tenant-a";
  static final Settings SETTINGS = new Settings("mqtt.example.com", "mqtt", TENANT, 9180);

  private TestContexts() {}

  static BifroMQPluginDescriptor descriptor() {
    return new BifroMQPluginDescriptor(
        new DefaultPluginDescriptor(), Path.of("."), TestContexts.class.getClassLoader(), true);
  }

  static MqttLoginContext context() {
    MqttLoginContext context = new MqttLoginContext(descriptor());
    context.settings(SETTINGS);
    new MqttLoginSettingProvider(context);
    return context;
  }

  /** A context whose table() is null: every check hits an error inside the extension. */
  static MqttLoginContext broken() {
    MqttLoginContext context =
        new MqttLoginContext(descriptor()) {
          @Override
          public LoginTable table() {
            return null;
          }
        };
    context.settings(SETTINGS);
    new MqttLoginSettingProvider(context);
    return context;
  }

  static ClientInfo session(String userId, String stamp) {
    ClientInfo.Builder b = ClientInfo.newBuilder().setTenantId(TENANT).setType("mqtt");
    if (userId != null) {
      b.putMetadata("userId", userId);
      b.putMetadata("clientId", userId);
    }
    if (stamp != null) {
      b.putMetadata("mqttlogin.stamp", stamp);
    }
    return b.build();
  }

  /** The value of one series in the metrics text, or NaN when absent. */
  static double metric(PluginMetrics metrics, String series) {
    return MetricsText.value(metrics, series);
  }
}
