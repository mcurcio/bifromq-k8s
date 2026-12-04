package io.github.mcurcio.bifromq.kubernetesauth;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.github.mcurcio.bifromq.kubernetesauth.core.LoginTable;
import io.github.mcurcio.bifromq.kubernetesauth.core.Settings;
import io.github.mcurcio.bifromq.kubernetesauth.kube.LoginWatcher;
import io.github.mcurcio.bifromq.kubernetesauth.kube.PluginMetrics;
import io.github.mcurcio.bifromq.kubernetesauth.kube.StatusServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import org.apache.bifromq.plugin.BifroMQPluginContext;
import org.apache.bifromq.plugin.BifroMQPluginDescriptor;

/**
 * The state both extensions share: the {@link Settings}, one {@link LoginTable} and its metrics.
 * {@link #init()} runs on a thread whose context class loader is the plugin's (BifroMQPlugin.start);
 * the watch and status threads are made there, so they carry it too.
 */
public class MqttLoginContext extends BifroMQPluginContext {

  private final Clock clock = Clock.systemUTC();
  private final LoginTable table = new LoginTable(clock);
  private final PluginMetrics metrics = new PluginMetrics(table);
  private volatile Settings settings;
  private KubernetesClient client;
  private LoginWatcher watcher;
  private StatusServer status;

  public MqttLoginContext(BifroMQPluginDescriptor descriptor) {
    super(descriptor);
  }

  @Override
  protected void init() {
    try {
      settings = Settings.fromEnvironment();
      status = new StatusServer(table, metrics, settings.statusPort());
      client = LoginWatcher.clientFor(Config.autoConfigure(null));
      watcher = new LoginWatcher(client, settings.group(), settings.namespace(), table, metrics, clock);
      watcher.start();
    } catch (IOException e) {
      close();
      throw new UncheckedIOException(e);
    } catch (RuntimeException e) {
      close();
      throw e;
    }
  }

  @Override
  protected void close() {
    if (watcher != null) {
      watcher.close();
    }
    if (client != null) {
      client.close();
    }
    if (status != null) {
      status.close();
    }
  }

  /** The settings read at init; null before init (tests set them through {@link #settings(Settings)}). */
  public Settings settings() {
    return settings;
  }

  void settings(Settings settings) {
    this.settings = settings;
  }

  public LoginTable table() {
    return table;
  }

  public PluginMetrics metrics() {
    return metrics;
  }
}
