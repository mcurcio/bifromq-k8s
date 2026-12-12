package io.github.mcurcio.bifromq.k8s;

import org.apache.bifromq.plugin.BifroMQPlugin;
import org.apache.bifromq.plugin.BifroMQPluginDescriptor;

/**
 * The plugin (Plugin-Id {@code bifromq-k8s}). BifroMQ makes one {@link MqttLoginContext}
 * for it and hands that context to each of its extensions: {@link MqttLoginAuthProvider}, {@link
 * MqttLoginClientBalancer} and {@link MqttLoginSettingProvider}.
 */
public final class MqttLoginPlugin extends BifroMQPlugin<MqttLoginContext> {

  public MqttLoginPlugin(BifroMQPluginDescriptor descriptor) {
    super(descriptor);
  }
}
