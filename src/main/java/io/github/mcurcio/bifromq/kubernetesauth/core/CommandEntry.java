package io.github.mcurcio.bifromq.kubernetesauth.core;

import java.util.List;

/** Command topics (MQTT filters, each inside {@code tree}) a login may send to. */
public record CommandEntry(String tree, List<String> topics) {

  public CommandEntry {
    topics = List.copyOf(topics);
  }
}
