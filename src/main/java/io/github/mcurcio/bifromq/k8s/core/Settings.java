package io.github.mcurcio.bifromq.k8s.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The plugin's configuration, read from environment variables. Every key has a working default; a
 * bad value is refused with an error that names the key; the plugin then runs but refuses every login.
 *
 * @param group the API group of the MqttLogin type the plugin watches ({@value #GROUP_KEY})
 * @param namespace the namespace whose MqttLogin objects are logins ({@value #NAMESPACE_KEY})
 * @param tenantId the BifroMQ tenant every accepted login gets ({@value #TENANT_ID_KEY})
 * @param statusPort the port of {@code /ready} and {@code /metrics} ({@value #STATUS_PORT_KEY})
 */
public record Settings(String group, String namespace, String tenantId, int statusPort) {

  public static final String GROUP_KEY = "MQTTLOGIN_API_GROUP";
  public static final String NAMESPACE_KEY = "MQTTLOGIN_NAMESPACE";
  public static final String TENANT_ID_KEY = "MQTTLOGIN_TENANT_ID";
  public static final String STATUS_PORT_KEY = "MQTTLOGIN_STATUS_PORT";

  public static final String DEFAULT_GROUP = "mqtt.mcurcio.github.io";
  public static final String DEFAULT_TENANT_ID = "default";
  public static final int DEFAULT_STATUS_PORT = 9180;

  private static final int MAX_PORT = 65535;

  /** The pod's own namespace, written by Kubernetes beside the service-account token. */
  public static final Path NAMESPACE_FILE =
      Path.of("/var/run/secrets/kubernetes.io/serviceaccount/namespace");

  /** A DNS subdomain (RFC 1123), as Kubernetes requires of an API group. */
  private static final Pattern DNS_SUBDOMAIN =
      Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*");

  /** A DNS label (RFC 1123), as Kubernetes requires of a namespace name. */
  private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?");

  public Settings {
    if (group == null || group.length() > 253 || !DNS_SUBDOMAIN.matcher(group).matches()
        || !group.contains(".")) {
      throw refused(GROUP_KEY, group, "a DNS subdomain with at least one dot, such as mqtt.example.com");
    }
    if (namespace == null || namespace.length() > 63 || !DNS_LABEL.matcher(namespace).matches()) {
      throw refused(NAMESPACE_KEY, namespace, "a Kubernetes namespace name (a DNS label)");
    }
    if (tenantId == null || tenantId.isBlank() || !tenantId.equals(tenantId.strip())) {
      throw refused(TENANT_ID_KEY, tenantId, "a non-empty tenant id without surrounding spaces");
    }
    if (statusPort < 1 || statusPort > MAX_PORT) {
      throw refused(STATUS_PORT_KEY, String.valueOf(statusPort), "a port from 1 to 65535");
    }
  }

  /** The settings of the running broker: its environment and the pod's namespace file. */
  public static Settings fromEnvironment() {
    return fromEnvironment(System.getenv(), NAMESPACE_FILE);
  }

  /**
   * Reads the settings from {@code env}. An unset key takes its default; a key set to an empty
   * string is a bad value, not a default. With {@value #NAMESPACE_KEY} unset, the namespace is the
   * content of {@code namespaceFile}; with neither, this fails.
   */
  public static Settings fromEnvironment(Map<String, String> env, Path namespaceFile) {
    String group = env.getOrDefault(GROUP_KEY, DEFAULT_GROUP);
    String tenantId = env.getOrDefault(TENANT_ID_KEY, DEFAULT_TENANT_ID);
    int statusPort = port(env.get(STATUS_PORT_KEY));
    String namespace = env.containsKey(NAMESPACE_KEY) ? env.get(NAMESPACE_KEY) : podNamespace(namespaceFile);
    return new Settings(group, namespace, tenantId, statusPort);
  }

  /**
   * The port in {@code env}, or the default when it holds a bad one: where the status server goes, so
   * that it can report any bad setting, its own port included.
   */
  public static int statusPortOrDefault(Map<String, String> env) {
    try {
      int port = port(env.get(STATUS_PORT_KEY));
      return port < 1 || port > MAX_PORT ? DEFAULT_STATUS_PORT : port;
    } catch (IllegalArgumentException e) {
      return DEFAULT_STATUS_PORT;
    }
  }

  private static int port(String value) {
    if (value == null) {
      return DEFAULT_STATUS_PORT;
    }
    try {
      return Integer.parseInt(value.strip());
    } catch (NumberFormatException e) {
      throw refused(STATUS_PORT_KEY, value, "a port from 1 to 65535");
    }
  }

  private static String podNamespace(Path namespaceFile) {
    if (!Files.isRegularFile(namespaceFile)) {
      throw new IllegalArgumentException(
          NAMESPACE_KEY + " is not set and " + namespaceFile
              + " does not exist (it does in a pod with a service account): set " + NAMESPACE_KEY);
    }
    try {
      String namespace = Files.readString(namespaceFile, StandardCharsets.UTF_8).strip();
      if (namespace.isEmpty()) {
        throw new IllegalArgumentException(
            NAMESPACE_KEY + " is not set and " + namespaceFile + " is empty: set " + NAMESPACE_KEY);
      }
      return namespace;
    } catch (IOException e) {
      throw new UncheckedIOException(
          NAMESPACE_KEY + " is not set and " + namespaceFile + " cannot be read", e);
    }
  }

  private static IllegalArgumentException refused(String key, String value, String wanted) {
    return new IllegalArgumentException(key + "=" + (value == null ? "(null)" : "'" + value + "'")
        + " is not valid: want " + wanted);
  }
}
