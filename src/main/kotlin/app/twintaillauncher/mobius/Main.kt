package app.twintaillauncher.mobius;

import app.twintaillauncher.mobius.config.Config;
import app.twintaillauncher.mobius.lang.Arguments;
import app.twintaillauncher.mobius.lang.Parser;
import app.twintaillauncher.mobius.net.Api;
import app.twintaillauncher.mobius.tools.Hashes;
import app.twintaillauncher.mobius.tools.Port;
import app.twintaillauncher.mobius.tools.Restore;

import java.io.IOException;
import java.util.List;
import java.util.Map;

public final class Main {
    private static final String HELP = """
            Usage: java -jar mobius.jar <command> [biz...] [options]

            Commands:
              games                     List games and runners
              extract [biz...]          Print manifests as JSON
              encode [biz...]           Write manifests and repository.json
              decode [biz...]           Print .ttm files as JSON
              port [biz...]             Import old versions
              restore                   Rebuild .ttm files from JSON
              fill-hashes [biz...]      Fill missing sophon hashes
              help                      Show help

            Options:
              --configs <dir>           Config directory (default: ./configs)
              --provider <name>         Provider or provider/region
              --repository <id>         Repository
              --out <dir>               Manifest directory (default: manifests)
              --level <n>               Zstd level (default: 19)
              --fresh                   Replace instead of append
              --compact                 Compact JSON
              --save-responses <dir>    Save API responses
              --offline <dir>           Use saved API responses
              --help                    Show help

            Decode:
              --json-out <dir>          Write JSON files
              --message <name>          Proto message (default: TwintailManifest)

            Port:
              --from <dir>              Old JSON manifests
              --from-name <name>        JSON file name (default: <biz>)
              --pages <n>               Release pages (default: 3)
              --walk sophon             Walk sophon tags
              --walk json               Walk --from versions
              --walk yostar             Walk --versions
              --versions <a,b,c>        Versions for --walk yostar
              --assume-scenario <id>    Scenario for walked versions
              --scenario-from <v>       Minimum version for --assume-scenario
              --assume-sequence         Infer build_sequence
              --hash-index <dir>        Hash index files into <dir>

            Restore:
              --from <dir>              decode --json-out directory

            Fill-hashes:
              --write                   Write changes""";

    static void main(String[] args) {
        java.security.Security.setProperty("networkaddress.cache.ttl", "0");
        System.exit(run(args));
    }

    private static int run(String[] args) {
        try {
            Arguments parsed = Parser.arguments(HELP, args);
            Map<String, String> flags = parsed.flags();
            List<String> positional = parsed.positional();
            String command = positional.isEmpty() || flags.containsKey("help") ? "help" : positional.getFirst();
            List<String> rest = positional.isEmpty() ? List.of() : positional.subList(1, positional.size());
            if (flags.containsKey("configs")) Config.from(flags.get("configs"));
            return switch (command) {
                case "games" -> Commands.games(flags);
                case "extract" -> Commands.extract(rest, flags);
                case "encode" -> Commands.encode(rest, flags);
                case "decode" -> Commands.decode(rest, flags);
                case "port" -> Port.run(rest, flags);
                case "restore" -> Restore.run(rest, flags);
                case "fill-hashes" -> Hashes.run(rest, flags);
                case "help", "-h" -> {
                    System.out.println(HELP);
                    yield 0;
                }
                default -> {
                    System.err.println("unknown command: " + command);
                    System.out.println(HELP);
                    yield 2;
                }
            };
        } catch (Config.ConfigException | Api.ApiException e) {
            System.err.println("error: " + e.getMessage());
            return 1;
        } catch (IOException e) {
            System.err.println("io error: " + e.getMessage());
            return 1;
        }
    }
}
