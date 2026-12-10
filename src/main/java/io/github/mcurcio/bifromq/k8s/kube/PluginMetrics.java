package io.github.mcurcio.bifromq.k8s.kube;

import io.github.mcurcio.bifromq.k8s.core.AclEntry;
import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import io.github.mcurcio.bifromq.k8s.core.StartUp;
import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.GaugeWithCallback;
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;

/**
 * The plugin's metrics, in their own registry (never the client library's default one), served in
 * Prometheus text format by {@link StatusServer}. Every labelled series exists from the start at 0,
 * so an alert on a rate sees the first refusal.
 */
public final class PluginMetrics {

  /** Why a login was refused (label {@code reason}). */
  public enum AuthRefusal {
    /** The plugin could not start ({@link StartUp}). */
    BROKEN,
    NOT_READY,
    NO_CREDENTIALS,
    CLIENT_ID_MISMATCH,
    UNKNOWN_LOGIN,
    BAD_PASSWORD,
    ERROR;

    String label() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** The checked action (label {@code action}), in the MqttLogin type's words where it has them. */
  public enum Action {
    PUBLISH(AclEntry.value(AclEntry.Action.PUBLISH)),
    SUBSCRIBE(AclEntry.value(AclEntry.Action.SUBSCRIBE)),
    CONNECT("connect");

    private final String label;

    Action(String label) {
      this.label = label;
    }

    String label() {
      return label;
    }
  }

  /** Why a permission check was denied (label {@code reason}). */
  public enum PermissionRefusal {
    /** The plugin could not start ({@link StartUp}). */
    BROKEN,
    UNKNOWN_LOGIN,
    ROTATED,
    NOT_GRANTED,
    ERROR;

    String label() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** Why a connection was told to disconnect (label {@code reason}). */
  public enum Disconnect {
    REMOVED,
    ROTATED;

    String label() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  private final PrometheusRegistry registry = new PrometheusRegistry();
  private final PrometheusTextFormatWriter writer = PrometheusTextFormatWriter.create();
  private final Counter authRefusals;
  private final Counter permissionRefusals;
  private final Counter disconnects;
  private final Counter disconnectCheckErrors;
  private final Counter fullReads;

  public PluginMetrics(LoginTable table, StartUp startUp) {
    authRefusals =
        Counter.builder()
            .name("mqtt_login_auth_refusals_total")
            .help("Logins refused, by reason.")
            .labelNames("reason")
            .register(registry);
    for (AuthRefusal reason : AuthRefusal.values()) {
      authRefusals.initLabelValues(reason.label());
    }
    permissionRefusals =
        Counter.builder()
            .name("mqtt_login_permission_refusals_total")
            .help("Permission checks denied, by action and reason.")
            .labelNames("action", "reason")
            .register(registry);
    for (Action action : Action.values()) {
      for (PermissionRefusal reason : PermissionRefusal.values()) {
        permissionRefusals.initLabelValues(action.label(), reason.label());
      }
    }
    disconnects =
        Counter.builder()
            .name("mqtt_login_disconnects_total")
            .help("Open connections the disconnect check told the broker to close, by reason.")
            .labelNames("reason")
            .register(registry);
    for (Disconnect reason : Disconnect.values()) {
      disconnects.initLabelValues(reason.label());
    }
    disconnectCheckErrors =
        Counter.builder()
            .name("mqtt_login_disconnect_check_errors_total")
            .help("Disconnect checks that failed (the broker then keeps the connection).")
            .register(registry);
    fullReads =
        Counter.builder()
            .name("mqtt_login_full_reads_total")
            .help("Full reads (list) of the MqttLogin objects, by result.")
            .labelNames("result")
            .register(registry);
    fullReads.initLabelValues("success");
    fullReads.initLabelValues("failure");

    gauge(
        "mqtt_login_broken",
        "1 when the plugin could not start: it refuses every login (the reason is on /ready).",
        () -> bit(startUp.failed()));
    gauge("mqtt_login_first_read_done", "1 once the first full read is done.", () -> bit(table.firstReadDone()));
    gauge(
        "mqtt_login_table_confirmed",
        "1 while the table is confirmed (full read, then a live watch).",
        () -> bit(table.state() == LoginTable.State.CONFIRMED));
    gauge(
        "mqtt_login_table_age_seconds",
        "Seconds since a full read or a bookmark last confirmed the table (NaN before the first).",
        () -> table.age().map(age -> age.toMillis() / 1000.0).orElse(Double.NaN));
    gauge("mqtt_login_logins", "Logins in the table.", () -> table.size());
    gauge(
        "mqtt_login_invalid_objects",
        "MqttLogin objects that break the schema (they give no rights).",
        () -> table.invalidObjects().size());
    gauge(
        "mqtt_login_conflicting_objects",
        "MqttLogin objects claiming a client id another object claims (they give no rights).",
        () -> table.conflictingObjects().size());
  }

  public void authRefusal(AuthRefusal reason) {
    authRefusals.labelValues(reason.label()).inc();
  }

  public void permissionRefusal(Action action, PermissionRefusal reason) {
    permissionRefusals.labelValues(action.label(), reason.label()).inc();
  }

  public void disconnect(Disconnect reason) {
    disconnects.labelValues(reason.label()).inc();
  }

  public void disconnectCheckError() {
    disconnectCheckErrors.inc();
  }

  public void fullRead(boolean success) {
    fullReads.labelValues(success ? "success" : "failure").inc();
  }

  /** The Content-Type of {@link #writeTo}. */
  public String contentType() {
    return writer.getContentType();
  }

  /** Writes every metric in Prometheus text format. */
  public void writeTo(OutputStream out) throws IOException {
    writer.write(out, registry.scrape());
  }

  private void gauge(String name, String help, java.util.function.DoubleSupplier value) {
    GaugeWithCallback.builder()
        .name(name)
        .help(help)
        .callback(callback -> callback.call(value.getAsDouble()))
        .register(registry);
  }

  private static double bit(boolean value) {
    return value ? 1 : 0;
  }
}
