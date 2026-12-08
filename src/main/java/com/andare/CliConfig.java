package com.andare;

import com.andare.agent.AgentMode;
import com.andare.model.ModelClientFactory;
import com.andare.model.profile.HardwareProfile;
import com.andare.model.profile.ModelInferenceOptions;
import com.andare.model.profile.ModelPreset;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * Immutable parsed CLI and {@code ANDARE_*} configuration (100% local, zero API keys).
 */
public record CliConfig(
        Path projectDir,
        String languageId,
        AgentMode mode,
        String plannerModel,
        String coderModel,
        String coderPresetName,
        String provider,
        String host,
        boolean autoStartRuntime,
        boolean color,
        String taskPrompt,
        String explainTarget,
        String logPath,
        boolean structureOnly,
        boolean mapOnly,
        boolean showHelp,
        boolean showVersion,
        ModelInferenceOptions inferenceOverrides) {

    public static final String VERSION = "0.1.0-SNAPSHOT";

    public static CliConfig parse(String[] args, Map<String, String> env, HardwareProfile hardware) {
        Path project = Path.of(envOrDefault(env, "ANDARE_PROJECT", "."));
        String lang = envOrDefault(env, "ANDARE_LANG", "");
        AgentMode mode = AgentMode.fromString(envOrDefault(env, "ANDARE_MODE", "code"));

        String planner = envOrDefault(env, "ANDARE_PLANNER_MODEL", ModelPreset.recommendedPlannerFor(hardware).modelId());
        ModelPreset defaultCoderPreset = ModelPreset.recommendedCoderFor(hardware);
        String presetArg = envOrDefault(env, "ANDARE_CODER_PRESET", "");
        String coderModelEnv = envOrDefault(env, "ANDARE_CODER_MODEL", "");

        ModelPreset activePreset = defaultCoderPreset;
        if (!presetArg.isBlank()) {
            activePreset = ModelPreset.fromId(presetArg)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown coder preset: " + presetArg));
        }
        String coder = !coderModelEnv.isBlank() ? coderModelEnv : activePreset.modelId();
        String presetName = !coderModelEnv.isBlank() ? "custom" : activePreset.presetId();

        String provider = envOrDefault(env, "ANDARE_PROVIDER", ModelClientFactory.PROVIDER_OLLAMA);
        String host = envOrDefault(env, "ANDARE_HOST", "");
        boolean autoStart = !isTruthy(env.get("ANDARE_NO_AUTOSTART"));
        boolean color = !isTruthy(env.get("ANDARE_NO_COLOR")) && (env.get("NO_COLOR") == null);

        String taskPrompt = "";
        String explainTarget = "";
        String logPath = "";
        boolean structureOnly = false;
        boolean mapOnly = false;
        boolean showHelp = false;
        boolean showVersion = false;

        Integer numCtx = null;
        Integer numGpu = null;
        Integer numThread = null;
        Double temperature = null;
        Integer maxReplyTokens = null;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> showHelp = true;
                case "-v", "--version" -> showVersion = true;
                case "--structure" -> structureOnly = true;
                case "--map" -> mapOnly = true;
                case "--helper" -> mode = AgentMode.HELPER;
                case "--no-autostart" -> autoStart = false;
                case "--no-color" -> color = false;
                case "--project", "-p" -> project = Path.of(requireValue(args, ++i, arg));
                case "--lang", "-l" -> lang = requireValue(args, ++i, arg);
                case "--mode", "-m" -> mode = AgentMode.fromString(requireValue(args, ++i, arg));
                case "--planner-model" -> planner = requireValue(args, ++i, arg);
                case "--coder-model" -> {
                    coder = requireValue(args, ++i, arg);
                    presetName = "custom";
                }
                case "--coder-preset" -> {
                    String val = requireValue(args, ++i, arg);
                    ModelPreset p = ModelPreset.fromId(val)
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "Unknown --coder-preset '" + val
                                            + "' (expected: liquid, liquid-fast, liquid-big, liquid-8b, liquid-1.2b, qwen, qwen-7b, ministral, ministral-reasoning, codestral-local, mellum, mellum-thinking, codestral-22b)"));
                    coder = p.modelId();
                    presetName = p.presetId();
                }
                case "--single-model" -> {
                    String single = requireValue(args, ++i, arg);
                    planner = single;
                    coder = single;
                    presetName = "single";
                }
                case "--provider" -> provider = requireValue(args, ++i, arg);
                case "--host" -> host = requireValue(args, ++i, arg);
                case "-t", "--task" -> taskPrompt = requireValue(args, ++i, arg);
                case "--explain" -> {
                    explainTarget = requireValue(args, ++i, arg);
                    mode = AgentMode.HELPER;
                }
                case "--log" -> logPath = requireValue(args, ++i, arg);
                case "--num-ctx" -> numCtx = Integer.parseInt(requireValue(args, ++i, arg));
                case "--num-gpu" -> numGpu = Integer.parseInt(requireValue(args, ++i, arg));
                case "--num-thread" -> numThread = Integer.parseInt(requireValue(args, ++i, arg));
                case "--temperature" -> temperature = Double.parseDouble(requireValue(args, ++i, arg));
                case "--max-reply-tokens" -> maxReplyTokens = Integer.parseInt(requireValue(args, ++i, arg));
                case "--api-key" -> throw new IllegalArgumentException(
                        "Andare is strictly 100% local and never accepts API keys.");
                default -> {
                    if (arg.startsWith("-")) {
                        throw new IllegalArgumentException("Unknown option: " + arg + " (run with --help)");
                    }
                    if (taskPrompt.isEmpty()) {
                        taskPrompt = arg;
                    } else {
                        taskPrompt = taskPrompt + " " + arg;
                    }
                }
            }
        }

        if (host.isBlank()) {
            host = ModelClientFactory.PROVIDER_OPENAI_COMPATIBLE.equalsIgnoreCase(provider)
                    ? ModelClientFactory.DEFAULT_OPENAI_COMPATIBLE_HOST
                    : ModelClientFactory.DEFAULT_OLLAMA_HOST;
        }

        ModelInferenceOptions overrides = new ModelInferenceOptions(
                numCtx, numGpu, numThread, null, null, null, null, temperature, maxReplyTokens);

        return new CliConfig(
                project.toAbsolutePath().normalize(),
                lang,
                mode,
                planner,
                coder,
                presetName,
                provider,
                host,
                autoStart,
                color,
                taskPrompt,
                explainTarget,
                logPath,
                structureOnly,
                mapOnly,
                showHelp,
                showVersion,
                overrides);
    }

    public static String helpText() {
        return """
                Andare %s — Local-first Java coding companion & mentor CLI (zero API keys)

                USAGE:
                  ./andare [options] [task]

                MODES & ONE-SHOT COMMANDS:
                  --project, -p <dir>          Project directory (default: current dir)
                  --lang, -l <id>              Language pack (default: auto-detect, e.g. java)
                  --mode, -m <code|plan|helper> Active mode (default: code)
                  --helper                     Start directly in Helper / Mentor mode
                  -t, --task <prompt>          Run a single coding/planning task and exit
                  --explain <target>           Explain Class, Class#method, or file[:lines] in Helper mode
                  --log <path>                 Analyze a log file (standalone or pinned for --task)
                  --structure                  Print project structure offline and exit
                  --map                        Print ultra-dense AST repo map offline (0 LLM tokens) and exit

                LOCAL MODELS (100%% LOCAL, ZERO API KEYS):
                  --planner-model <name>       Planner & helper model (default: liquid LFM3-1.7B on 8 GB, ministral on 16 GB+)
                  --coder-preset <preset>      liquid | liquid-fast | liquid-big | liquid-8b | qwen | qwen-7b | ministral | codestral-local | mellum | codestral-22b
                  --coder-model <name>         Custom local Ollama/GGUF coder model ID
                  --single-model <name>        Use one local model for both planning and coding
                  --provider <ollama|openai-compatible>  Local backend provider (default: ollama)
                  --host <url>                 Local backend URL (default: http://localhost:11434)
                  --no-autostart               Do not auto-start local `ollama serve`
                  --no-color                   Disable ANSI color output

                INFERENCE TUNING:
                  --num-ctx <tokens>           Override context window
                  --num-gpu <layers>           Override GPU layers (0 = CPU mmap)
                  --num-thread <n>             Override CPU threads
                  --temperature <f>            Override sampling temperature
                  --max-reply-tokens <n>       Override max output tokens

                EXAMPLES:
                  ./andare --project ../ecco --structure
                  ./andare --project ../ecco --log app.log
                  ./andare --project ../ecco --explain Main
                  ./andare --project ../ecco --coder-preset mellum
                  ./andare --project ../ecco -t "Add null guard in CliConfig and run tests"
                """.formatted(VERSION);
    }

    private static String envOrDefault(Map<String, String> env, String key, String fallback) {
        if (env == null) {
            return fallback;
        }
        String val = env.get(key);
        return (val == null || val.isBlank()) ? fallback : val.trim();
    }

    private static boolean isTruthy(String val) {
        if (val == null) {
            return false;
        }
        String lower = val.trim().toLowerCase();
        return "1".equals(lower) || "true".equals(lower) || "yes".equals(lower);
    }

    private static String requireValue(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }
}
