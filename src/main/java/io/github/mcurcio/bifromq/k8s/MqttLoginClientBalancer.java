package io.github.mcurcio.bifromq.k8s;

import io.github.mcurcio.bifromq.k8s.core.LoginRecord;
import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import io.github.mcurcio.bifromq.k8s.core.StartUp;
import io.github.mcurcio.bifromq.k8s.kube.PluginMetrics;
import io.github.mcurcio.bifromq.k8s.kube.PluginMetrics.Disconnect;
import java.util.Optional;
import org.apache.bifromq.plugin.clientbalancer.IClientBalancer;
import org.apache.bifromq.plugin.clientbalancer.Redirection;
import org.apache.bifromq.type.ClientInfo;
import org.apache.bifromq.type.MQTTClientInfoConstants;
import org.pf4j.Extension;

/**
 * The disconnect check. BifroMQ asks it about every open connection at a fixed interval, on the
 * connection's event loop; it reads only the table. It answers "close it" when the session's login
 * is gone from the table (its object was deleted) or its session stamp changed (a new password), and
 * only while the table is confirmed: before the first read, while stale, and when the plugin could not start
 * ({@link StartUp}) it never closes anything.
 * An error answers "keep it" and is counted.
 */
@Extension
public final class MqttLoginClientBalancer implements IClientBalancer {

  private static final Optional<Redirection> CLOSE =
      Optional.of(new Redirection(false, Optional.empty()));

  private final StartUp startUp;
  private final LoginTable table;
  private final PluginMetrics metrics;

  public MqttLoginClientBalancer(MqttLoginContext context) {
    this.startUp = context.startUp();
    this.table = context.table();
    this.metrics = context.metrics();
  }

  @Override
  public Optional<Redirection> needRedirect(ClientInfo client) {
    try {
      if (startUp.failed() || table.state() != LoginTable.State.CONFIRMED) {
        return Optional.empty();
      }
      Optional<LoginRecord> login =
          table.lookup(client.getMetadataOrDefault(MQTTClientInfoConstants.MQTT_USER_ID_KEY, ""));
      if (login.isEmpty()) {
        metrics.disconnect(Disconnect.REMOVED);
        return CLOSE;
      }
      String stamped = client.getMetadataOrDefault(MqttLoginAuthProvider.SESSION_STAMP_ATTR, null);
      if (!login.get().sessionStamp().equals(stamped)) {
        metrics.disconnect(Disconnect.ROTATED);
        return CLOSE;
      }
      return Optional.empty();
    } catch (Throwable t) {
      try {
        metrics.disconnectCheckError();
      } catch (Throwable ignored) {
        // Counting failed too; the answer stays "keep it".
      }
      return Optional.empty();
    }
  }
}
