package io.github.mcurcio.bifromq.k8s.core;

/**
 * Whether one of the plugin's extensions was built: set once, by the extension itself, as the last step
 * of its constructor, and never cleared. The broker builds each extension on its own and skips one that
 * fails to build (for the login check, it then falls back to its development one, which admits
 * everyone). So nothing but the extension's own successful construction may say that it was built; the
 * MQTT protocols are switched on from the login check's flag (see {@code MqttLoginSettingProvider}).
 */
public final class Built {

  private volatile boolean marked;

  /** Records that the extension was built. Called only at the end of its constructor. */
  public void mark() {
    marked = true;
  }

  public boolean marked() {
    return marked;
  }
}
