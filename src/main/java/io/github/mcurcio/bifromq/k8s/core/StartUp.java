package io.github.mcurcio.bifromq.k8s.core;

import java.util.Optional;

/**
 * Whether the plugin started. A start-up error never fails the plugin itself: a broker whose auth
 * plugin failed to start falls back to its development auth provider, which accepts every login. The
 * error is recorded here instead, for the life of the broker, and while it is every login and every
 * permission check is refused.
 */
public final class StartUp {

  private volatile String failure;

  /** Records why the plugin could not start. {@code reason} is served on {@code /ready}: no secrets. */
  public void fail(String reason) {
    // Never null: a failure without a message still refuses.
    failure = reason == null ? "unknown error" : reason;
  }

  /** Why the plugin could not start, or empty. */
  public Optional<String> failure() {
    return Optional.ofNullable(failure);
  }

  public boolean failed() {
    return failure != null;
  }
}
