package tvport;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

public final class Main {
    static final String VERSION = "2.1.0";
    private static final String HELP = """
            TvPort — convert supported Android activities and web assets into webOS IPKs.

              tvport inspect <apk> [--web-root <assets/directory> | --adapter <directory>] [--json]
                  Identify the application type and whether conversion is supported.
              tvport convert <apk> [-o|--output <directory>] [--web-root <assets/directory> | --adapter <directory>] [--json]
                  Create an IPK. By default, the output is saved alongside the APK.
                  --web-root selects an assets directory containing index.html or index.htm.
                  --adapter selects a locally supplied web application directory.
              tvport --convert <apk> <directory>
                  Legacy conversion syntax.
              tvport --help
                  Show this help.
              tvport --version
                  Show the TvPort version.

            Exit codes: 0 success, 1 file or conversion error, 2 invalid arguments,
            3 unsupported conversion.
            """;

    private Main() {}

    public static void main(String[] args) {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(System.err, true, StandardCharsets.UTF_8));
        System.exit(run(args));
    }

    static int run(String[] args) {
        boolean json = Arrays.asList(args).contains("--json");
        if (Arrays.equals(args, new String[]{"--help"})) {
            System.out.print(HELP);
            return 0;
        }
        if (Arrays.equals(args, new String[]{"--version"})) {
            System.out.println(VERSION);
            return 0;
        }
        if (args.length == 0) return error(2, "Missing command. Use --help.", json);

        String apk = null;
        String output = null;
        String webRoot = null;
        String adapter = null;
        boolean inspect = args[0].equals("inspect");
        if (args[0].equals("--convert") && args.length == 3 && value(args[1]) && value(args[2])) {
            apk = args[1];
            output = args[2];
        } else if (inspect || args[0].equals("convert")) {
            boolean hasJson = false;
            for (int i = 1; i < args.length; i++) {
                String argument = args[i];
                if (argument.equals("--json") && !hasJson) hasJson = true;
                else if (argument.equals("--web-root") && webRoot == null && i + 1 < args.length && value(args[i + 1]))
                    webRoot = args[++i];
                else if (argument.equals("--adapter") && adapter == null && i + 1 < args.length && value(args[i + 1]))
                    adapter = args[++i];
                else if ((argument.equals("-o") || argument.equals("--output")) && !inspect
                        && output == null && i + 1 < args.length && value(args[i + 1]))
                    output = args[++i];
                else if (value(argument) && apk == null) apk = argument;
                else return error(2, "Invalid argument: " + argument + ". Use --help.", json);
            }
        } else return error(2, "Unknown command. Use --help.", json);

        if (apk == null) return error(2, "An APK path is required. Use --help.", json);
        if (webRoot != null && adapter != null)
            return error(2, "--web-root and --adapter are mutually exclusive.", json);

        try {
            Path apkPath = Path.of(apk).toAbsolutePath().normalize();
            Path adapterPath = adapter == null ? null : Path.of(adapter);
            if (inspect) {
                Analysis result = Converter.inspect(apkPath, webRoot, adapterPath);
                if (json) System.out.println(Json.object(fields(result)));
                else System.out.printf("Package: %s%nVersion: %s%nTitle: %s%nwebOS ID: %s%nMode: %s%n%s%n",
                        result.packageName(), result.version(), result.title(), result.appId(), result.mode(), result.details());
            } else {
                Path destination = output == null ? apkPath.getParent() : Path.of(output);
                Converter.Result result = Converter.convert(apkPath, destination, webRoot, adapterPath);
                if (json) {
                    Map<String, Object> response = fields(result.analysis());
                    response.put("outputPath", result.outputPath().toString());
                    System.out.println(Json.object(response));
                } else System.out.println(result.outputPath());
            }
            return 0;
        } catch (UnsupportedOperationException ex) {
            return error(inspect ? 1 : 3, message(ex), json);
        } catch (Exception ex) {
            return error(1, message(ex), json);
        }
    }

    private static boolean value(String argument) {
        return !argument.isBlank() && !argument.startsWith("-");
    }

    private static String message(Exception ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    private static int error(int code, String message, boolean json) {
        System.err.println(json ? Json.object(Map.of("error", message)) : message);
        return code;
    }

    private static Map<String, Object> fields(Analysis analysis) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("packageName", analysis.packageName());
        fields.put("version", analysis.version());
        fields.put("title", analysis.title());
        fields.put("appId", analysis.appId());
        fields.put("mode", analysis.mode());
        fields.put("details", analysis.details());
        return fields;
    }
}
