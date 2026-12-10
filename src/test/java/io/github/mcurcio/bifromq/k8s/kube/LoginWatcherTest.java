package io.github.mcurcio.bifromq.k8s.kube;

import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static io.github.mcurcio.bifromq.k8s.core.Specs.with;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ListMetaBuilder;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.WatchEvent;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import io.github.mcurcio.bifromq.k8s.core.MutableClock;
import io.github.mcurcio.bifromq.k8s.core.StartUp;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.event.SubstituteLoggingEvent;
import org.slf4j.helpers.MessageFormatter;
import org.slf4j.helpers.SubstituteLogger;

/**
 * The watcher against fabric8's mock API server (expectations, in order). The group is not the
 * default one, so every request path proves the configured group is the one watched.
 */
class LoginWatcherTest {

  private static final String GROUP = "mqtt.example.com";
  private static final String NS = "mqtt";
  private static final String LIST_PATH = "/apis/" + GROUP + "/v2/namespaces/mqtt/mqttlogins";
  private static final Duration WAIT = Duration.ofSeconds(10);
  /** How long a scripted watch stays open after its events (the mock closes it at the end). */
  private static final int OPEN_MS = 2_000;
  private static final LoginWatcher.Timing FAST =
      new LoginWatcher.Timing(Duration.ofMillis(50), Duration.ofMillis(400), Duration.ofSeconds(60));

  private KubernetesMockServer server;
  private KubernetesClient client;
  private LoginTable table;
  private PluginMetrics metrics;
  private LoginWatcher watcher;
  private final Queue<SubstituteLoggingEvent> logged = new ConcurrentLinkedQueue<>();

  @BeforeEach
  void setUp() {
    server = new KubernetesMockServer(false);
    server.init();
    client = LoginWatcher.clientFor(server.createClient().getConfiguration());
    table = new LoginTable(new MutableClock(Instant.parse("2026-12-03T12:00:00Z")));
    metrics = new PluginMetrics(table, new StartUp());
  }

  @AfterEach
  void tearDown() {
    if (watcher != null) {
      watcher.close();
    }
    client.close();
    server.destroy();
  }

  private void start(LoginWatcher.Timing timing) {
    watcher = new LoginWatcher(client, GROUP, NS, table, metrics, java.time.Clock.systemUTC(), timing,
            new SubstituteLogger("test", logged, false));
    watcher.start();
  }

  /** Everything the watcher logged, stack traces included, one event per line. */
  private String log() {
    StringWriter out = new StringWriter();
    PrintWriter lines = new PrintWriter(out);
    for (SubstituteLoggingEvent event : logged) {
      lines.println(
          event.getLevel() + " " + MessageFormatter.basicArrayFormat(event.getMessage(), event.getArgumentArray()));
      if (event.getThrowable() != null) {
        event.getThrowable().printStackTrace(lines);
      }
    }
    return out.toString();
  }

  private static GenericKubernetesResource object(String clientId, String resourceVersion) {
    return new GenericKubernetesResourceBuilder()
        .withApiVersion(GROUP + "/v2")
        .withKind("MqttLogin")
        .withNewMetadata()
        .withNamespace(NS)
        .withName(clientId)
        .withResourceVersion(resourceVersion)
        .endMetadata()
        .addToAdditionalProperties("spec", login(clientId))
        .build();
  }

  private static GenericKubernetesResourceList list(String resourceVersion, String... clientIds) {
    GenericKubernetesResourceList list = new GenericKubernetesResourceList();
    list.setApiVersion(GROUP + "/v2");
    list.setKind("MqttLoginList");
    list.setMetadata(new ListMetaBuilder().withResourceVersion(resourceVersion).build());
    for (String c : clientIds) {
      list.getItems().add(object(c, resourceVersion));
    }
    return list;
  }

  /** {@code clientId}'s object after its deletion was asked for, held back by a finalizer. */
  private static GenericKubernetesResource terminating(String clientId, String resourceVersion) {
    GenericKubernetesResource object = object(clientId, resourceVersion);
    object.getMetadata().setFinalizers(List.of("example.com/hold"));
    object.getMetadata().setDeletionTimestamp("2026-12-03T12:00:00Z");
    return object;
  }

  private static String watchPath(String resourceVersion) {
    return LIST_PATH + "?allowWatchBookmarks=true&resourceVersion=" + resourceVersion + "&watch=true";
  }

  private static GenericKubernetesResource bookmark(String resourceVersion) {
    return new GenericKubernetesResourceBuilder()
        .withApiVersion(GROUP + "/v2")
        .withKind("MqttLogin")
        .withNewMetadata()
        .withResourceVersion(resourceVersion)
        .endMetadata()
        .build();
  }

  private static void await(String what, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for: " + what);
      }
      Thread.sleep(10);
    }
  }

  private double fullReads(String result) {
    return MetricsText.value(
        metrics, "mqtt_login_full_reads_total{result=\"" + result + "\"}");
  }

  @Test
  void constants() {
    assertEquals(Duration.ofSeconds(1), LoginWatcher.BACKOFF_MIN);
    assertEquals(Duration.ofSeconds(30), LoginWatcher.BACKOFF_MAX);
    assertEquals(Duration.ofSeconds(300), LoginWatcher.FULL_READ_INTERVAL);
  }

  @Test
  void listThenWatch() throws Exception {
    server.expect().get().withPath(LIST_PATH).andReturn(200, list("10", "a")).once();
    server
        .expect()
        .get()
        .withPath(watchPath("10"))
        .andUpgradeToWebSocket()
        .open()
        .waitFor(200)
        .andEmit(new WatchEvent(object("b", "11"), "ADDED"))
        .waitFor(50)
        .andEmit(new WatchEvent(object("a", "12"), "DELETED"))
        .waitFor(50)
        .andEmit(new WatchEvent(bookmark("13"), "BOOKMARK"))
        .waitFor(OPEN_MS)
        .andEmit(new WatchEvent(bookmark("14"), "BOOKMARK"))
        .done()
        .once();
    start(FAST);

    await("first read", table::firstReadDone);
    assertEquals(LoginTable.State.CONFIRMED, table.state());
    Instant firstConfirmed = table.lastConfirmed().orElseThrow();
    await("b added", () -> table.lookup("b").isPresent());
    await("a deleted", () -> table.lookup("a").isEmpty());
    await("bookmark", () -> table.lastConfirmed().orElseThrow().isAfter(firstConfirmed));
    assertEquals(LoginTable.State.CONFIRMED, table.state());
    assertEquals(1.0, fullReads("success"));
  }

  @Test
  void anObjectBeingDeletedCountsAsRemoved() throws Exception {
    GenericKubernetesResourceList read = list("10", "a", "b");
    read.getItems().add(terminating("held", "10"));
    server.expect().get().withPath(LIST_PATH).andReturn(200, read).once();
    server
        .expect()
        .get()
        .withPath(watchPath("10"))
        .andUpgradeToWebSocket()
        .open()
        .waitFor(200)
        .andEmit(new WatchEvent(terminating("a", "11"), "MODIFIED"))
        .waitFor(OPEN_MS)
        .andEmit(new WatchEvent(bookmark("12"), "BOOKMARK"))
        .done()
        .once();
    start(FAST);

    await("first read", table::firstReadDone);
    assertTrue(table.lookup("held").isEmpty(), "in the full read");
    await("a removed while its finalizer holds it", () -> table.lookup("a").isEmpty());
    assertTrue(table.lookup("b").isPresent());
    assertEquals(1.0, fullReads("success"), "by the watch event, not a later read");
  }

  @Test
  void anObjectInvalidAtTheFirstReadIsLogged() throws Exception {
    GenericKubernetesResourceList read = list("10", "a", "bad");
    read.getItems().get(1).setAdditionalProperty("spec", with(login("bad"), "acl", "x"));
    server.expect().get().withPath(LIST_PATH).andReturn(200, read).once();
    server.expect().get().withPath(watchPath("10")).andUpgradeToWebSocket().open().waitFor(OPEN_MS).andEmit(
        new WatchEvent(bookmark("11"), "BOOKMARK")).done().once();
    start(FAST);

    await("the warning", () -> log().contains("WARN MqttLogin mqtt/bad gives no rights: acl is not a list"));
    assertFalse(log().contains("mqtt/a "), log());
  }

  @Test
  void anUnreadableWatchEventIsNotQuotedInTheLog() throws Exception {
    server.expect().get().withPath(LIST_PATH).andReturn(200, list("10", "a")).once();
    // An event whose object is not an MqttLogin: fabric8 quotes it whole in its exception.
    String hash = "sha256:" + "ab".repeat(32);
    server.expect().get().withPath(watchPath("10")).andUpgradeToWebSocket().open().waitFor(100).andEmit(
        "{\"type\":\"ADDED\",\"object\":{\"apiVersion\":\"v1\",\"kind\":\"Status\",\"spec\":{\"passwordHash\":\""
            + hash + "\"}}}").done().once();
    server.expect().get().withPath(LIST_PATH).andReturn(500, "boom").always();
    start(FAST);

    await("the watch closed and the read after it failed", () -> fullReads("failure") >= 1.0 && log().contains("retrying"));
    assertFalse(log().contains("abab"), log());
    assertTrue(log().contains("WARN Watch of mqttlogins in mqtt closed: WatcherException"), log());
    assertTrue(log().contains("KubernetesClientException (500)"), log());
  }

  @Test
  void aGoneTypeMakesTheTableStaleNotEmptyThenItResyncs() throws Exception {
    server.expect().get().withPath(LIST_PATH).andReturn(200, list("10", "a", "b")).once();
    // The watch closes at once: the type was deleted.
    server.expect().get().withPath(watchPath("10")).andUpgradeToWebSocket().open().waitFor(100).andEmit(
        new WatchEvent(
            new StatusBuilder().withCode(404).withReason("NotFound").withMessage("gone").build(), "ERROR"))
        .done()
        .once();
    // The re-read finds the type gone, twice.
    server
        .expect()
        .get()
        .withPath(LIST_PATH)
        .andReturn(404, new StatusBuilder().withCode(404).withReason("NotFound").build())
        .times(2);
    // Then the type is back with a changed set.
    server.expect().get().withPath(LIST_PATH).andReturn(200, list("20", "a", "c")).once();
    server.expect().get().withPath(watchPath("20")).andUpgradeToWebSocket().open().waitFor(OPEN_MS).andEmit(
        new WatchEvent(bookmark("21"), "BOOKMARK")).done().once();
    start(FAST);

    await("stale after the type went", () -> table.state() == LoginTable.State.STALE);
    assertTrue(table.lookup("a").isPresent());
    assertTrue(table.lookup("b").isPresent());
    await("two failed re-reads", () -> fullReads("failure") >= 2.0);
    assertEquals(LoginTable.State.STALE, table.state());
    assertEquals(2, table.size());

    await("confirmed again", () -> table.state() == LoginTable.State.CONFIRMED && table.lookup("c").isPresent());
    assertTrue(table.lookup("a").isPresent());
    // b left the re-read: its login is gone.
    assertTrue(table.lookup("b").isEmpty());
    assertEquals(2.0, fullReads("success"));
  }

  @Test
  void theBackstopReReadsInFull() throws Exception {
    server.expect().get().withPath(LIST_PATH).andReturn(200, list("10", "a")).once();
    // A watch that stays open and silent (hung) for longer than the test.
    server.expect().get().withPath(watchPath("10")).andUpgradeToWebSocket().open().waitFor(OPEN_MS).andEmit(
        new WatchEvent(bookmark("11"), "BOOKMARK")).done().once();
    // A change that watch never delivers.
    server.expect().get().withPath(LIST_PATH).andReturn(200, list("30", "a", "d")).once();
    server.expect().get().withPath(watchPath("30")).andUpgradeToWebSocket().open().waitFor(OPEN_MS).andEmit(
        new WatchEvent(bookmark("31"), "BOOKMARK")).done().once();
    long started = System.nanoTime();
    start(new LoginWatcher.Timing(Duration.ofMillis(50), Duration.ofMillis(400), Duration.ofMillis(300)));

    await("the backstop read", () -> table.lookup("d").isPresent());
    // Before the first watch could close on its own: the backstop, not a lost watch, re-read.
    assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < OPEN_MS);
    assertEquals(0.0, fullReads("failure"));
    assertEquals(LoginTable.State.CONFIRMED, table.state());
    assertEquals(2.0, fullReads("success"));
  }

  @Test
  void aFailedFirstReadStaysNotReady() throws Exception {
    server.expect().get().withPath(LIST_PATH).andReturn(500, "boom").always();
    start(FAST);
    await("a failed read", () -> fullReads("failure") >= 1.0);
    assertEquals(LoginTable.State.NOT_READ, table.state());
    assertEquals(0, table.size());
  }
}
