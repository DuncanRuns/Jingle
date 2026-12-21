package xyz.duncanruns.jingle.instance;

import com.github.tuupertunut.powershelllibjava.PowerShellExecutionException;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import xyz.duncanruns.jingle.Jingle;
import xyz.duncanruns.jingle.util.*;
import xyz.duncanruns.jingle.util.CommandLineUtil.CommandLineArgs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class InstanceInfo {
    public String versionString;
    public Path instancePath;

    InstanceInfo(String versionString, Path instancePath) {
        this.versionString = versionString;
        this.instancePath = instancePath;
    }

    /**
     * Uses powershell to get the command line of a Minecraft instance and retrieve relevant information about it
     *
     * @param pid the pid of the Minecraft instance
     * @return the extracted instance info of the Minecraft instance
     */
    public static Optional<InstanceInfo> getInstanceInfoFromHwnd(int pid) {
        Jingle.log(Level.DEBUG, "InstanceInfo: getting info from " + pid);

        Map<String, String> environmentVariables = ProcEnvUtil.getEnvironmentVariablesFromPid(pid).orElse(Collections.emptyMap());
        CommandLineArgs commandLineArgs = CommandLineUtil.getCommandLineArgs(pid).orElse(CommandLineArgs.EMPTY);

        if (environmentVariables.isEmpty() && commandLineArgs.args.isEmpty()) {
            return Optional.empty();
        }

        Path instancePath = getInstancePath(environmentVariables, commandLineArgs);
        if (instancePath == null) return Optional.empty();

        String versionString = getVersionString(environmentVariables, commandLineArgs, instancePath);

        return Optional.of(new InstanceInfo(versionString, instancePath));

    }

    private static String getVersionString(Map<String, String> environmentVariables, CommandLineArgs commandLineArgs, Path instancePath) {
        String versionString = null;
        for (VersionProvider versionProvider : getVersionProviders(environmentVariables, commandLineArgs, instancePath)) {
            Optional<String> versionAttempt = versionProvider.getVersion();
            if (versionAttempt.isPresent()) {
                if (!isValidMCVersion(versionAttempt.get())) {
                    Jingle.log(Level.DEBUG, "InstanceInfo: Found invalid version from " + versionProvider.getName() + " (" + versionAttempt.get() + ").");
                    continue;
                }
                versionString = versionAttempt.get();
                Jingle.log(Level.DEBUG, "InstanceInfo: Found version from " + versionProvider.getName() + " (" + versionString + ").");
                break;
            }
        }
        if (versionString == null) {
            Jingle.log(Level.DEBUG, "InstanceInfo: Defaulting to 1.16.1.");
            versionString = "1.16.1";
        }
        return versionString;
    }

    private static @Nullable Path getInstancePath(Map<String, String> environmentVariables, CommandLineArgs commandLineArgs) {
        Path instancePath = Optional.ofNullable(environmentVariables.getOrDefault("INST_MC_DIR", null)).map(Paths::get).orElse(null);
        if (instancePath != null) {
            Jingle.log(Level.DEBUG, "InstanceInfo: Found instance path from environment variables.");
        } else {
            instancePath = Optional.ofNullable(commandLineArgs.getOption("gameDir")).map(Paths::get).orElse(null);
            if (instancePath != null) {
                Jingle.log(Level.DEBUG, "InstanceInfo: Found instance path from command line.");
            } else {
                // Djava.library.path
                Path libraryPath = Optional.ofNullable(commandLineArgs.getOption("Djava.library.path")).map(Paths::get).orElse(null);
                if (libraryPath == null) {
                    return null;
                }
                Path dotMinecraftSibling = libraryPath.resolveSibling(".minecraft");
                if (Files.isDirectory(dotMinecraftSibling)) {
                    instancePath = dotMinecraftSibling;
                }
                Path minecraftSibling = libraryPath.resolveSibling("minecraft");
                if (Files.isDirectory(minecraftSibling)) {
                    instancePath = minecraftSibling;
                }
                if (instancePath != null) {
                    Jingle.log(Level.DEBUG, "InstanceInfo: Found instance path from Djava.library.path.");
                } else {
                    return null;
                }
            }
        }
        return instancePath;
    }

    private static List<VersionProvider> getVersionProviders(Map<String, String> environmentVariables, CommandLineArgs commandLineArgs, Path instancePath) {
        return Arrays.asList(
                new VersionProvider(() -> Optional.ofNullable(environmentVariables.getOrDefault("INST_MC_VER", null)), "environment variables"),
                new VersionProvider(() -> Optional.ofNullable(commandLineArgs.getOption("version")).map(InstanceInfo::cleanVanillaVersion), "command line"),
                new VersionProvider(() -> getVersionFromMMCPack(instancePath), "mmc-pack.json"),
                new VersionProvider(() -> getVersionWithGameJson(instancePath), "game.json")
        );
    }

    private static boolean isValidMCVersion(String versionString) {
        VersionUtil.Version version = MCVersionUtil.findVersion(versionString);
        return version != null;
    }

    private static String cleanVanillaVersion(String versionString) {
        Matcher matcher = Pattern.compile("([a-zA-Z-]+-[\\d.]+-?)").matcher(versionString);
        if (matcher.find()) {
            return versionString.replace(matcher.group(1), "");
        }
        return versionString;
    }

    private static Optional<String> getVersionFromMMCPack(Path instancePath) {
        Path mmcPack = instancePath.resolveSibling("mmc-pack.json");
        if (!Files.exists(mmcPack)) return Optional.empty();

        JsonObject jsonObject;
        try {
            jsonObject = FileUtil.readJson(mmcPack);
        } catch (IOException e) {
            Jingle.log(Level.ERROR, "Failed to read mmc-pack.json: " + ExceptionUtil.toDetailedString(e));
            return Optional.empty();
        }
        for (String requiredKey : new String[]{"formatVersion", "components"}) {
            if (!jsonObject.has(requiredKey)) {
                Jingle.log(Level.DEBUG, "InstanceInfo: mmc-pack.json does not have " + requiredKey + ".");
                return Optional.empty();
            }
        }
        if (jsonObject.get("formatVersion").getAsInt() != 1) {
            Jingle.log(Level.DEBUG, "InstanceInfo: mmc-pack.json format version is not 1.");
            return Optional.empty();
        }

        return jsonObject.getAsJsonArray("components").asList().stream()
                .filter(JsonElement::isJsonObject)
                .map(JsonElement::getAsJsonObject)
                .filter(j -> j.has("uid"))
                .filter(j -> Objects.equals(j.get("uid").getAsString(), "net.minecraft"))
                .filter(j -> j.has("version"))
                .findFirst()
                .map(j -> j.get("version").getAsString());
    }

    private static Optional<String> getVersionWithGameJson(Path instancePath) {
        try {
            JsonObject json = FileUtil.readJson(instancePath.resolve("game.json"));
            if (json.has("Version")) {
                return Optional.of(json.get("Version").getAsString());
            }
        } catch (Exception ignored) {
        }
        return Optional.empty();
    }

    private static String getCommandLinePS(int pid) {
        try {
            return PowerShellUtil.execute("$proc = Get-CimInstance Win32_Process -Filter \"ProcessId = PIDHERE\";$proc.CommandLine".replace("PIDHERE", String.valueOf(pid)));
        } catch (PowerShellExecutionException | IOException e) {
            Jingle.logError("Failed to get command line via powershell.", e);
            return null;
        }
    }

    @Override
    public String toString() {
        return "InstanceInfo{" +
                "versionString='" + this.versionString + '\'' +
                ", instancePath=" + this.instancePath +
                '}';
    }

    private static class VersionProvider {
        private final Supplier<Optional<String>> versionSupplier;
        private final String name;

        public VersionProvider(Supplier<Optional<String>> versionSupplier, String name) {
            this.versionSupplier = versionSupplier;
            this.name = name;
        }

        public final Optional<String> getVersion() {
            return this.versionSupplier.get();
        }

        public String getName() {
            return this.name;
        }
    }
}
