package io.github.mcurcio.bifromq.kubernetesauth.kube;

/**
 * Lets one watch's events reach the table only while that watch is current. The watch's callbacks
 * run on the HTTP client's thread, so an event can still be in flight when the read loop closes the
 * watch and starts the next full read; once {@link #shut()} returns, no event of this watch is being
 * applied and none will be, so a late event can never overwrite the newer read.
 */
final class WatchGate {

  private boolean open = true;

  /** Runs {@code event} unless the gate is shut; holds off {@link #shut()} while it runs. */
  synchronized void apply(Runnable event) {
    if (open) {
      event.run();
    }
  }

  /** Shuts the gate, after any event being applied has finished. */
  synchronized void shut() {
    open = false;
  }
}
