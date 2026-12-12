package io.github.mcurcio.bifromq.k8s;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.github.mcurcio.bifromq.k8s.core.Built;
import io.github.mcurcio.bifromq.k8s.core.FailSafeSettings;
import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import io.github.mcurcio.bifromq.k8s.core.Settings;
import io.github.mcurcio.bifromq.k8s.core.StartUp;
import io.github.mcurcio.bifromq.k8s.kube.LoginWatcher;
import io.github.mcurcio.bifromq.k8s.kube.PluginMetrics;
import io.github.mcurcio.bifromq.k8s.kube.StatusServer;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.apache.bifromq.plugin.BifroMQPluginContext;
import org.apache.bifromq.plugin.BifroMQPluginDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The state the extensions share: the {@link Settings}, one {@link LoginTable}, whether the plugin
 * started ({@link StartUp}), whether its login check and its setting provider were built ({@link
 * Built}) and the metrics. BifroMQ makes one context per plugin and hands it to every extension it
 * builds. {@link #init()} runs on a thread whose context class loader is the plugin's
 * (BifroMQPlugin.start); the watch and status threads are made there, so they carry it too.
 */
public class MqttLoginContext extends BifroMQPluginContext {

  private static final Logger LOG = LoggerFactory.getLogger(MqttLoginContext.class);

  private final Clock clock = Clock.systemUTC();
  private final LoginTable table = new LoginTable(clock);
  private final StartUp startUp = new StartUp();
  private final Built loginCheckBuilt = new Built();
  private final Built settingProviderBuilt = new Built();
  private final PluginMetrics metrics = new PluginMetrics(table, startUp);
  private volatile Settings settings;
  private KubernetesClient client;
  private LoginWatcher watcher;
  private StatusServer status;

  public MqttLoginContext(BifroMQPluginDescriptor descriptor) {
    super(descriptor);
  }

  /** Starts the plugin. Never throws: a start-up error leaves it running and refusing (see {@link StartUp}). */
  @Override
  protected void init() {
    start(System.getenv(), Settings.NAMESPACE_FILE, System::getProperty);
  }

  void start(Map<String, String> env, Path namespaceFile, Function<String, String> systemProperty) {
    int port = Settings.statusPortOrDefault(env);
    try {
      // First, so that /ready can say why anything after it failed.
      status = new StatusServer(table, startUp, metrics, port);
    } catch (Throwable t) {
      fail("the status server could not start on port " + port + " (" + t + ")", t);
      return;
    }
    // Before anything else is trusted: without these the broker admits everyone whenever the login
    // check does not load. This plugin cannot close that, only refuse its own logins and say why.
    Optional<String> unsafe =
        FailSafeSettings.problem(
            MqttLoginSettingProvider.PROTOCOLS.stream().map(Enum::name).toList(), systemProperty);
    if (unsafe.isPresent()) {
      fail(unsafe.get(), null);
      return;
    }
    try {
      settings = Settings.fromEnvironment(env, namespaceFile);
    } catch (Throwable t) {
      fail(t.getMessage(), t);
      return;
    }
    try {
      client = client();
      watcher = new LoginWatcher(client, settings.group(), settings.namespace(), table, metrics, clock);
      watcher.start();
    } catch (Throwable t) {
      // The error may quote the client's configuration, so only its type is served on /ready.
      fail("the Kubernetes client could not start (" + t.getClass().getName() + "); see the broker's standard output", t);
    }
  }

  /** The Kubernetes client, from the standard configuration (tests replace it). */
  KubernetesClient client() {
    return LoginWatcher.clientFor(Config.autoConfigure(null));
  }

  /**
   * Called by {@link MqttLoginAuthProvider}'s constructor. The broker builds its setting providers
   * before its auth providers (its AuthProviderManager is built with the SettingProviderManager), so a
   * setting provider not built by now never will be: the protocols would stay off whatever the login
   * check says, an outage that {@code /ready} must show.
   */
  void requireSettingProvider() {
    if (!settingProviderBuilt.marked()) {
      fail(
          "the broker did not build MqttLoginSettingProvider, so every MQTT protocol stays off; see the"
              + " broker's plugin log",
          null);
    }
  }

  private void fail(String reason, Throwable cause) {
    startUp.fail(reason);
    LOG.error("bifromq-k8s could not start and refuses every login and permission check: {}", reason, cause);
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

  /**
   * The settings read at init; null before init, and when the plugin could not start before they were
   * read (tests set them through {@link #settings(Settings)}).
   */
  public Settings settings() {
    return settings;
  }

  void settings(Settings settings) {
    this.settings = settings;
  }

  public LoginTable table() {
    return table;
  }

  public StartUp startUp() {
    return startUp;
  }

  /** Set by {@link MqttLoginAuthProvider}'s constructor alone; nothing at plugin level sets it. */
  public Built loginCheckBuilt() {
    return loginCheckBuilt;
  }

  /** Set by {@link MqttLoginSettingProvider}'s constructor alone. */
  public Built settingProviderBuilt() {
    return settingProviderBuilt;
  }

  public PluginMetrics metrics() {
    return metrics;
  }
}
