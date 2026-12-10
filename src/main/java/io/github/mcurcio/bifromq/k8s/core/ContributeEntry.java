package io.github.mcurcio.bifromq.k8s.core;

/**
 * A shared tree a login contributes to. It may listen on {@code statusTopic}, and send (never to
 * {@code statusTopic}) under its own node only: {@code <tree>/<component>/<its client id>/...},
 * the Home Assistant discovery layout {@code <prefix>/<component>/<node_id>/...}. With {@code
 * anyNode} it may send anywhere in {@code tree} instead, for a bridge whose devices each publish
 * under their own node id.
 */
public record ContributeEntry(String tree, String statusTopic, boolean anyNode) {}
