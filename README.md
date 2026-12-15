# bifromq-k8s

A BifroMQ plugin that keeps MQTT logins and topic rights in Kubernetes: one MqttLogin object per
login (client id, password hash, and an access list of topic filters to allow or deny), watched
by the broker. Rotating
or deleting a login ends that login's open sessions without a restart.

It is a [pf4j](https://pf4j.org/) plugin for [Apache BifroMQ](https://bifromq.apache.org/) 4.x
with three extensions over one in-memory table of logins:

- **`MqttLoginAuthProvider`** (the broker's auth provider) accepts a login whose client id equals
  its username and whose password matches the object's `passwordHash`, and grants each publish and
  subscribe by the login's access list (`acl`). It never calls the Kubernetes API on a connection's
  path, and fails closed: an error refuses or denies, never grants, and a plugin that cannot start
  (a bad setting, a taken status port) refuses every login. The broker's HTTP API, which is on by
  default, lets clients past it and must be turned off ([Security](#security)).
- **`MqttLoginClientBalancer`** (the broker's client balancer) tells the broker to close an open
  connection whose login was deleted or whose password hash changed (a new password), so a
  rotation or removal takes effect within the broker's check interval. Each session is stamped at
  login with a digest of the login's password hash; a session whose stamp no longer matches is
  ended.
- **`MqttLoginSettingProvider`** (the broker's setting provider) switches the MQTT protocols on for
  the plugin's tenant, and only once the login check above runs. With the broker's own protocol
  settings off, a broker whose login check did not load refuses every connection instead of
  admitting everyone ([Fail-safe start](#fail-safe-start-required)).

The plugin keeps the table in step with a list, then a watch with bookmarks; a lost watch marks
the table stale (kept, never emptied) and is retried with a back-off of 1 to 30 s, and a full
re-read every 300 s is the backstop for a watch that hangs. A deleted object takes effect at once,
however many go together: its login is refused and its sessions end (it fails closed).

## Contents

- [Quickstart](#quickstart)
- [The plugins folder](#the-plugins-folder)
- [Upgrading to 4.0](#upgrading-to-40)
- [Upgrading to 3.0](#upgrading-to-30)
- [Upgrading from 1.x](#upgrading-from-1x)
- [Configuration](#configuration)
- [The MqttLogin type](#the-mqttlogin-type)
- [Installing under another group](#installing-under-another-group)
- [Broker settings](#broker-settings)
- [Status and metrics](#status-and-metrics)
- [Security](#security)
- [Building and testing](#building-and-testing)
- [Extending](#extending)

## Quickstart

Each [release](https://github.com/mcurcio/bifromq-k8s/releases) publishes:

| What | Where |
|---|---|
| The image (one [plugin directory](#the-plugins-folder), files only; `linux/amd64`, `linux/arm64`) | `ghcr.io/mcurcio/bifromq-k8s:<version>`, the version without the `v` (`1.0.0`) |
| The type definition (a CustomResourceDefinition) | release asset `mqttlogin-crd.yaml` |
| The jar, and the checksums of the jar and the type definition | release assets `bifromq-k8s-<version>.jar`, `SHA256SUMS` |

1. Install the type (once per cluster; the download URL takes the release tag, with the `v`):

   ```bash
   kubectl apply -f https://github.com/mcurcio/bifromq-k8s/releases/download/v<version>/mqttlogin-crd.yaml
   ```

2. Let the broker's service account read MqttLogin objects in its namespace:
   [`examples/rbac.yaml`](examples/rbac.yaml) (get, list and watch on `mqttlogins`, nothing else).
   The examples use the namespace `mqtt` and the service account `bifromq`; change both to yours.
   The plugin reads only the namespace the broker runs in (or `MQTTLOGIN_NAMESPACE`), so the Role
   and the logins go there too.

3. Add the plugin to the broker's pod, name its auth provider and setting provider in the broker's
   config, and turn the broker's own MQTT protocols off ([Fail-safe start](#fail-safe-start-required)):
   [`examples/pod-snippet.yaml`](examples/pod-snippet.yaml) mounts the plugin image in
   [the plugins folder](#the-plugins-folder) (an image volume, so the official `apache/bifromq`
   image runs unmodified) and sets the JVM options, and
   [`examples/bifromq-standalone.yml`](examples/bifromq-standalone.yml) is the broker config.
   Without image volumes, put the release's jar into a folder of your own and mount that folder as
   the broker's `plugins` folder.

4. Create a login from [`examples/mqttlogin.yaml`](examples/mqttlogin.yaml) with a new random
   password. The example's own password, `change-me`, is published with its hash: never apply
   the file as it stands.

   ```bash
   password=$(openssl rand -hex 32)   # 256 random bits (see Security)
   sha=$(printf %s "$password" | sha256sum | cut -d' ' -f1)
   sed -e "s/^  passwordHash: .*/  passwordHash: sha256:$sha/" examples/mqttlogin.yaml | kubectl apply -f -
   mosquitto_pub -h <broker> -i sensor-1 -u sensor-1 -P "$password" -t example/sensors/sensor-1/state -m on
   ```

   One login is one connection at a time (the client id is the username, and MQTT ends the older of
   two connections with one client id), so each replica of a client needs its own object.

The broker refuses every login until the plugin's first full read is done; `/ready` (below) says
when it is, or why the plugin could not start.

## The plugins folder

The image is laid out as one pf4j plugin directory:

```
/plugin.properties
/lib/bifromq-k8s.jar
```

The broker loads every plugin it finds in `/home/bifromq/plugins`, whether a plugin directory like this
one or a plain jar. The official image ships a demo plugin there, which opens a metrics server without
a login on port 9090 and brings a login check that by default admits everyone. So two things are mounted, in this shape:

| Mounted at | What | Why |
|---|---|---|
| `/home/bifromq/plugins` | a read-only folder of your own, holding only an empty folder `bifromq-k8s` | It hides the image's folder, demo plugin included. Never leave it out. |
| `/home/bifromq/plugins/bifromq-k8s` | the plugin image | The plugin. |

- **Kubernetes**: [`examples/pod-snippet.yaml`](examples/pod-snippet.yaml). The folder is an
  `emptyDir`. Its `bifromq-k8s` subfolder comes from a second mount of that `emptyDir` with
  `subPath: bifromq-k8s`: the container runtime cannot create it in a read-only folder, and the
  container would not start.
- **Docker** (Engine 28 or later, for image mounts); the broker settings of
  [Fail-safe start](#fail-safe-start-required) come on top:

  ```bash
  mkdir -p plugins/bifromq-k8s
  docker run \
    -v "$PWD/plugins:/home/bifromq/plugins:ro" \
    --mount type=image,source=ghcr.io/mcurcio/bifromq-k8s:<version>,target=/home/bifromq/plugins/bifromq-k8s \
    apache/bifromq:4.0.1-incubating
  ```

Another plugin sits beside this one the same way, under its own folder name. Install none that brings
a client balancer of its own ([Broker settings](#broker-settings)).

After a change to these mounts, check the broker's log: one `Loaded plugin:` line for each plugin you
mounted, and no other.

## Upgrading to 4.0

4.0.0 changes the image's layout, so **you must change its mount** in the same change as the new
version. Up to 3.x the image held only `/bifromq-k8s.jar` and was mounted as the plugins folder
itself; now it is a plugin directory, mounted as a subfolder of a folder of your own
([The plugins folder](#the-plugins-folder)):

1. Mount a read-only folder of your own, holding only an empty folder `bifromq-k8s`, at
   `/home/bifromq/plugins`, where the image was mounted. Without the folder inside it, the container
   does not start.
2. Mount the image at `/home/bifromq/plugins/bifromq-k8s`.

Do both: with the second alone, the broker's demo plugin loads too. The MqttLogin type, the broker
settings and the plugin's configuration do not change, and neither does installing the jar itself.

With the 4.0 image at the old place, or a 3.x image at the new one, the broker finds no plugin. With the
[fail-safe settings](#fail-safe-start-required) it then refuses every connection and the pod never becomes
ready; without them it admits everyone. So to go back to 3.x, change the mount back with the version.

## Upgrading to 3.0

2.1.0 already carries this change: it was released without its breaking-change mark, so treat
2.1.0 like 3.0.0.

3.0.0 needs the broker settings of [Fail-safe start](#fail-safe-start-required): add the three
`-D...Enabled=false` options and `-Dsetting_provide_init_value=true` to the JVM options, and
`settingProviderFQN` to the broker's config, in the same change as the new plugin. A 3.0 plugin in
a broker without the protocol switches off refuses every login and serves `/ready` 503 with the
missing option, so the pod never becomes ready; a plugin older than 3.0.0 with these settings
leaves every protocol off, so the broker refuses every connection ("Rollback" under
[Fail-safe start](#fail-safe-start-required)). Roll back the plugin and the settings together.

## Upgrading from 1.x

2.0.0 replaces the MqttLogin type's version `v1` with `v2`, whose fields differ, and the API server
does not convert objects. It also refuses a type without `v1` while `v1` is listed in the type's
`status.storedVersions`. So rewrite the objects before applying the new type, with
[yq](https://github.com/mikefarah/yq) v4 and Kubernetes' steps to
[upgrade stored objects](https://kubernetes.io/docs/tasks/extend-kubernetes/custom-resources/custom-resource-definition-versioning/#upgrade-existing-objects-to-a-new-stored-version).
Each login is refused from its rewrite until the broker runs 2.x, so do it in one go:

1. Save the old objects, and write their `v2` form (`apiVersion: .../v2`, the fields below) to
   `new.yaml`:

   ```bash
   kubectl get mqttlogins -A -o yaml > old.yaml
   ```

2. Add `v2` beside `v1` as the stored version (`mqttlogin-crd.yaml` is the new release's):

   ```bash
   crd=mqttlogins.mqtt.mcurcio.github.io   # your own group, if you changed it (in the file too)
   v2=$(yq -o json -I0 '.spec.versions[0]' mqttlogin-crd.yaml)
   kubectl patch crd "$crd" --type json -p '[
     {"op": "replace", "path": "/spec/versions/0/storage", "value": false},
     {"op": "add", "path": "/spec/versions/-", "value": '"$v2"'}]'
   ```

3. Rewrite every object, in every namespace: this stores each as `v2`, and one left behind as `v1`
   cannot be read once `v1` is gone.

   ```bash
   kubectl replace -f new.yaml
   ```

4. Drop `v1` from the stored versions, then apply the new type and upgrade the broker's plugin:

   ```bash
   kubectl patch crd "$crd" --subresource status --type merge -p '{"status":{"storedVersions":["v2"]}}'
   kubectl apply -f mqttlogin-crd.yaml
   ```

The fields of each object:

- Replace `passwordSha256: <hex>` with `passwordHash: sha256:<hex>` (the same hex digits). The
  session stamp now comes from this field, so the change ends each login's open sessions once;
  clients reconnect with the same password.
- Delete `fingerprint`: the plugin derives each session's stamp from the password hash.
- Replace `owns`, `reads`, `commands` and `contributes` with `acl` entries. Each 1.x right maps
  to entries that grant exactly the same topics:

  | 1.x | 2.0 `acl` entries |
  |---|---|
  | `owns: [T]` | `{filter: T/#, actions: [publish, subscribe], effect: allow}` |
  | `reads: [T]` | `{filter: T/#, actions: [subscribe], effect: allow}` |
  | `commands: [{tree: T, topics: [F, ...]}]` | `{filter: F, actions: [publish], effect: allow}` for each `F` |
  | `contributes: [{tree: T, statusTopic: S}]` | `{filter: T/#, actions: [publish], effect: allow}`, `{filter: S, actions: [publish], effect: deny}` and `{filter: S, actions: [subscribe], effect: allow}` |

  (`T/#` matches `T` itself too.) A 1.x tree held no wildcard and no `$`, so these entries grant
  no `$` topic, as 1.x granted none.
- The mass-removal hold is gone (and with it the `mqtt_login_held_removals` metric): a deleted
  object takes effect at once.

Two more changes to look for: the `action` label of `mqtt_login_permission_refusals_total` is now
`publish`, `subscribe` or `connect` (was `pub`, `sub`, `conn`), and a bad setting no longer fails the
plugin but makes it refuse every login (`mqtt_login_broken`).

The 1.x example left the broker's HTTP API on: add `apiServerConfig.enable: false` to the broker's
config ([Security](#security)).

## Configuration

The plugin reads environment variables of the broker's container. Every key has a working
default. With a bad value the plugin refuses every login; `/ready` and the broker's standard output
name the key, and the metric `mqtt_login_broken` is 1. The environment is read once, at start.

| Key | Default | Meaning |
|---|---|---|
| `MQTTLOGIN_API_GROUP` | `mqtt.mcurcio.github.io` | The API group of the MqttLogin type the plugin watches. Must match the installed type ([another group](#installing-under-another-group)). |
| `MQTTLOGIN_NAMESPACE` | the pod's own namespace (the service account's `namespace` file) | The namespace whose MqttLogin objects are the logins. Outside a pod, with no such file, it must be set. |
| `MQTTLOGIN_TENANT_ID` | `default` | The BifroMQ tenant every accepted login gets. |
| `MQTTLOGIN_STATUS_PORT` | `9180` | The port of `/ready` and `/metrics` (1-65535). |

The Kubernetes client is configured the standard way (fabric8's auto-configuration): the pod's
service account in a cluster, else `KUBECONFIG` or `~/.kube/config`.

## The MqttLogin type

[`deploy/mqttlogin-crd.yaml`](deploy/mqttlogin-crd.yaml) is the type's one definition; each
release attaches it unchanged. Group `mqtt.mcurcio.github.io` (configurable), version `v2`,
namespaced, kind `MqttLogin` (`kubectl get mqttlogins` shows each login's client id).

| Field | Required | Meaning |
|---|---|---|
| `spec.clientId` | yes | The login's client id and username (1-128 characters, no control characters). The object's name is only a key. |
| `spec.passwordHash` | yes | The password's hash, `<algorithm>:<lowercase hex>`. Accepted today: `sha256:` and the 64-digit SHA-256 of the password (UTF-8). A new hash ends the login's open sessions. |
| `spec.acl` | no | The login's access entries (0-64), in any order. Missing or empty: no rights. |
| `spec.acl[].filter` | yes | An MQTT topic filter (1-256 characters): `+` only as a whole level, `#` only as the whole last level, no NUL; not starting with `$share/` or `$oshare/`. |
| `spec.acl[].actions` | yes | `publish`, `subscribe` or both (at least one, no repeats). |
| `spec.acl[].effect` | yes | `allow` or `deny`. |

### What a login may do

**Deny wins**, and the order of the entries does not matter:

- **Publish** to a topic: some `allow` entry naming `publish` has a filter that matches the
  topic, and no `deny` entry naming `publish` has a filter that matches it.
- **Subscribe** to a filter: the filter is covered by (a subset of) the filter of one `allow`
  entry naming `subscribe`, and no `deny` entry naming `subscribe` has a filter that shares any
  topic with it. So with `allow #` and `deny home/private/#`, `home/public/#` is granted, while
  `home/#` and `#` are refused (they would receive from `home/private`). One subscription is
  never pieced together from several entries: `allow a/x` and `allow a/y` do not grant `a/+`.
- A **shared subscription** (MQTT 5's `$share/<group>/<filter>`, or BifroMQ's ordered
  `$oshare/<group>/<filter>`) receives from `<filter>`, so it is decided as a subscription to
  `<filter>`: the group is not part of the filter. With `allow home/#` and `deny home/secret/#`,
  `$share/g/home/public/#` is granted and `$share/g/home/secret/#` refused. So a subscribe right to
  `F` also covers `$share/<any group>/F`, and an entry may not name a `$share/` or `$oshare/`
  filter itself: it would never apply.
- Matching is MQTT's: `+` matches exactly one level (an empty one too), and a final `#` matches
  any number of levels, including none (`a/#` matches `a`).
- The standard rule for `$` topics: a filter whose first level is `+` or `#` never matches a
  topic whose first level starts with `$` (such as `$SYS/...`). So `allow #` grants no `$`
  topic and `deny #` denies none; an entry for one names its first level (`$SYS/#`).

- Filters are literal: there are no placeholders such as `%c` or `%u`.
- A publish right covers retained messages too, at any QoS. A retained message outlives the login
  that published it.

Nothing else is special: the plugin knows no topic layout, and grants nothing an entry does not
state. Unsubscribing is always allowed.

**When a change applies.** An edited `acl` applies to an open connection's next publish and next
delivery, without a reconnect. Only a new `passwordHash` or a deletion ends sessions (a deletion
counts from the moment it is asked for, even while a finalizer holds the object).

**What a refused client sees.** On a denied publish an MQTT 3.1.1 client is disconnected (3.1.1 has
no refusal code); an MQTT 5 client gets reason 0x87 (not authorized) and stays connected.

The API server enforces the type's rules (patterns, bounds and values, and one CEL rule for the
shared prefixes); the plugin applies them again and gives an object that breaks one, or one that
claims a client id another object claims, no rights at all. It logs each such object and the
reason once, as a warning, and once when it ends.

### Example: a bridge that publishes into a shared discovery tree

A bridge (`bridge-1`) relays devices into MQTT. It publishes each device's discovery entry into a
discovery tree that several publishers share (`example/discovery/<component>/<device>/config`),
publishes device state under its own topics, takes commands for its devices, and listens to the
discovery tree's status topic, which only the consumer of the tree may publish:

```yaml
apiVersion: mqtt.mcurcio.github.io/v2
kind: MqttLogin
metadata:
  name: bridge-1
spec:
  clientId: bridge-1
  passwordHash: sha256:<64 hex digits>
  acl:
    # Discovery entries for any device, anywhere in the shared tree ...
    - filter: example/discovery/#
      actions: [publish]
      effect: allow
    # ... but never the tree's status topic, which the consumer publishes.
    - filter: example/discovery/status
      actions: [publish]
      effect: deny
    - filter: example/discovery/status
      actions: [subscribe]
      effect: allow
    # Its own state, and the commands sent to its devices.
    - filter: example/bridge-1/#
      actions: [publish]
      effect: allow
    - filter: example/bridge-1/+/set
      actions: [subscribe]
      effect: allow
```

It may publish `example/discovery/light/lamp-1/config` and `example/bridge-1/lamp-1/state`, and
subscribe to `example/discovery/status` and `example/bridge-1/+/set`. It may not publish
`example/discovery/status` (the deny wins over `example/discovery/#`), nor subscribe to
`example/discovery/#` (no allow entry for subscribe covers it). To keep the bridge to some
components only, list `example/discovery/light/#` and `example/discovery/switch/#` instead of
`example/discovery/#`.

## Installing under another group

The group appears in exactly two fields of the type definition: `spec.group` and
`metadata.name` (`mqttlogins.<group>`). Rewrite both, and set `MQTTLOGIN_API_GROUP` to the same
group (and use it in the Role and the objects' `apiVersion`).

With [yq](https://github.com/mikefarah/yq) v4:

```bash
yq '.spec.group = "mqtt.example.com" | .metadata.name = "mqttlogins." + .spec.group' mqttlogin-crd.yaml | kubectl apply -f -
```

With kustomize (`kubectl apply -k <dir>`), a JSON 6902 patch:

```yaml
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources:
  - mqttlogin-crd.yaml
patches:
  - target:
      kind: CustomResourceDefinition
      name: mqttlogins.mqtt.mcurcio.github.io
    patch: |-
      - op: replace
        path: /spec/group
        value: mqtt.example.com
      - op: replace
        path: /metadata/name
        value: mqttlogins.mqtt.example.com
```

The live test installs the type this way, under `mqtt.example.com`, on every run.

## Broker settings

These go in the broker's own config. The first six are required for a fail-safe start (below):

| Setting | Where | Value |
|---|---|---|
| `-DMQTT3Enabled=false`, `-DMQTT4Enabled=false`, `-DMQTT5Enabled=false` | JVM options (`EXTRA_JVM_OPTS`) | **Required.** The broker's own value of each protocol switch (MQTT 3.1, 3.1.1, 5): off, so that only the plugin can switch them on. |
| `-Dsetting_provide_init_value=true` | JVM option (`EXTRA_JVM_OPTS`) | **Required.** The broker asks the setting provider on the first lookup, instead of serving its own value until the first refresh. |
| `settingProviderFQN` | `conf/standalone.yml` | **Required.** `io.github.mcurcio.bifromq.k8s.MqttLoginSettingProvider`. With it named, the broker stops at start if another plugin's setting provider is installed instead. |
| `authProviderFQN` | `conf/standalone.yml` | **Required.** `io.github.mcurcio.bifromq.k8s.MqttLoginAuthProvider`. Without it the broker uses the auth provider whose class name sorts first, which may be another plugin's while this plugin's setting provider switches the protocols on. |
| `apiServerConfig.enable` | `conf/standalone.yml` | `false`. The broker's HTTP API is on by default, on port 8091, and asks for no login ([Security](#security)). |
| The client balancer | none | The broker loads `io.github.mcurcio.bifromq.k8s.MqttLoginClientBalancer` from the plugins folder by itself. It uses the first client balancer it finds, so install no other plugin that provides one. |
| `-Dclient_redirect_check_interval_seconds` | JVM option (`EXTRA_JVM_OPTS`) | How often, in seconds, the broker asks the client balancer about each open connection: the most a rotation or removal waits to end a session. The broker's default of 600 is slow; the example sets 10. |
| `-DByPassPermCheckError=false` | JVM option (`EXTRA_JVM_OPTS`) | A permission check that fails denies instead of granting. |

### Fail-safe start (required)

No broker using this plugin may admit a caller without a valid login, at any moment, start-up and
restarts included. BifroMQ 4.0.1 does not ensure this by itself: whenever no auth provider loads,
it uses a development one that admits every login and grants every topic, even with
`authProviderFQN` set. Two cases lead there:

1. **The plugin is missing**: the plugins folder is empty, the image is mounted in the wrong place
   ([The plugins folder](#the-plugins-folder)), the jar is damaged, or the broker's version does
   not fit. No `/ready` is served, so a readiness probe keeps the pod out of its Service, but anyone
   who dials the pod directly is admitted until a probe or a person stops it.
2. **The plugin loads but its login check fails to build** (a class it needs is missing, say). The
   broker builds each extension on its own and skips one that fails, so it falls back to the
   development login check while the rest of the plugin, `/ready` and `/metrics` included, runs and
   answers normally. The broker stays open for as long as it runs, and the probes pass.

The six required settings close both. The broker's own protocol switches are off, and only
`MqttLoginSettingProvider` switches them on: for the plugin's tenant (`MQTTLOGIN_TENANT_ID`) and
only once `MqttLoginAuthProvider` has been built (the last step of its constructor says so;
nothing else does). The broker checks the protocol version right after the login and before any
session or message, so in both cases above it lets the development check admit a login and then
refuses the connection: CONNACK 1 (unacceptable protocol version) for MQTT 3.1 and 3.1.1, 132
(unsupported protocol version) for MQTT 5. The live test checks the first case with a broker whose
plugins folder is empty; a unit test checks the second with a login check whose constructor throws.

The plugin checks what it can while it runs. At start it reads the three protocol switches the way
the broker does; if one is not off, it refuses every login and serves `/ready` 503 naming the
missing option (`mqtt_login_broken` is 1). When its login check is built it checks that its setting
provider was built first, as the broker builds them, and does the same if not. It cannot read
`authProviderFQN`, `settingProviderFQN` or `setting_provide_init_value`, and in the first case
above nothing of it runs.

What it costs, and what to know:

- **Start-up.** The broker caches each setting answer per tenant. With
  `setting_provide_init_value=true` the first lookup asks the plugin; an empty answer falls back to
  the broker's own value (off) and is kept until a refresh, which runs on the first lookup more than
  `setting_refresh_seconds` (default 5) later and serves the kept value meanwhile; a `true` already
  kept is never replaced by an empty answer. The broker looks these settings up only for a
  connection whose login succeeded, and the plugin's login check is built before it can accept a
  login, so the first lookup should already find it built. Were a lookup ever to come first, that
  tenant's protocols would stay off until a refresh: the first connection more than about 5 s later
  starts the refresh and is still refused, and the connection after that is accepted.
  Without `setting_provide_init_value=true` the broker would serve "off" on the first lookup
  whatever the plugin says, and switch on only after a refresh.
- **A setting provider that fails to build** leaves the broker on its built-in settings, so every
  protocol stays off and every connection is refused: closed, but an outage. The login check then
  refuses every login too and `/ready` answers 503 with the reason.
- **Other tenants** stay off. The plugin gives every login its one tenant, so this changes nothing
  for its own logins.
- **Rollback.** A plugin older than 3.0.0 has no setting provider, so with these settings it leaves
  every protocol off and the broker refuses every connection, valid logins included: closed, but an
  outage. Roll the plugin back together with the settings, or keep 3.0.0 or later. Going back from 4.x
  to 3.x also changes the [image's mount](#upgrading-to-40).
- **Deleting the settings** reopens both cases above. A protocol switch left on is caught by the
  plugin while it loads (`/ready` 503, so the pod leaves its Service), but in the second case the
  broker still admits anyone who dials the pod directly, and in the first nothing catches it. A
  BifroMQ release that changes how missing plugins or settings are handled reopens them too: after
  every broker upgrade, run the check under [Security](#security).

## Status and metrics

The plugin logs to the broker's standard output (the pod's log): the broker's own log configuration
sends nothing of it to the files in `logs/`. It serves, on `MQTTLOGIN_STATUS_PORT`:

- `/ready`: 200 once the first full read is done (and still 200 while the table is stale, since
  the broker keeps serving the last logins it read), 503 before, and 503 with the reason when the
  plugin could not start (a bad setting, a broker setting of [Fail-safe start](#fail-safe-start-required)
  missing, a setting provider the broker did not build). Use it as the broker's readiness probe. When the status port itself
  cannot be opened there is no `/ready` at all, and the reason is only in the broker's standard output.
- `/metrics`: Prometheus text format.

| Metric | Meaning |
|---|---|
| `mqtt_login_broken` | 1 when the plugin could not start: it refuses every login and every permission check. |
| `mqtt_login_auth_refusals_total{reason}` | Logins refused: `broken`, `not_ready`, `no_credentials`, `client_id_mismatch`, `unknown_login`, `bad_password`, `error`. |
| `mqtt_login_permission_refusals_total{action,reason}` | Permission checks denied, by action (`publish`, `subscribe`, `connect`) and reason (`broken`, `unknown_login`, `rotated`, `not_granted`, `error`). |
| `mqtt_login_disconnects_total{reason}` | Open connections told to close: `removed`, `rotated`. |
| `mqtt_login_disconnect_check_errors_total` | Disconnect checks that failed (the connection is then kept). |
| `mqtt_login_full_reads_total{result}` | Full reads of the objects: `success`, `failure`. |
| `mqtt_login_first_read_done` | 1 once the first full read is done. |
| `mqtt_login_table_confirmed` | 1 while the table follows the cluster (a full read, then a live watch); 0 while stale. |
| `mqtt_login_table_age_seconds` | Seconds since a full read or a watch bookmark last confirmed the table. |
| `mqtt_login_logins` | Logins in the table. |
| `mqtt_login_invalid_objects` | Objects that break the type's rules (they give no rights). |
| `mqtt_login_conflicting_objects` | Objects claiming a client id another object claims (they give no rights). |

Every labelled series exists from the start at 0.

## Security

- **Without the fail-safe settings, a plugin the broker cannot load leaves the broker open.** With
  no auth provider at all, BifroMQ 4.0.1 falls back to a development one that accepts every login
  and grants every topic, even with `authProviderFQN` set; it only logs `No auth provider plugin
  available, use DEV ONLY one instead` (in `logs/plugin.log`). The plugin turns its own start-up
  errors into refusals, but it cannot act when its login check never loads. The six settings in
  [Fail-safe start](#fail-safe-start-required) make such a broker refuse every connection. Also:
  - Make `/ready` the broker's readiness probe, as the example does. A plugin that did not load
    serves no `/ready`, so the pod never becomes ready and its Service sends it no clients (unless
    the Service sets `publishNotReadyAddresses`, or clients connect to the pod directly).
  - After every install or upgrade, once a real login is accepted (a broker still warming up refuses
    everyone), check that a made-up one is refused:
    `mosquitto_pub -h <broker> -i nobody -u nobody -P x -t x -m x` must fail.
- **Turn the broker's HTTP API off.** BifroMQ 4.0.1 serves it on port 8091 by default and never asks
  the plugin: anyone who can reach that port can, without a login, publish to any topic, close any
  connection and read a session's details, its stamp included. Set `apiServerConfig.enable: false`,
  as [`examples/bifromq-standalone.yml`](examples/bifromq-standalone.yml) does.
- **Writing MqttLogin objects is broker access.** Anyone who can create or update MqttLogin
  objects in the watched namespace can make a login with any rights. Grant `create`, `update`,
  `patch` and `delete` on `mqttlogins` only to whatever issues logins, and keep the type out of
  broad roles (for example, do not add the aggregation labels that put it into the built-in
  `edit` or `view` roles). A deleted object, or many deleted at once, takes effect at once:
  there is no hold, so a bad deploy that deletes logins locks those clients out until it is
  reverted.
- **A last will can outlive its login.** The broker checks a will's topic when the client connects,
  and BifroMQ 4.0.1 does not check it again: a will may still be published when the session is
  ended, even when it ends because the login was deleted or its password changed.
- **The stored hash is unsalted SHA-256** (`sha256:`, the only algorithm accepted today). Anyone who can read the objects (`get`, `list` or
  `watch` on `mqttlogins`) can test guesses against every hash offline, fast. Use only random
  passwords with at least 128 bits of entropy (`openssl rand -hex 32` gives 256); never a chosen
  word or a password used elsewhere. Read access is for the broker alone
  ([`examples/rbac.yaml`](examples/rbac.yaml)).
- The broker's service account needs only `get`, `list` and `watch` on `mqttlogins`; the plugin
  never reads Secrets.

To report a vulnerability, see [SECURITY.md](SECURITY.md).

## Building and testing

Everything builds in Docker; no Java or Maven is needed on the host.

```bash
docker buildx build -t bifromq-k8s .  # the image; runs every unit test
scripts/smoke.sh bifromq-k8s        # the image holds the plugin directory and nothing else
scripts/release-build.sh 0.0.0-dev  # the release assets, into dist/
livetest/run.sh                     # the plugin in a real broker against k3s
```

The [live test](livetest/README.md) runs the official broker with the plugin against a real
Kubernetes API server (k3s) and real MQTT clients, and checks logins, rights, rotation, removal,
an API outage, bad logins from the broker's first moment on, and a broker with no plugin at all, end
to end. CI runs all four on every pull request.

## Extending

The code is split so the decisions are plain Java with no Kubernetes or broker types:

- `core` (`io.github.mcurcio.bifromq.k8s.core`): `Settings`, `StartUp` (whether the plugin
  started), `Built` (whether an extension was built), `FailSafeSettings` (whether the broker's
  protocol switches are off), `LoginValidator` (the type's rules, applied again), `PasswordHash`
  (the `passwordHash` form, the password check and the session stamp), `LoginTable` (the table and
  its staleness), `TopicFilters` (MQTT matching, one filter covering another, two filters sharing a
  topic) and `AclRule` (what a login may publish and subscribe to).
- `kube`: `LoginWatcher` (list and watch), `StatusServer` and `PluginMetrics`.
- The extensions (`MqttLoginAuthProvider`, `MqttLoginClientBalancer`) only read the table;
  `MqttLoginSettingProvider` reads only whether the login check was built, and the tenant.

A change to the type changes `deploy/mqttlogin-crd.yaml` and `LoginValidator` together;
`SchemaContractTest` fails when they disagree. See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[Apache License 2.0](LICENSE).
