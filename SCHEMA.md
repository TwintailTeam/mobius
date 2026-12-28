# Config reference

Runnable example:

```
java -jar build/libs/mobius.jar extract --configs examples --offline examples/responses
```

## Files

```
mobius.yml                  providers, http, repositories
providers/<name>.yml        regions, catalog, sources
schemas/<name>.yml          schema for provider <name>
schemas/common.yml          shared schema, used with extends
static_configs/<entry>.yml  static data for catalog entry <entry>
```

Unknown keys, unknown proto fields, unused static keys, bad expressions and unknown variables are errors. Errors give `file:line`.

## Strings

| Where | Kind |
|---|---|
| schema values, `from`, `each`, `expand`, `params`, catalog paths | expression |
| `when`, `filter`, `expect` | condition |
| `join`, `url`, `body`, `headers`, `auth` | template |

### Variables

`${name}` is replaced before parsing, in all strings including static configs.

Sources, later ones override earlier ones:

1. provider `vars`
2. region `vars`
3. `${region}`, `${region_name}`, `${entry}`, `${biz}`
4. entry `vars`, then the entry's region `vars` (static catalog)
5. source `params` and the probe `vary` value (requests only)

A variable can hold part of an expression:

```yaml
vars:
  asset: ".tar.gz,name!~=arm64"
...
archive_url: "assets[name~=${asset}].browser_download_url"
```

### Expressions

```
a.b.c              field
a[*]               all elements of a list, or all values of an object
a[2]               element by index
a[f=v]             f equals v
a[f!=v]            f is not v
a[f~=v]            f contains v, case insensitive
a[f!~=v]           f does not contain v
a[f^=v]            f starts with v
a[f!^=v]           f does not start with v
a[f=v, g~=w]       all tests
a[f={expr}]        test value read from an expression
a | b | 'x'        first one with a value
'x'  "x"  42  true literals
```

Filters keep all matches. Single fields use the first value, list fields use all.
An empty value after `~=`, `!~=`, `^=`, `!^=` matches nothing.

Name lookup for the first part of a path:

1. `@` names
2. a source of the provider
3. a field of the current `each` element

Use `@this.x` when `x` is both an element field and a source name.

```
@static.x                    static config
@entry.id .key .biz .status  catalog entry
@server.id .code .name .description .<extra>
@region.id .name
@this                        current each element
@parent                      element it came from, outer element in expand
@key                         object key, when each walks an object
@servers                     each: "@servers" only
```

### Conditions

```
x exists
x missing
x == 'v'
x != 'v'
x matches '^regex$'
not c
c and c
c or c
(c)
```

`==` is true if any value matches. Unquoted words and numbers are allowed on the right.
A YAML list of conditions means all of them.

### Templates

Text with `${var}`. `join` also takes `{expr}`, and gives nothing if any `{expr}` is empty. `{{` and `}}` are literal braces. Request templates take only `${var}`.

## mobius.yml

```yaml
providers: [hub, studio, runners]
http:
  connect_timeout_ms: 10000
  request_timeout_ms: 60000
  retries: 5
  retry_delay_ms: 750
  user_agent: "mobius/1.0"
  headers: { Accept: "application/json" }
repositories:
  games:
    message: TwintailManifest
    append: { field: game_manifest.version_list, key: version, max: 20 }
    output: { manifests: "@manifests", entries: "@entries" }
    group_by: game_key
    group: { key: "@key", name: "@name", regions: "@members" }
    entry: { id: "@id", display_name: "@region_name", servers: "@servers" }
    order: [starfall, skyline]
```

`message`: proto message of every manifest in the repository.

`append`: entries of `field` from the manifest on disk are kept if their `key` is not in the new one. `field` is a plain dotted path. `max: 0` is no limit.

`order`: keys in the order `repository.json` lists its entries, written the same way every run. The key is the group `key` with `group_by`, else the entry `id`. `manifests` follows the entries. Entries not listed go last, in their previous order.

`output`, `group`, `entry`: layout of `repository.json`. A value starting with `@` is an expression over the names below, for example `@servers` or `@servers[0].id`. Anything else is written as is. An expression with no value leaves the key out.

- `output`: `@manifests` `@entries`
- `group`: `@key` `@name` `@members`
- `entry`: `@id` `@name` `@game_key` `@region` `@region_name` `@publisher` `@manifest` `@size` `@servers`

## Providers

```yaml
enabled: true
repository: games
vars: { api: "https://api.example" }
http: { user_agent: "x", headers: { X-Client: "y" } }
auth: { type: yostar_md5, header: Authorization, game_tag: "${game_tag}", version: "1.0", salt: "s" }
regions:
  global: { name: Global, vars: {} }
  cn: { name: China, enabled: false, vars: {}, http: {}, auth: {} }
catalog: {}
sources: {}
```

Each region is a separate run, `<provider>/<region>`. No `regions` means one region, `global`.

`enabled: false` works on: provider, region, catalog entry, catalog entry region, source. Skipped entries stay in `repository.json`.

`auth.type`: `yostar_md5`, `elementa_lys` (`server_pubkey`, `sign_key`, optional `service`), `elementa_manifest` (`key`, `iv`), `none`.

### Static catalog

```yaml
catalog:
  mode: static
  biz: "${entry}_${region}"
  entries:
    skyline:
      vars: { slug: skyline }
      status: available
      repository: games
      regions:
        global: { vars: { build: win64 } }
        jp: { vars: { build: win64-jp } }
    archive:
      enabled: false
```

- `biz` default `${entry}_${region}`, can be set per entry.
- An entry with `regions` is only built in those regions.
- One server per entry, id = entry key.

### Dynamic catalog

```yaml
catalog:
  mode: dynamic
  from: games
  biz: "code"
  status:
    from: "state"
    map: { LIVE: available, SOON: reservation, CLOSED: eos }
    else: unknown
  servers:
    each: "servers[*]"
    id: "id"
    code: "package"
    name: "title"
    description: "subtitle"
    registry_key: "registry"
  entries:
    oldgame: { enabled: false }
    starfall: { vars: { channel: beta } }
```

- `from`: shared source, one element per entry.
- `biz`, `status`, `servers` are read from that entry.
- Entry key: biz without `_${region}`.
- Extra `servers` keys become `@server.<key>`.
- No servers: one server, id = entry id.
- `entries`: per entry `enabled` and `vars`.

### Sources

```yaml
sources:
  games:
    url: "${api}/games?lang=${lang}"
    expect: "status == 'ok'"
    root: "data.games[*]"
    key: "id"
  build:
    url: "${api}/build"
    method: POST
    headers: { X-Channel: "${channel}" }
    body: { package: "${package}", tag: "${tag}" }
    content_type: "application/json"
    auth: { type: none }
    expect: "status == 'ok'"
    root: "data"
    when: "branches.main.tag exists"
    params:
      package: "branches.main.package"
      tag: "branches.main.tag"
    entries: [starfall]
    required: false
    concurrency: 4
```

With `key`: shared. Fetched once per region, before the catalog. `root` selects the list, each element is stored under `key`.

Without `key`: per server. Fetched after the catalog, in file order.

- `params`: expressions, read per server, passed to the request as variables.
- A server is skipped if `when` fails or a param is empty.
- `entries`: only these entry keys.
- `root`: part of the response to keep. Default: all of it.
- `required: true`: a failed request fails the provider. Default: warning.
- `expect`: checked on every response.
- `body`: string, or YAML sent as JSON.
- `method` default `GET`. `content_type` default `application/json` when there is a body.

Saved responses: `<region>/<source>.json` (shared), `<region>/<source>_<server>.json` (per server), `<region>/<source>_<server>_<version>.json` (probe).

### Probe

```yaml
  patch:
    url: "${cdn}/patch?from=${from}"
    probe:
      vary: from
      from: "latest.version"
      walk: down
      attempts: 3
      wrap: 9
      lines: 1
      patch: -1
      stop_after: 1
      concurrency: 8
      filter: "patch exists"
```

Requests older versions, starting below `from`, with the version in `${vary}`.

- `walk: down`: one step at a time. `1.3.0` gives `1.2.9`, `1.2.8`, ...
- `walk: minor_lines`: `lines` minor versions down, patch from `wrap` (or `patch`) to 0.
- `attempts`: max requests.
- Responses passing `filter` are kept, up to `stop_after` (0 = all).
- The source value is the list of kept responses.

## Schemas

Keys are proto fields. Type, repetition and enum values come from the proto.

```yaml
extends: common
templates:
  md5: &md5
    "^(?!$)(?!md5:)": "md5:"
game_manifest:
  display_name: "games.title"
  feature_flags: "@static.features"
```

`extends: common`: start from `schemas/common.yml`. Maps merge, other values replace, `key: null` removes.

`templates`: ignored, for YAML anchors.

### Field forms

```yaml
latest_version: "branches.main.tag"                      # expression
version: 2                                               # constant
status: { from: "@entry.status", map: {}, else: X }      # value block
asset_info: { game_icon_url: "games.icon" }              # message block
full: { each: "build.files[*]", file_url: "url" }        # list block
scenario_config: { items: [ {}, {} ] }                   # fixed list
paths: "@static.paths"                                   # object copied into a message
```

An object fills a message by field name. A list of objects fills a list of messages. Unknown names are errors.

### Value block

```
from:     expression
const:    fixed value: string, number, bool or list
join:     template, "{a}/{b}"
sum:      sum of all numbers found
when:     condition
else:     value if nothing found, when fails, or map has no entry
replace:  { regex: replacement, ... } applied in order, $1 for groups
extract:  regex, or { regex: ..., as: "$1.$2" }; no match gives ""
map:      { from: to, ... }
```

Order: value, `replace`, `extract`, `map`.

### Message and list blocks

Message block: fields and optional `when`.

List block:

```
each:     one element per value; "@servers" for one per server
expand:   per each element, one element per value of this; outer element is @parent
filter:   condition per element
when:     condition for the whole list
items:    fixed list of message blocks, each with optional when
```

`each: "x[*]"` on an object goes through its keys in sorted order and sets `@key`.

### Output rules

- Message block with no fields set: not written.
- Message bound to an expression: always written. Use `when` to skip it.
- proto3 `optional` fields: always written, `false`/0 when unset.
- Empty strings, 0 and empty lists: not written.
- `oneof`: first member with a value.

## Static configs

File name = entry key.

```yaml
display_name: "Skyline"
features:
  enable_repair: true
post_install_steps:
  - &write_config
    os_policy: [OS_WINDOWS, OS_LINUX]
    write_file:
      file_path: "%game%/config.ini"
      content: |
        biz=${biz}
post_repair_steps:
  - *write_config
regions:
  jp:
    display_name: "スカイライン"
```

- Keys are read with `@static`. Every key must be read by the schema.
- `regions.<id>`: overrides for that region. Maps merge, lists replace.
- `${var}` uses the entry's variables. `%token%` is left for the launcher.
- `install_policy` on a step or `suspend_start`: `INSTALL_SOURCE_NATIVE`, `INSTALL_SOURCE_STEAM`. Empty means every install.
- Unset flags are `false`, unset strings are empty.
- `display_name` is also the repository entry name.
