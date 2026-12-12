package io.github.mcurcio.bifromq.k8s;

import io.github.mcurcio.bifromq.k8s.core.AclRule;
import io.github.mcurcio.bifromq.k8s.core.LoginRecord;
import io.github.mcurcio.bifromq.k8s.core.LoginTable;
import io.github.mcurcio.bifromq.k8s.core.StartUp;
import io.github.mcurcio.bifromq.k8s.kube.PluginMetrics;
import io.github.mcurcio.bifromq.k8s.kube.PluginMetrics.Action;
import io.github.mcurcio.bifromq.k8s.kube.PluginMetrics.AuthRefusal;
import io.github.mcurcio.bifromq.k8s.kube.PluginMetrics.PermissionRefusal;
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
import org.apache.bifromq.type.MQTTClientInfoConstants;
import org.pf4j.Extension;

/**
 * Logins and permission checks, from the table alone (never the cluster API, never blocking).
 *
 * <ul>
 *   <li>A login needs a username and password, a client id equal to the username, a known login
 *       and a password that matches its {@code passwordHash}. It is stamped with the login's session
 *       stamp ({@link #SESSION_STAMP_ATTR}, derived from the password hash) and given the configured
 *       tenant ({@code MQTTLOGIN_TENANT_ID}).
 *   <li>A check needs the session's login in the table with the same session stamp, then the
 *       login's ACL ({@link AclRule}): publish for a publish, subscribe for a subscribe (delivery is
 *       re-asked as a subscribe). Unsubscribe is always granted.
 *   <li>Fails closed: an error is a Reject{Error} or a Denied, never a grant; and a plugin that could
 *       not start ({@link StartUp}) refuses every login and every check.
 *   <li>Its constructor refuses everything when {@link MqttLoginSettingProvider} was not built
 *       (the protocols would stay off), and its last step marks the login check as built ({@link
 *       MqttLoginContext#loginCheckBuilt()}), which lets {@link MqttLoginSettingProvider} switch the
 *       MQTT protocols on.
 * </ul>
 *
 * <p>MQTT 5 logins use the interface's default, which delegates to {@link #auth(MQTT3AuthData)}.
 */
@Extension
public final class MqttLoginAuthProvider implements IAuthProvider {

  public static final String SESSION_STAMP_ATTR = "mqttlogin.stamp";

  private final MqttLoginContext context;
  private final StartUp startUp;
  private final LoginTable table;
  private final PluginMetrics metrics;

  public MqttLoginAuthProvider(MqttLoginContext context) {
    this.context = context;
    this.startUp = context.startUp();
    this.table = context.table();
    this.metrics = context.metrics();
    context.requireSettingProvider();
    // Last, after everything that can throw: the protocols go on only for a login check that was built
    // (MqttLoginSettingProvider). A constructor that fails leaves them off.
    context.loginCheckBuilt().mark();
  }

  @Override
  public CompletableFuture<MQTT3AuthResult> auth(MQTT3AuthData authData) {
    try {
      return CompletableFuture.completedFuture(authenticate(authData));
    } catch (Throwable t) {
      return CompletableFuture.completedFuture(refuse(AuthRefusal.ERROR, Reject.Code.Error));
    }
  }

  private MQTT3AuthResult authenticate(MQTT3AuthData authData) {
    if (startUp.failed()) {
      return refuse(AuthRefusal.BROKEN, Reject.Code.Error);
    }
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
    if (!login.get().passwordHash().matches(authData.getPassword().toByteArray())) {
      return refuse(AuthRefusal.BAD_PASSWORD, Reject.Code.BadPass);
    }
    return MQTT3AuthResult.newBuilder()
        .setOk(
            Ok.newBuilder()
                .setTenantId(context.settings().tenantId())
                .setUserId(username)
                .putAttrs(SESSION_STAMP_ATTR, login.get().sessionStamp()))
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
    Action label = Action.CONNECT;
    try {
      MQTTAction.TypeCase type = action.getTypeCase();
      label =
          switch (type) {
            case PUB -> Action.PUBLISH;
            case SUB -> Action.SUBSCRIBE;
            default -> Action.CONNECT;
          };
      if (startUp.failed()) {
        return CompletableFuture.completedFuture(denied(label, PermissionRefusal.BROKEN));
      }
      if (type == MQTTAction.TypeCase.UNSUB) {
        return CompletableFuture.completedFuture(granted());
      }
      Optional<LoginRecord> login = table.lookup(client.getMetadataOrDefault(MQTTClientInfoConstants.MQTT_USER_ID_KEY, ""));
      if (login.isEmpty()) {
        return CompletableFuture.completedFuture(denied(label, PermissionRefusal.UNKNOWN_LOGIN));
      }
      if (!login.get().sessionStamp().equals(client.getMetadataOrDefault(SESSION_STAMP_ATTR, null))) {
        return CompletableFuture.completedFuture(denied(label, PermissionRefusal.ROTATED));
      }
      boolean allowed =
          switch (type) {
            case PUB -> AclRule.mayPublish(login.get(), action.getPub().getTopic());
            case SUB -> AclRule.maySubscribe(login.get(), action.getSub().getTopicFilter());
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
