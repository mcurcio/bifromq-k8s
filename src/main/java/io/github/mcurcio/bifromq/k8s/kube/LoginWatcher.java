package io.github.mcurcio.bifromq.k8s.kube;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ListOptionsBuilder;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.Watch;
import io.fabric8.kubernetes.client.Watcher;
import io.fabric8.kubernetes.client.WatcherException;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.jdkhttp.JdkHttpClientFactory;
import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps the {@link LoginTable} in step with the MqttLogin objects of one namespace, under the
 * configured API group (the CRD may be installed under any group; {@code MQTTLOGIN_API_GROUP}
 * names it): a full read
 * (list), then a watch from that read's resource version with bookmarks. A bookmark confirms the
 * table. A watch error or close, or a failed read (a 404 when the type is gone included), marks the
 * table stale (kept, never emptied); the read is retried with a back-off from {@link #BACKOFF_MIN}
 * to {@link #BACKOFF_MAX}. Every {@link #FULL_READ_INTERVAL} the watch is restarted from a new full
 * read, the backstop for a watch that hangs without closing.
 *
 * <p>The watch is the only thing that reconnects: the client it is given must not reconnect watches
 * itself ({@link #clientFor}), so a lost watch is always seen and always followed by a full read.
 */
public final class LoginWatcher implements AutoCloseable {

  public static final String VERSION = "v2";
  public static final String PLURAL = "mqttlogins";
  public static final String KIND = "MqttLogin";

  public static final Duration BACKOFF_MIN = Duration.ofSeconds(1);
  public static final Duration BACKOFF_MAX = Duration.ofSeconds(30);
  public static final Duration FULL_READ_INTERVAL = Duration.ofSeconds(300);

  /** The MqttLogin type under {@code group}. */
  static ResourceDefinitionContext resource(String group) {
    return new ResourceDefinitionContext.Builder()
        .withGroup(group)
        .withVersion(VERSION)
        .withPlural(PLURAL)
        .withKind(KIND)
        .withNamespaced(true)
        .build();
  }

  /** How many causes of an error are logged. */
  private static final int MAX_CAUSES = 8;

  /** Timings; tests shorten them, production uses the constants above. */
  record Timing(Duration backoffMin, Duration backoffMax, Duration fullReadInterval) {
    static final Timing DEFAULT = new Timing(BACKOFF_MIN, BACKOFF_MAX, FULL_READ_INTERVAL);
  }

  private enum Signal {
    WATCH_LOST,
    CLOSE
  }

  private final KubernetesClient client;
  private final ResourceDefinitionContext resource;
  private final String namespace;
  private final LoginTable table;
  private final PluginMetrics metrics;
  private final ProblemLog problems;
  private final Clock clock;
  private final Timing timing;
  private final Logger log;
  private final BlockingQueue<Signal> signals = new LinkedBlockingQueue<>();
  private volatile boolean closed;
  private Thread thread;

  public LoginWatcher(
      KubernetesClient client,
      String group,
      String namespace,
      LoginTable table,
      PluginMetrics metrics,
      Clock clock) {
    this(client, group, namespace, table, metrics, clock, Timing.DEFAULT, LoggerFactory.getLogger(LoginWatcher.class));
  }

  LoginWatcher(
      KubernetesClient client,
      String group,
      String namespace,
      LoginTable table,
      PluginMetrics metrics,
      Clock clock,
      Timing timing,
      Logger log) {
    this.client = client;
    this.resource = resource(group);
    this.namespace = namespace;
    this.table = table;
    this.metrics = metrics;
    this.problems = new ProblemLog(table, log::warn, log::info);
    this.log = log;
    this.clock = clock;
    this.timing = timing;
  }

  /**
   * A client on the JDK HTTP client that neither reconnects watches nor retries requests on its
   * own: this class owns both, through a full read and its back-off.
   */
  public static KubernetesClient clientFor(Config base) {
    Config config =
        new ConfigBuilder(base).withWatchReconnectLimit(0).withRequestRetryBackoffLimit(0).build();
    return new KubernetesClientBuilder()
        .withConfig(config)
        .withHttpClientFactory(new JdkHttpClientFactory())
        .build();
  }

  /** Starts the read-and-watch loop on a thread made here. */
  public synchronized void start() {
    if (thread != null) {
      throw new IllegalStateException("already started");
    }
    thread = new PluginThreads("mqtt-login-watcher").newThread(this::run);
    thread.start();
  }

  @Override
  public void close() {
    closed = true;
    signals.offer(Signal.CLOSE);
    Thread t;
    synchronized (this) {
      t = thread;
    }
    if (t != null) {
      try {
        t.join(TimeUnit.SECONDS.toMillis(5));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private void run() {
    Duration backoff = timing.backoffMin();
    while (!closed) {
      signals.clear();
      String resourceVersion;
      try {
        GenericKubernetesResourceList list =
            client.genericKubernetesResources(resource).inNamespace(namespace).list();
        resourceVersion = list.getMetadata().getResourceVersion();
        Map<String, Map<String, Object>> specs = new HashMap<>();
        for (GenericKubernetesResource item : list.getItems()) {
          if (!deleted(item)) {
            specs.put(key(item), spec(item));
          }
        }
        table.replaceAll(specs, clock.instant());
        problems.update();
        metrics.fullRead(true);
      } catch (RuntimeException e) {
        metrics.fullRead(false);
        table.markStale();
        log.warn("Full read of {} in {} failed: {}; retrying in {}", PLURAL, namespace, describe(e), backoff);
        if (await(backoff) == Signal.CLOSE) {
          return;
        }
        backoff = next(backoff);
        continue;
      }

      long watchStarted = System.nanoTime();
      Signal signal;
      Watch watch = null;
      WatchGate gate = new WatchGate();
      try {
        watch = watch(resourceVersion, gate);
        signal = await(timing.fullReadInterval());
      } catch (RuntimeException e) {
        log.warn("Watch of {} in {} failed to start: {}", PLURAL, namespace, describe(e));
        signal = Signal.WATCH_LOST;
      } finally {
        // Before the next full read: a late event of this watch must not land after it.
        gate.shut();
        if (watch != null) {
          watch.close();
        }
      }
      if (signal == Signal.CLOSE) {
        return;
      }
      if (signal == Signal.WATCH_LOST) {
        table.markStale();
        // A watch that lived past the longest back-off was healthy: start over from the shortest.
        if (Duration.ofNanos(System.nanoTime() - watchStarted).compareTo(timing.backoffMax()) > 0) {
          backoff = timing.backoffMin();
        }
        if (await(backoff) == Signal.CLOSE) {
          return;
        }
        backoff = next(backoff);
      } else {
        // The periodic backstop: restart from a new full read.
        backoff = timing.backoffMin();
      }
    }
  }

  private Watch watch(String resourceVersion, WatchGate gate) {
    ListOptions options =
        new ListOptionsBuilder()
            .withResourceVersion(resourceVersion)
            .withAllowWatchBookmarks(true)
            .build();
    return client
        .genericKubernetesResources(resource)
        .inNamespace(namespace)
        .watch(
            options,
            new Watcher<>() {
              @Override
              public void eventReceived(Action action, GenericKubernetesResource resource) {
                gate.apply(
                    () -> {
                      switch (action) {
                        case ADDED, MODIFIED -> {
                          if (deleted(resource)) {
                            table.remove(key(resource));
                          } else {
                            table.upsert(key(resource), spec(resource));
                          }
                          problems.update();
                        }
                        case DELETED -> {
                          table.remove(key(resource));
                          problems.update();
                        }
                        case BOOKMARK -> table.confirm(clock.instant());
                        case ERROR -> lost();
                      }
                    });
              }

              @Override
              public void onClose(WatcherException cause) {
                log.warn("Watch of {} in {} closed: {}", PLURAL, namespace, describe(cause));
                gate.apply(LoginWatcher.this::lost);
              }

              @Override
              public void onClose() {
                // Closed by us (the backstop or shutdown): nothing to do.
              }
            });
  }

  private void lost() {
    table.markStale();
    signals.offer(Signal.WATCH_LOST);
  }

  /** Waits up to {@code timeout} for a signal; null when none came. */
  private Signal await(Duration timeout) {
    if (closed) {
      return Signal.CLOSE;
    }
    try {
      Signal signal = signals.poll(timeout.toNanos(), TimeUnit.NANOSECONDS);
      return closed ? Signal.CLOSE : signal;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      closed = true;
      return Signal.CLOSE;
    }
  }

  private Duration next(Duration backoff) {
    Duration doubled = backoff.multipliedBy(2);
    return doubled.compareTo(timing.backoffMax()) > 0 ? timing.backoffMax() : doubled;
  }

  /**
   * The error and its causes by type, with the API server's status code. Never their messages:
   * fabric8 quotes a watch event it cannot read, password hash included.
   */
  private static String describe(Throwable error) {
    return Stream.iterate(error, Objects::nonNull, Throwable::getCause)
        .limit(MAX_CAUSES)
        .map(
            t ->
                t instanceof KubernetesClientException k && k.getCode() > 0
                    ? t.getClass().getSimpleName() + " (" + k.getCode() + ")"
                    : t.getClass().getSimpleName())
        .collect(Collectors.joining(", caused by "));
  }

  /**
   * True once the object's deletion was asked for: it counts as removed from then on, so a finalizer
   * that holds the object back does not keep its login working.
   */
  private static boolean deleted(GenericKubernetesResource resource) {
    return resource.getMetadata().getDeletionTimestamp() != null;
  }

  /** The object's key in the table: namespace/name. */
  private String key(GenericKubernetesResource resource) {
    ObjectMeta meta = resource.getMetadata();
    String objectNamespace = meta.getNamespace() == null ? namespace : meta.getNamespace();
    return objectNamespace + "/" + meta.getName();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> spec(GenericKubernetesResource resource) {
    Object spec = resource.getAdditionalProperties().get("spec");
    // Anything but an object is passed on as null: the validator calls it invalid.
    return spec instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
  }
}
