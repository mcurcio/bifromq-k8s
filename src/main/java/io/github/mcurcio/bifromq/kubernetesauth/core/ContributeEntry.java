package io.github.mcurcio.bifromq.kubernetesauth.core;

/**
 * A shared tree a login contributes to: it may send anywhere in {@code tree} except {@code
 * statusTopic}, and listen on {@code statusTopic}.
 */
public record ContributeEntry(String tree, String statusTopic) {}
