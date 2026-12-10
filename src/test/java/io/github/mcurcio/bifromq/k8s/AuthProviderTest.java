package io.github.mcurcio.bifromq.k8s;

import static io.github.mcurcio.bifromq.k8s.TestContexts.metric;
import static io.github.mcurcio.bifromq.k8s.TestContexts.session;
import static io.github.mcurcio.bifromq.k8s.core.Specs.stamp;
import static io.github.mcurcio.bifromq.k8s.core.Specs.allow;
import static io.github.mcurcio.bifromq.k8s.core.Specs.deny;
import static io.github.mcurcio.bifromq.k8s.core.Specs.login;
import static io.github.mcurcio.bifromq.k8s.core.Specs.withAcl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.bifromq.plugin.authprovider.type.CheckResult;
import org.apache.bifromq.plugin.authprovider.type.ConnAction;
import org.apache.bifromq.plugin.authprovider.type.MQTT3AuthData;
import org.apache.bifromq.plugin.authprovider.type.MQTT3AuthResult;
import org.apache.bifromq.plugin.authprovider.type.MQTT5AuthData;
import org.apache.bifromq.plugin.authprovider.type.MQTT5AuthResult;
import org.apache.bifromq.plugin.authprovider.type.MQTTAction;
import org.apache.bifromq.plugin.authprovider.type.PubAction;
import org.apache.bifromq.plugin.authprovider.type.Reject;
import org.apache.bifromq.plugin.authprovider.type.SubAction;
import org.apache.bifromq.plugin.authprovider.type.UnsubAction;
import org.apache.bifromq.type.ClientInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AuthProviderTest {

  private static final Instant T0 = Instant.parse("2026-12-03T12:00:00Z");
  private static final String FP = stamp("pw-lamp");

  private MqttLoginContext context;
  private MqttLoginAuthProvider provider;

  @BeforeEach
  void setUp() {
    context = TestContexts.context();
    provider = new MqttLoginAuthProvider(context);
  }

  private void read() {
    Map<String, Object> lamp =
        withAcl(
            login("lamp"),
            allow("lamp/#", "publish", "subscribe"),
            deny("lamp/locked", "publish"),
            allow("camera/events/#", "subscribe"));
    context.table().replaceAll(Map.of("mqtt/lamp", lamp), T0);
  }

  private static MQTT3AuthData auth(String username, String password, String clientId) {
    MQTT3AuthData.Builder b = MQTT3AuthData.newBuilder();
    if (username != null) {
      b.setUsername(username);
    }
    if (password != null) {
      b.setPassword(ByteString.copyFrom(password, StandardCharsets.UTF_8));
    }
    if (clientId != null) {
      b.setClientId(clientId);
    }
    return b.build();
  }

  private MQTT3AuthResult result(MQTT3AuthData data) {
    return provider.auth(data).join();
  }

  private void assertRejected(MQTT3AuthResult r, Reject.Code code, String reason) {
    assertTrue(r.hasReject(), r.toString());
    assertEquals(code, r.getReject().getCode());
    assertEquals(1.0, metric(context.metrics(), "mqtt_login_auth_refusals_total{reason=\"" + reason + "\"}"));
  }

  // ---- auth --------------------------------------------------------------------------------

  @Test
  void beforeTheFirstReadEveryLoginIsAnError() {
    assertRejected(result(auth("lamp", "pw-lamp", "lamp")), Reject.Code.Error, "not_ready");
  }

  @Test
  void theRightPasswordLogsIn() {
    read();
    MQTT3AuthResult r = result(auth("lamp", "pw-lamp", "lamp"));
    assertTrue(r.hasOk(), r.toString());
    assertEquals(TestContexts.TENANT, r.getOk().getTenantId());
    assertEquals("lamp", r.getOk().getUserId());
    assertEquals(Map.of("mqttlogin.stamp", FP), r.getOk().getAttrsMap());
  }

  @Test
  void mqtt5UsesTheSameCheck() {
    read();
    MQTT5AuthResult ok =
        provider
            .auth(
                MQTT5AuthData.newBuilder()
                    .setUsername("lamp")
                    .setPassword(ByteString.copyFromUtf8("pw-lamp"))
                    .setClientId("lamp")
                    .build())
            .join();
    assertTrue(ok.hasSuccess(), ok.toString());
    assertEquals(Map.of("mqttlogin.stamp", FP), ok.getSuccess().getAttrsMap());
    MQTT5AuthResult bad =
        provider
            .auth(
                MQTT5AuthData.newBuilder()
                    .setUsername("lamp")
                    .setPassword(ByteString.copyFromUtf8("nope"))
                    .setClientId("lamp")
                    .build())
            .join();
    assertTrue(bad.hasFailed(), bad.toString());
  }

  @Test
  void missingCredentialsAreNotAuthorized() {
    read();
    assertRejected(result(auth(null, "pw-lamp", "lamp")), Reject.Code.NotAuthorized, "no_credentials");
    assertTrue(result(auth("lamp", null, "lamp")).hasReject());
    assertTrue(result(auth("", "pw-lamp", "")).hasReject());
    assertTrue(result(auth("lamp", "", "lamp")).hasReject());
    assertEquals(4.0, metric(context.metrics(), "mqtt_login_auth_refusals_total{reason=\"no_credentials\"}"));
  }

  @Test
  void theClientIdMustEqualTheUsername() {
    read();
    assertRejected(result(auth("lamp", "pw-lamp", "other")), Reject.Code.NotAuthorized, "client_id_mismatch");
    MQTT3AuthResult empty = result(auth("lamp", "pw-lamp", ""));
    assertEquals(Reject.Code.NotAuthorized, empty.getReject().getCode());
  }

  @Test
  void anUnknownLoginIsABadPassword() {
    read();
    assertRejected(result(auth("ghost", "pw-ghost", "ghost")), Reject.Code.BadPass, "unknown_login");
  }

  @Test
  void aWrongPasswordIsABadPassword() {
    read();
    assertRejected(result(auth("lamp", "pw-lampx", "lamp")), Reject.Code.BadPass, "bad_password");
  }

  @Test
  void anErrorIsRejectedNeverOk() {
    MqttLoginAuthProvider broken = new MqttLoginAuthProvider(TestContexts.broken());
    MQTT3AuthResult r = broken.auth(auth("lamp", "pw-lamp", "lamp")).join();
    assertTrue(r.hasReject());
    assertEquals(Reject.Code.Error, r.getReject().getCode());
  }

  // ---- permission checks -------------------------------------------------------------------

  private static MQTTAction pub(String topic) {
    return MQTTAction.newBuilder().setPub(PubAction.newBuilder().setTopic(topic)).build();
  }

  private static MQTTAction sub(String filter) {
    return MQTTAction.newBuilder().setSub(SubAction.newBuilder().setTopicFilter(filter)).build();
  }

  private CheckResult check(ClientInfo client, MQTTAction action) {
    return provider.checkPermission(client, action).join();
  }

  @Test
  void publishFollowsTheAcl() {
    read();
    assertTrue(check(session("lamp", FP), pub("lamp/state")).hasGranted());
    assertTrue(check(session("lamp", FP), pub("lamp/locked")).hasDenied(), "deny wins");
    CheckResult denied = check(session("lamp", FP), pub("camera/events"));
    assertTrue(denied.hasDenied());
    assertEquals(
        2.0, metric(context.metrics(), "mqtt_login_permission_refusals_total{action=\"publish\",reason=\"not_granted\"}"));
  }

  @Test
  void subscribeFollowsTheAcl() {
    read();
    assertTrue(check(session("lamp", FP), sub("camera/events/#")).hasGranted());
    assertTrue(check(session("lamp", FP), sub("lampx/#")).hasDenied());
    assertTrue(check(session("lamp", FP), sub("camera/#")).hasDenied(), "wider than the entry");
    assertTrue(check(session("lamp", FP), sub("$share/g/lamp/#")).hasGranted(), "decided on lamp/#");
    assertTrue(check(session("lamp", FP), sub("$share/g/camera/#")).hasDenied(), "decided on camera/#");
  }

  @Test
  void unsubscribeIsAlwaysGranted() {
    MQTTAction unsub = MQTTAction.newBuilder().setUnsub(UnsubAction.newBuilder().setTopicFilter("#")).build();
    assertTrue(check(session("ghost", null), unsub).hasGranted());
  }

  @Test
  void connectNeedsTheLoginOnly() {
    read();
    MQTTAction conn = MQTTAction.newBuilder().setConn(ConnAction.getDefaultInstance()).build();
    assertTrue(check(session("lamp", FP), conn).hasGranted());
    assertTrue(check(session("ghost", FP), conn).hasDenied());
  }

  @Test
  void anUnknownLoginIsDenied() {
    read();
    assertTrue(check(session("ghost", FP), pub("ghost/x")).hasDenied());
    assertTrue(check(session(null, null), sub("lamp/#")).hasDenied());
    assertEquals(
        1.0, metric(context.metrics(), "mqtt_login_permission_refusals_total{action=\"publish\",reason=\"unknown_login\"}"));
  }

  @Test
  void aRotatedLoginIsDenied() {
    read();
    assertTrue(check(session("lamp", stamp("old")), pub("lamp/x")).hasDenied());
    assertTrue(check(session("lamp", null), pub("lamp/x")).hasDenied());
    assertEquals(
        2.0, metric(context.metrics(), "mqtt_login_permission_refusals_total{action=\"publish\",reason=\"rotated\"}"));
  }

  @Test
  void anErrorIsDeniedNeverAnErrorOrAGrant() {
    MqttLoginAuthProvider broken = new MqttLoginAuthProvider(TestContexts.broken());
    for (MQTTAction action : List.of(pub("lamp/x"), sub("lamp/#"))) {
      CheckResult r = broken.checkPermission(session("lamp", FP), action).join();
      assertTrue(r.hasDenied(), r.toString());
      assertFalse(r.hasError());
    }
    assertTrue(broken.checkPermission(session("lamp", FP), null).join().hasDenied());
  }

  @Test
  @SuppressWarnings("deprecation")
  void theBooleanCheckDelegates() {
    read();
    assertTrue(provider.check(session("lamp", FP), pub("lamp/x")).join());
    assertFalse(provider.check(session("lamp", FP), pub("other/x")).join());
  }
}
