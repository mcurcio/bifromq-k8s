package io.github.mcurcio.bifromq.kubernetesauth;

import org.apache.bifromq.plugin.BifroMQPlugin;
import org.apache.bifromq.plugin.BifroMQPluginDescriptor;

/**
 * The plugin (Plugin-Id {@code bifromq-kubernetes-auth}). BifroMQ makes one {@link MqttLoginContext}
 * for it and hands that context to both extensions: {@link MqttLoginAuthProvider} and {@link
 * MqttLoginClientBalancer}.
 */
public final class MqttLoginPlugin extends BifroMQPlugin<MqttLoginContext> {

  public MqttLoginPlugin(BifroMQPluginDescriptor descriptor) {
    super(descriptor);
  }
}
