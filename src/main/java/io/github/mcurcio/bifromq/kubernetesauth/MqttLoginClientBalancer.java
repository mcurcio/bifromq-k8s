package io.github.mcurcio.bifromq.kubernetesauth;

import io.github.mcurcio.bifromq.kubernetesauth.core.LoginRecord;
import io.github.mcurcio.bifromq.kubernetesauth.core.LoginTable;
import io.github.mcurcio.bifromq.kubernetesauth.kube.PluginMetrics;
import io.github.mcurcio.bifromq.kubernetesauth.kube.PluginMetrics.Disconnect;
import java.util.Optional;
import org.apache.bifromq.plugin.clientbalancer.IClientBalancer;
import org.apache.bifromq.plugin.clientbalancer.Redirection;
import org.apache.bifromq.type.ClientInfo;
import org.pf4j.Extension;

/**
 * The disconnect check. BifroMQ asks it about every open connection at a fixed interval, on the
 * connection's event loop; it reads only the table. It answers "close it" when the session's login
 * is gone from the table or its fingerprint changed, and only while the table is confirmed: before
 * the first read and while stale it never closes anything. A held removal keeps its record, so it
 * is never closed. An error answers "keep it" and is counted.
 */
@Extension
public final class MqttLoginClientBalancer implements IClientBalancer {

  private static final Optional<Redirection> CLOSE =
      Optional.of(new Redirection(false, Optional.empty()));

  private final LoginTable table;
  private final PluginMetrics metrics;

  public MqttLoginClientBalancer(MqttLoginContext context) {
    this.table = context.table();
    this.metrics = context.metrics();
  }

  @Override
  public Optional<Redirection> needRedirect(ClientInfo client) {
    try {
      if (table.state() != LoginTable.State.CONFIRMED) {
        return Optional.empty();
      }
      Optional<LoginRecord> login =
          table.lookup(client.getMetadataOrDefault(MqttLoginAuthProvider.USER_ID_KEY, ""));
      if (login.isEmpty()) {
        metrics.disconnect(Disconnect.REMOVED);
        return CLOSE;
      }
      String stamped = client.getMetadataOrDefault(MqttLoginAuthProvider.FINGERPRINT_ATTR, null);
      if (!login.get().fingerprint().equals(stamped)) {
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
