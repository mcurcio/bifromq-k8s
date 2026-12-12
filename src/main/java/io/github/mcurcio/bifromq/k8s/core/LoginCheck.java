package io.github.mcurcio.bifromq.k8s.core;

/**
 * Whether the plugin's login check is running: set once, by the login check itself, as the last step of
 * its construction, and never cleared. The broker builds each extension on its own and skips one that
 * fails to build, falling back to its development login check, which admits everyone. So nothing but the
 * login check's own successful construction may say that it runs; the MQTT protocols are switched on
 * from this (see {@code MqttLoginSettingProvider}).
 */
public final class LoginCheck {

  private volatile boolean running;

  /** Records that the login check was built. Called only at the end of its constructor. */
  public void markRunning() {
    running = true;
  }

  public boolean running() {
    return running;
  }
}
