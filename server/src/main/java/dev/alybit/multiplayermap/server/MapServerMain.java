package dev.alybit.multiplayermap.server;

import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class MapServerMain {
    private static final Logger LOGGER = Logger.getLogger("multiplayermap");

    private MapServerMain() {
    }

    public static void main(String[] args) {
        System.setProperty("java.util.logging.SimpleFormatter.format", "[%1$tF %1$tT] %4$s %3$s - %5$s%6$s%n");
        CliOptions options;
        try {
            options = CliOptions.parse(args);
        } catch (ConfigException e) {
            System.err.println("Error: " + e.getMessage());
            System.err.println();
            printUsage();
            System.exit(2);
            return;
        }
        if (options.help) {
            printUsage();
            return;
        }

        ServerConfig config;
        try {
            config = ServerConfig.load(options.config, options.host, options.port, options.dataDir, System.getenv());
        } catch (ConfigException e) {
            System.err.println("Configuration error: " + e.getMessage());
            System.exit(2);
            return;
        }

        MapServer server;
        try {
            server = new MapServer(config);
        } catch (Exception e) {
            System.err.println("Could not start map server: " + e.getMessage());
            LOGGER.log(Level.SEVERE, "Startup failed", e);
            System.exit(1);
            return;
        }

        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "map-shutdown"));
        LOGGER.info(() -> "Multiplayer Map server " + server.version() + " listening on http://"
                + config.host() + ":" + server.port());
        LOGGER.info(() -> "Data directory: " + config.dataDir().toAbsolutePath().normalize()
                + " | stale after " + config.staleAfterMinutes() + " min"
                + " | rate limit " + config.rateLimitPerMinute() + " req/min"
                + " | trustProxy=" + config.trustProxy());
        if (config.passwordWasPlaintext()) {
            LOGGER.warning("A plaintext password is configured. Prefer MPMAP_PASSWORD or passwordSha256 and put the server behind HTTPS.");
        } else {
            LOGGER.info("Using a SHA-256 password digest. Terminate HTTPS in front of this server before exposing it to the internet.");
        }
        if (config.host().equals("0.0.0.0") || config.host().equals("::")) {
            LOGGER.warning("The listener binds all interfaces. Use a firewall and HTTPS reverse proxy for public deployments.");
        }
    }

    private static void printUsage() {
        System.out.println("""
                Multiplayer Map server

                Usage: multiplayer-map-server [options]

                Options:
                  --config <path>    JSON config file (default: ./config.json if present)
                  --host <address>   Bind address (overrides config / MPMAP_HOST)
                  --port <port>      Bind port (overrides config / MPMAP_PORT)
                  --data-dir <path>  Map data directory (overrides config / MPMAP_DATA_DIR)
                  --help             Show this help

                Environment:
                  MPMAP_PASSWORD, MPMAP_PASSWORD_SHA256, MPMAP_HOST, MPMAP_PORT, MPMAP_DATA_DIR,
                  MPMAP_STALE_AFTER_MINUTES, MPMAP_RATE_LIMIT_PER_MINUTE, MPMAP_TRUST_PROXY,
                  MPMAP_TILE_CACHE_SIZE, MPMAP_REGION_CACHE_SIZE, MPMAP_THREADS

                A password is mandatory. Generate a digest with:
                  printf '%s' 'your-password' | sha256sum
                """);
    }

    private record CliOptions(Path config, String host, Integer port, Path dataDir, boolean help) {
        static CliOptions parse(String[] args) {
            Path config = null;
            String host = null;
            Integer port = null;
            Path dataDir = null;
            boolean help = false;
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                String value = null;
                int eq = arg.indexOf('=');
                if (arg.startsWith("--") && eq > 2) {
                    value = arg.substring(eq + 1);
                    arg = arg.substring(0, eq);
                }
                switch (arg) {
                    case "--help", "-h" -> help = true;
                    case "--config" -> {
                        value = value != null ? value : nextValue(args, ++i, arg);
                        config = Path.of(value);
                    }
                    case "--host" -> {
                        value = value != null ? value : nextValue(args, ++i, arg);
                        host = value;
                    }
                    case "--port" -> {
                        value = value != null ? value : nextValue(args, ++i, arg);
                        try {
                            port = Integer.parseInt(value);
                        } catch (NumberFormatException e) {
                            throw new ConfigException("--port must be an integer");
                        }
                    }
                    case "--data-dir" -> {
                        value = value != null ? value : nextValue(args, ++i, arg);
                        dataDir = Path.of(value);
                    }
                    default -> throw new ConfigException("Unknown argument: " + args[i]);
                }
            }
            return new CliOptions(config, host, port, dataDir, help);
        }

        private static String nextValue(String[] args, int index, String option) {
            if (index >= args.length || args[index].startsWith("--")) {
                throw new ConfigException("Missing value for " + option);
            }
            return args[index];
        }
    }
}
