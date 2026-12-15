# Live test

`run.sh` runs the plugin the way a cluster would, on local Docker, and checks what the unit tests
cannot: that the official broker loads it, that it reads real MqttLogin objects from a real
Kubernetes API server, and that real MQTT clients see the refusals and disconnects the plugin
promises. CI runs it on every pull request; it takes a few minutes.

```bash
livetest/run.sh                                         # builds the plugin from this checkout
PLUGIN_IMAGE=ghcr.io/<owner>/bifromq-k8s:<version> \
  livetest/run.sh                                       # tests a published image instead
KEEP=1 livetest/run.sh                                  # leave the containers up to poke at
livetest/run.sh clean                                   # remove them
```

Needs Docker Engine 28 or later (image mounts), `python3`, `curl` and `awk` on the host. Results go
to `livetest/.work/results.txt` (each check as PASS or FAIL, with the client output as evidence)
and logs to `livetest/.work/logs/` (broker logs, every client's time-stamped output, the
plugin's metrics); `LIVETEST_DIR` moves both. The service-account token the broker uses is
deleted when the run ends (unless `KEEP=1`), so the folder holds only results and logs. The exit
status is 0 only when every check passes.

## What runs

| Container | Image (pinned in `run.sh`) | Stands in for |
|---|---|---|
| `livetest-k3s` | `rancher/k3s` | a cluster's API server |
| `livetest-bifromq` | `apache/bifromq:4.0.1-incubating` | one broker pod |
| `livetest-broken` | the same | a broker pod whose plugin cannot start |
| `livetest-empty` | the same | a broker pod with no plugin at all (an empty plugins folder) |
| `livetest-unsafe` | the same | a broker pod with one protocol switch (`-DMQTT5Enabled=false`) left out |
| `livetest-mqtt`, `livetest-sub-*`, `livetest-knocker` | `eclipse-mosquitto` | MQTT clients (3.1.1 and 5) |

- **The type** is `deploy/mqttlogin-crd.yaml`, installed under the group `mqtt.example.com`
  with the kustomize patch from the README's "Installing under another group"; the broker gets
  `MQTTLOGIN_API_GROUP=mqtt.example.com`. So every run also tests the configurable group.
- **The broker's identity** is a service account that may only get, list and watch MqttLogin
  objects in namespace `livetest` (as `examples/rbac.yaml` grants), never Secrets. Its token, the
  API server's CA and the namespace are mounted at `/var/run/secrets/kubernetes.io/serviceaccount`,
  with `KUBERNETES_SERVICE_HOST`/`PORT` set, exactly as Kubernetes does for a pod. The tenant is
  left at its default.
- **The plugin** is the plugin image mounted at `plugins/bifromq-k8s` (`--mount type=image`,
  Docker's equivalent of a pod's image volume), inside a read-only host folder mounted over the
  broker's `plugins` folder, which hides the broker image's demo plugin: the README's "The plugins
  folder".
- **The broker settings** are `standalone.yml` (the auth provider and the setting provider; the HTTP
  API off; a cluster environment name, which the broker requires) and, through the official start
  script's environment, `EXTRA_JVM_OPTS` (the README's fail-safe settings `-DMQTT3Enabled=false
  -DMQTT4Enabled=false -DMQTT5Enabled=false -Dsetting_provide_init_value=true`, then
  `-Dclient_redirect_check_interval_seconds=5 -DByPassPermCheckError=false`) and `JVM_HEAP_OPTS`.

## What each part checks

1. **The plugin loads**: the broker image ships a demo plugin, yet the plugins folder holds only the
   plugin's directory (its descriptor and its jar) and is read-only; with a read-only
   folder that lacks the empty subfolder `bifromq-k8s`, the container does not start; the broker logs
   one plugin, `bifromq-k8s`, with `MqttLoginAuthProvider` as auth provider,
   `MqttLoginClientBalancer` as client balancer and `MqttLoginSettingProvider` as setting provider;
   nothing names the demo plugin, and its metrics server (port 9090) is not running; the type exists
   only under the configured group; the first full read succeeded. **No bad login gets in during
   start-up**: from before the broker starts until after it has accepted a real login, a made-up
   login and a real one with a wrong password keep trying, over MQTT 5 and 3.1.1. The broker answers
   some of them before it accepts the real login, refuses every one and takes no message from them.
   A broker still warming up refuses valid logins too, so both are tried again once it accepts one.
5. **The JVM options reach the JVM**: each option is on PID 1's command line, and the broker logs
   `client_redirect_check_interval_seconds=5`, `ByPassPermCheckError=false` and its own
   `MQTT3Enabled`, `MQTT4Enabled` and `MQTT5Enabled` off as in effect. The
   broker's HTTP API is off: a publish through it, which would need no login, is refused a connection.
2. **Logins and rights**: right password accepted (3.1, 3.1.1 and 5: the plugin switched each
   protocol on); wrong password and an unknown login refused (CONNACK 4 and 134); a client id other than the user name refused (5); a publish no entry allows refused
   (MQTT 5: PUBACK 135; MQTT 3.1.1: the broker closes the connection, as 3.1.1 has no refusal
   code); a granted read arrives; listening on `#`, `$SYS/#` or a sibling prefix refused (SUBACK
   128 and 135). A last will no entry allows refuses the login. The API server itself refuses a
   malformed filter (`a/#/b`, the type's pattern), a filter that names a shared subscription, a
   client id with a control character and an action other than `publish` or `subscribe`, accepts
   well-formed filters (a server-side dry run), and refuses a `passwordHash` other than `sha256:` and 64 hex digits. Deny wins: a
   login allowed `disc/#` but denied `disc/status` may publish `disc/light/lamp-1/config` and not
   `disc/status` (MQTT 5 PUBACK 0 or 16, and 135); a subscription an allow entry covers is granted
   and one it does not is refused; and a login allowed `#` but denied `disc/private/#` is granted
   `disc/light/#` and refused `disc/private/x`, `#` and `disc/#` (each shares a topic with the
   deny) and `$SYS/#` (`#` never matches a `$` topic).
7. **Shared subscriptions**: `$share/<group>/` and `$oshare/<group>/` in front of a filter the login
   may subscribe to are granted, in front of any other refused; a message arrives through one; and
   once the login loses the right nothing more is delivered, on the same connection.
4. **A rights change applies without a reconnect**: one open writer connection is refused on
   `w2`, its object gains an entry for `w2/#`, and the same connection's next publish is accepted
   and delivered; the reader then loses `w2` and stops receiving. Neither connection reconnects.
3. **Rotation and removal close open connections**: a new password (so a new `passwordHash`),
   and a deleted object, each close an open MQTT 3.1.1 and an MQTT 5 connection within the check
   interval plus 2 s, with no broker restart; the clients' retries with the old password are
   refused, and both deleted logins leave the table at once. The closed sessions' wills are still
   published (BifroMQ 4.0.1 checks a will only at connect, as the README's Security section says).
   An object a finalizer holds back counts as deleted at once. Two objects claiming one client id
   are named in the broker's output, and so is the end of it. MQTT 5 clients get DISCONNECT 156
   ("use another server", no server reference). MQTT 3.1.1 has no server DISCONNECT, so its close time is the client's retry minus mosquitto's 1 s
   reconnect delay (the MQTT 5 client's own DISCONNECT-to-retry gap shows that delay).
6. **The API server goes away** (stopped, so the watch is cut, not hung): the table goes stale but
   keeps its logins, `/ready` stays 200, logins are still accepted, an open connection survives
   two check intervals, and the table is confirmed again once the API server is back.
8. **A plugin that cannot start refuses every login**: a second broker runs with no
   `MQTTLOGIN_NAMESPACE` and no namespace file. The broker still uses the plugin's auth provider (not
   its development one, which accepts everyone), a made-up login is refused (CONNACK 128 and 3), and
   `/ready`, the metrics and the broker's output say why.
9. **No plugin at all refuses every connection**: a third broker runs with the same settings over an
   empty plugins folder. It logs that it uses its development login check (which admits everyone)
   and its built-in settings; every CONNECT, as made-up logins, `tenant/user` forms and a real
   login's name and password, is refused on the protocol version (MQTT 3.1 and 3.1.1: CONNACK 1;
   MQTT 5: 132), none is ever accepted and no message is sent.
10. **A protocol switch left on is caught by the plugin**: a fourth broker runs the first broker's
    setup without `-DMQTT5Enabled=false`. The plugin refuses every login, a real one included
    (CONNACK 128 and 3), none is ever accepted, and `/ready` (503), the metrics and the broker's
    output name the missing option.

It also records, without judging: how long the broker takes to accept its first login after the
plugin is ready (the broker's own warm-up, tens of seconds).

## Not covered

- A hung watch (connection alive, no events): the plugin's backstop is a full read every 300 s;
  proving it needs a network cut that leaves the API server reachable to others, and a 5-minute
  wait.
- More than one broker pod, and the mounts of `examples/pod-snippet.yaml` in a real pod.
