# mobius

Manifest generator for [Twintail Launcher](https://github.com/TwintailTeam/TwintailLauncher).
Reads game launcher APIs and writes zstd compressed protobuf manifests (`.ttm`) and a `repository.json` index.

<!-- TOC -->
* [mobius](#mobius)
    * [Build](#build)
    * [Usage](#usage)
    * [Configs](#configs)
    * [Credits](#credits)
    * [Contributing](#contributing)
<!-- TOC -->

## Build

Requires: `JDK 27`.

```
./gradlew jar
```

Output in `build/libs/`: `mobius.jar`, `mobius.desc`, `configs/`.

`gradlew clean` deletes `build/libs/`.

## Usage

```
java -jar build/libs/mobius.jar help
java -jar build/libs/mobius.jar games
java -jar build/libs/mobius.jar extract hk4e_global
java -jar build/libs/mobius.jar encode --out manifests
java -jar build/libs/mobius.jar encode hk4e_global --out manifests
java -jar build/libs/mobius.jar decode --out manifests --json-out dump
```

- Biz arguments limit a run to those games.
- `extract` prints manifests as JSON without writing files.
- `encode` appends to the manifest already on disk. `--fresh` replaces it.
- `port` imports version history from old JSON manifests, `--from <dir>`.
- `--configs <dir>`: config tree to use. Default: `configs/` next to the jar.
- `--save-responses <dir>`: save every API response.
- `--offline <dir>`: replay saved responses.

## Configs

```
configs/
  mobius.yml          providers, http, repositories
  providers/          regions, catalog, sources
  schemas/            API data to proto fields
  static_configs/     per game data not served by an API
```

Reference: [SCHEMA.md](SCHEMA.md).
Examples: `examples/`, run with `--configs examples --offline examples/responses`.

`src/main/resources/configs/` is gitignored. Use `--configs`, put a tree next to the jar, or put it in `src/main/resources/configs/` for IDE runs.

## Credits

- [shadowmaster435](https://github.com/shadowmaster435) for [Parsinator](https://github.com/shadowmaster435/Parsinator) a text parser library parsing our `YAML` special syntax
- [Google protobuf Team](https://protobuf.dev) for [Protobuf](https://protobuf.dev) compiler and proto schema language which is core of `.ttm` files
- [Luben](https://github.com/luben) for [zstd-jni](https://github.com/luben/zstd-jni) a java bindings for zstd responsible for compressing `.ttm` files

## Contributing

Feel free to open issues and pull requests for fixes and related issues, they will be addressed in order of priority that maintainers choose!
