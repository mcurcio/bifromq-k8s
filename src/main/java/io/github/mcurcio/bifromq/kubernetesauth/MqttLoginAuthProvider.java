package io.github.mcurcio.bifromq.kubernetesauth;

import io.github.mcurcio.bifromq.kubernetesauth.core.LoginRecord;
import io.github.mcurcio.bifromq.kubernetesauth.core.LoginTable;
import io.github.mcurcio.bifromq.kubernetesauth.core.TreeRule;
import io.github.mcurcio.bifromq.kubernetesauth.kube.PluginMetrics;
import io.github.mcurcio.bifromq.kubernetesauth.kube.PluginMetrics.Action;
import io.github.mcurcio.bifromq.kubernetesauth.kube.PluginMetrics.AuthRefusal;
import io.github.mcurcio.bifromq.kubernetesauth.kube.PluginMetrics.PermissionRefusal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.apache.bifromq.plugin.authprovider.IAuthProvider;
import org.apache.bifromq.plugin.authprovider.type.CheckResult;
import org.apache.bifromq.plugin.authprovider.type.Denied;
import org.apache.bifromq.plugin.authprovider.type.Granted;
import org.apache.bifromq.plugin.authprovider.type.MQTT3AuthData;
import org.apache.bifromq.plugin.authprovider.type.MQTT3AuthResult;
import org.apache.bifromq.plugin.authprovider.type.MQTTAction;
import org.apache.bifromq.plugin.authprovider.type.Ok;
import org.apache.bifromq.plugin.authprovider.type.Reject;
import org.apache.bifromq.type.ClientInfo;
import org.pf4j.Extension;

/**
 * Logins and permission checks, from the table alone (never the cluster API, never blocking).
 *
 * <ul>
 *   <li>A login needs a username and password, a client id equal to the username, a known login
 *       and a password whose SHA-256 equals its check value. It is stamped with the login's
 *       fingerprint ({@link #FINGERPRINT_ATTR}) and given the configured tenant ({@code
 *       MQTTLOGIN_TENANT_ID}).
 *   <li>A check needs the session's login in the table with the same fingerprint, then the tree
 *       rule: send for publish, listen for subscribe (delivery is re-asked as a subscribe).
 *       Unsubscribe is always granted.
 *   <li>Fails closed: an error is a Reject{Error} or a Denied, never a grant.
 * </ul>
 *
 * <p>MQTT 5 logins use the interface's default, which delegates to {@link #auth(MQTT3AuthData)}.
 */
@Extension
public final class MqttLoginAuthProvider implements IAuthProvider {

  public static final String FINGERPRINT_ATTR = "mqttlogin.fp";
  /** The ClientInfo metadata key BifroMQ writes the auth result's userId under. */
  static final String USER_ID_KEY = "userId";

  private static final HexFormat HEX = HexFormat.of();

  private final MqttLoginContext context;
  private final LoginTable table;
  private final PluginMetrics metrics;

  public MqttLoginAuthProvider(MqttLoginContext context) {
    this.context = context;
    this.table = context.table();
    this.metrics = context.metrics();
  }

  @Override
  public CompletableFuture<MQTT3AuthResult> auth(MQTT3AuthData authData) {
    try {
      return CompletableFuture.completedFuture(authenticate(authData));
    } catch (Throwable t) {
      return CompletableFuture.completedFuture(refuse(AuthRefusal.ERROR, Reject.Code.Error));
    }
  }

  private MQTT3AuthResult authenticate(MQTT3AuthData authData) throws NoSuchAlgorithmException {
    if (!table.firstReadDone()) {
      return refuse(AuthRefusal.NOT_READY, Reject.Code.Error);
    }
    if (!authData.hasUsername()
        || authData.getUsername().isEmpty()
        || !authData.hasPassword()
        || authData.getPassword().isEmpty()) {
      return refuse(AuthRefusal.NO_CREDENTIALS, Reject.Code.NotAuthorized);
    }
    String username = authData.getUsername();
    String clientId = authData.getClientId();
    if (clientId.isEmpty() || !clientId.equals(username)) {
      return refuse(AuthRefusal.CLIENT_ID_MISMATCH, Reject.Code.NotAuthorized);
    }
    Optional<LoginRecord> login = table.lookup(username);
    if (login.isEmpty()) {
      return refuse(AuthRefusal.UNKNOWN_LOGIN, Reject.Code.BadPass);
    }
    byte[] given = MessageDigest.getInstance("SHA-256").digest(authData.getPassword().toByteArray());
    byte[] expected = HEX.parseHex(login.get().passwordSha256());
    if (!MessageDigest.isEqual(given, expected)) {
      return refuse(AuthRefusal.BAD_PASSWORD, Reject.Code.BadPass);
    }
    return MQTT3AuthResult.newBuilder()
        .setOk(
            Ok.newBuilder()
                .setTenantId(context.settings().tenantId())
                .setUserId(username)
                .putAttrs(FINGERPRINT_ATTR, login.get().fingerprint()))
        .build();
  }

  private MQTT3AuthResult refuse(AuthRefusal reason, Reject.Code code) {
    try {
      metrics.authRefusal(reason);
    } catch (Throwable ignored) {
      // A metrics failure never turns a refusal into anything else.
    }
    return MQTT3AuthResult.newBuilder()
        .setReject(Reject.newBuilder().setCode(code).setReason(reason.name().toLowerCase(Locale.ROOT)))
        .build();
  }

  @Override
  public CompletableFuture<CheckResult> checkPermission(ClientInfo client, MQTTAction action) {
    Action label = Action.CONN;
    try {
      MQTTAction.TypeCase type = action.getTypeCase();
      if (type == MQTTAction.TypeCase.UNSUB) {
        return CompletableFuture.completedFuture(granted());
      }
      label =
          switch (type) {
            case PUB -> Action.PUB;
            case SUB -> Action.SUB;
            default -> Action.CONN;
          };
      Optional<LoginRecord> login = table.lookup(client.getMetadataOrDefault(USER_ID_KEY, ""));
      if (login.isEmpty()) {
        return CompletableFuture.completedFuture(denied(label, PermissionRefusal.UNKNOWN_LOGIN));
      }
      if (!login.get().fingerprint().equals(client.getMetadataOrDefault(FINGERPRINT_ATTR, null))) {
        return CompletableFuture.completedFuture(denied(label, PermissionRefusal.ROTATED));
      }
      boolean allowed =
          switch (type) {
            case PUB -> TreeRule.maySend(login.get(), action.getPub().getTopic());
            case SUB -> TreeRule.mayListen(login.get(), action.getSub().getTopicFilter());
            case CONN -> true;
            default -> false;
          };
      return CompletableFuture.completedFuture(
          allowed ? granted() : denied(label, PermissionRefusal.NOT_GRANTED));
    } catch (Throwable t) {
      return CompletableFuture.completedFuture(denied(label, PermissionRefusal.ERROR));
    }
  }

  /** The older boolean form: the same decision as {@link #checkPermission}. */
  @Override
  @Deprecated
  public CompletableFuture<Boolean> check(ClientInfo client, MQTTAction action) {
    return checkPermission(client, action).thenApply(CheckResult::hasGranted);
  }

  private static CheckResult granted() {
    return CheckResult.newBuilder().setGranted(Granted.getDefaultInstance()).build();
  }

  private CheckResult denied(Action action, PermissionRefusal reason) {
    try {
      metrics.permissionRefusal(action, reason);
    } catch (Throwable ignored) {
      // A metrics failure never turns a denial into anything else.
    }
    return CheckResult.newBuilder()
        .setDenied(Denied.newBuilder().setReason(reason.name().toLowerCase(Locale.ROOT)))
        .build();
  }
}
