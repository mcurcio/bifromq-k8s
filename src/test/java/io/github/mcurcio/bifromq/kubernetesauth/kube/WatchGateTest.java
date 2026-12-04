package io.github.mcurcio.bifromq.kubernetesauth.kube;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class WatchGateTest {

  @Test
  void appliesEventsUntilShut() {
    WatchGate gate = new WatchGate();
    List<String> applied = new ArrayList<>();
    gate.apply(() -> applied.add("before"));
    gate.shut();
    gate.apply(() -> applied.add("after"));
    assertEquals(List.of("before"), applied);
  }

  @Test
  void shutWaitsForAnEventInFlight() throws Exception {
    WatchGate gate = new WatchGate();
    CountDownLatch inEvent = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    List<String> order = new java.util.concurrent.CopyOnWriteArrayList<>();
    Thread http =
        new Thread(
            () ->
                gate.apply(
                    () -> {
                      inEvent.countDown();
                      try {
                        release.await();
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      order.add("event applied");
                    }));
    http.start();
    assertTrue(inEvent.await(5, TimeUnit.SECONDS));
    Thread reader =
        new Thread(
            () -> {
              gate.shut();
              order.add("gate shut");
            });
    reader.start();
    reader.join(200);
    // The read loop is held while the late event is being applied.
    assertTrue(reader.isAlive());
    assertFalse(order.contains("gate shut"));
    release.countDown();
    reader.join(5_000);
    http.join(5_000);
    assertEquals(List.of("event applied", "gate shut"), order);
  }
}
