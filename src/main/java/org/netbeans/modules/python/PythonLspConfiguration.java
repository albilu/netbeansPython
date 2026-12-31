package org.netbeans.modules.python;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.ToNumberPolicy;
import com.google.gson.reflect.TypeToken;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.swing.event.ChangeListener;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.netbeans.api.project.Project;
import org.netbeans.modules.lsp.client.LSPBindings;
import org.netbeans.modules.lsp.client.LanguageServerProviderAccessor;
import org.netbeans.modules.lsp.client.spi.LanguageServerProvider.LanguageServerDescription;
import org.netbeans.modules.python.project.PythonProject;
import org.openide.filesystems.FileObject;
import org.openide.util.Exceptions;
import org.openide.util.RequestProcessor;

/**
 * Sends pylsp its settings together with the interpreter of the project it
 * serves, so that Jedi completes the packages installed in that interpreter
 * instead of those of the plugin's own pylsp environment (#144).
 */
public final class PythonLspConfiguration {

    private static final Logger LOG = Logger.getLogger(PythonLspConfiguration.class.getName());
    private static final RequestProcessor WORKER = new RequestProcessor(PythonLspConfiguration.class.getName(), 1);
    /** Running Python servers and the project each was started for (null for files outside projects). */
    private static final Map<LSPBindings, Project> SERVERS = new WeakHashMap<>();
    /** Started servers that NetBeans has not initialized yet. */
    private static final Map<LanguageServerDescription, PendingConfiguration> PENDING = new ConcurrentHashMap<>();
    /** Reconfigures the servers after the default Python platform changed. */
    private static final RequestProcessor.Task PLATFORMS_CHANGED = WORKER.create(
            PythonLspConfiguration::reconfigureIfDefaultPlatformChanged, true);
    /** Auto-detection saves the platforms once per interpreter it finds; such a burst is handled once. */
    private static final int PLATFORMS_CHANGED_DELAY = 300;
    /** Creates a Jedi environment as pylsp does, with the env_vars read from stdin or else its own environment. */
    private static final String JEDI_CHECK = "import json, os, sys, jedi;"
            + " env = json.loads(sys.stdin.buffer.read().decode('utf-8'));"
            + " env = dict(os.environ) if env is None else env; env.pop('PYTHONPATH', None);"
            + " jedi.create_environment(sys.argv[1], safe=False, env_vars=env)";
    private static final long JEDI_CHECK_TIMEOUT_SECONDS = 30;
    private static final Gson GSON = new GsonBuilder()
            .setObjectToNumberStrategy(ToNumberPolicy.BIG_DECIMAL).create();
    private static final Type SETTINGS_TYPE = new TypeToken<Map<String, Object>>() {
    }.getType();

    /** Held here because NetBeans keeps its change listeners only weakly. */
    private static final ChangeListener BINDINGS_LISTENER = event -> configurePendingServers();

    /** Whether pylsp's Jedi can use an interpreter with the given env_vars (null: its own); replaced in tests. */
    static volatile BiPredicate<String, Map<?, ?>> jediCheck = (interpreter, envVars) -> jediAccepts(
            PythonUtility.getLspPythonExe(), interpreter, envVars, JEDI_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    /**
     * Defaults observed since the last platform refresh. During the debounce
     * delay a newly initialized server can already use the new default while
     * older servers still use the previous one. An empty path means no default.
     */
    private static final Set<String> DEFAULTS_USED = ConcurrentHashMap.newKeySet();

    static {
        // NetBeans fires this after it has initialized a server and published its bindings.
        LSPBindings.addChangeListener(BINDINGS_LISTENER);
    }

    private PythonLspConfiguration() {
    }

    /** Called by {@link PythonLspClient} for every start and restart of a server. */
    static void serverStarted(Project project, LanguageServerDescription description) {
        ServerReferences references = new ServerReferences(description);
        PENDING.put(description, new PendingConfiguration(project, references));
        Process process = LanguageServerProviderAccessor.getINSTANCE().getProcess(description);
        if (process != null) {
            // Forget servers that exit, also those NetBeans never initialized. The
            // callback lives as long as the process, so it must not keep the server
            // reachable: NetBeans stops an idle server once its bindings are not.
            process.onExit().thenRun(references::forget);
        }
    }

    static void configurePendingServers() {
        PENDING.forEach((description, pending) -> {
            LSPBindings bindings = LanguageServerProviderAccessor.getINSTANCE().getBindings(description);
            if (bindings != null && PENDING.remove(description, pending)) {
                synchronized (SERVERS) {
                    pending.references.bindings = new WeakReference<>(bindings);
                    Process process = LanguageServerProviderAccessor.getINSTANCE().getProcess(description);
                    if (process == null || process.isAlive()) {
                        SERVERS.put(bindings, pending.project);
                    }
                }
                WORKER.post(() -> {
                    try {
                        configure(bindings, pending.project, readSettings());
                    } catch (IOException ex) {
                        Exceptions.printStackTrace(ex);
                    }
                });
            }
        });
    }

    /** Waits until the configuration posted so far has been sent; for tests. */
    static void waitForPendingUpdates() {
        PLATFORMS_CHANGED.waitFinished();
        WORKER.post(() -> { }).waitFinished();
    }

    /** Sends the current interpreter to the running servers of a project, after its interpreter changed. */
    public static void configureProject(Project project) {
        WORKER.post(() -> {
            try {
                Map<String, Object> settings = readSettings();
                running().forEach((bindings, server) -> {
                    if (server != null && server.getProjectDirectory().equals(project.getProjectDirectory())) {
                        configure(bindings, server, settings);
                    }
                });
            } catch (IOException ex) {
                Exceptions.printStackTrace(ex);
            }
        });
    }

    /** Sends changed global settings to all Python servers, each with its own project's interpreter. */
    public static void configureRunningServers(Map<String, Object> settings) {
        WORKER.post(() -> running().forEach((bindings, project) -> configure(bindings, project, settings)));
    }

    /** Called after the Python platforms were saved, for example by Make Default or Remove in the Options. */
    public static void platformsChanged() {
        PLATFORMS_CHANGED.schedule(PLATFORMS_CHANGED_DELAY);
    }

    /** Servers that use the default platform get its new interpreter; the others keep theirs. */
    private static void reconfigureIfDefaultPlatformChanged() {
        if (DEFAULTS_USED.isEmpty() || DEFAULTS_USED.equals(Set.of(defaultPlatform()))) {
            return;
        }
        try {
            Map<String, Object> settings = readSettings();
            DEFAULTS_USED.clear();
            running().forEach((bindings, project) -> configure(bindings, project, settings));
        } catch (IOException ex) {
            Exceptions.printStackTrace(ex);
        }
    }

    private static Map<LSPBindings, Project> running() {
        synchronized (SERVERS) {
            return new HashMap<>(SERVERS);
        }
    }

    static void configure(LSPBindings bindings, Project project, Map<String, Object> settings) {
        DidChangeConfigurationParams params = configuration(settings, interpreter(project, settings));
        try {
            bindings.getWorkspaceService().didChangeConfiguration(params);
        } catch (RuntimeException ex) {
            // A server that has exited fails here; NetBeans starts and configures a new one when needed.
            LOG.log(Level.FINE, "Cannot configure a Python language server", ex);
            synchronized (SERVERS) {
                SERVERS.remove(bindings);
            }
        }
    }

    /**
     * The interpreter Jedi should use: the one chosen for the project, else a
     * {@code plugins.jedi.environment} set in the settings (returns null to keep
     * it), else the default Python platform. Returns null for an interpreter
     * that pylsp cannot use, because pylsp then fails every Jedi request.
     */
    static String interpreter(Project project, Map<String, Object> settings) {
        try {
            String interpreter = projectInterpreter(project);
            if (interpreter == null) {
                if (configuredEnvironment(settings) != null) {
                    return null;
                }
                interpreter = defaultPlatform();
                DEFAULTS_USED.add(interpreter);
            }
            if (interpreter.isBlank()) {
                return null;
            }
            if (!usable(interpreter, settings)) {
                LOG.log(Level.INFO, "pylsp cannot use the Python interpreter {0}; completion uses the language"
                        + " server''s own environment", interpreter);
                return null;
            }
            return interpreter;
        } catch (IOException | RuntimeException ex) {
            Exceptions.printStackTrace(ex);
            return null;
        }
    }

    /** The default platform's interpreter, "" if there is none or the platforms cannot be read. */
    private static String defaultPlatform() {
        try {
            String platform = PythonUtility.getPlatformPythonExe();
            return platform == null ? "" : platform;
        } catch (IOException | RuntimeException ex) {
            // For example a damaged platforms.json: keep pylsp's own environment.
            LOG.log(Level.INFO, "Cannot read the default Python platform", ex);
            return "";
        }
    }

    /**
     * Whether pylsp can use the interpreter. Jedi cannot start a missing or
     * non-executable file, something that is not Python, or a Python older
     * than it supports (3.9 with Jedi 0.20), and pylsp then fails every Jedi
     * request instead of falling back to its own environment.
     */
    private static boolean usable(String interpreter, Map<String, Object> settings) {
        File file = new File(interpreter);
        return file.isFile() && file.canExecute() && jediCheck.test(interpreter, envVars(settings));
    }

    /** The env_vars that pylsp passes to Jedi with these settings, or null if it passes its own environment. */
    private static Map<?, ?> envVars(Map<String, Object> settings) {
        Object envVars = copyMap(copyMap(settings.get("plugins")).get("jedi")).get("env_vars");
        return envVars instanceof Map && !((Map<?, ?>) envVars).isEmpty() ? (Map<?, ?>) envVars : null;
    }

    /**
     * Whether Jedi, run by the language server's Python, can create an
     * environment for the interpreter with the env_vars (null: its own environment).
     */
    static boolean jediAccepts(String lspPython, String interpreter, Map<?, ?> envVars, long timeout, TimeUnit unit) {
        Process process = null;
        try {
            process = new ProcessBuilder(lspPython, "-I", "-c", JEDI_CHECK, interpreter)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            try (OutputStream input = process.getOutputStream()) {
                input.write(GSON.toJson(envVars).getBytes(StandardCharsets.UTF_8));
            }
            if (process.waitFor(timeout, unit)) {
                return process.exitValue() == 0;
            }
            LOG.log(Level.INFO, "Python interpreter {0} did not start in time", interpreter);
        } catch (IOException ex) {
            LOG.log(Level.INFO, "Cannot check the Python interpreter " + interpreter, ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
        return false;
    }

    /** The interpreter selected for the project, or null if none was selected. */
    static String projectInterpreter(Project project) throws IOException {
        if (project == null) {
            return null;
        }
        FileObject configuration = project.getProjectDirectory().getFileObject("nbproject/project.properties");
        if (configuration != null) {
            Properties properties;
            try (InputStream input = configuration.getInputStream()) {
                properties = PythonUtility.loadProperties(input);
            }
            String interpreter = properties.getProperty("nbproject.python_path");
            if (interpreter != null && !interpreter.isBlank()) {
                return interpreter.strip();
            }
        }
        if (project instanceof PythonProject && PythonUtility.isPoetry((PythonProject) project)) {
            String lspPython = PythonUtility.getLspPythonExe();
            String poetryPython = PythonUtility.getPoetryPythonPath(lspPython, project.getProjectDirectory());
            if (!poetryPython.equals(lspPython)) {
                return poetryPython;
            }
        }
        return null;
    }

    /**
     * The pylsp settings to send: the global settings with
     * {@code plugins.jedi.environment} set to the given interpreter, if any.
     * The global settings are not modified.
     */
    static DidChangeConfigurationParams configuration(Map<String, Object> globalSettings, String interpreter) {
        Map<String, Object> settings = new HashMap<>(globalSettings);
        settings.remove("auto_pop_completion");
        Map<String, Object> plugins = copyMap(settings.get("plugins"));
        Map<String, Object> jedi = copyMap(plugins.get("jedi"));
        if (interpreter != null) {
            jedi.put("environment", interpreter);
        }
        // The default settings have "env_vars": {}. Once an environment is set,
        // Jedi starts its interpreter with exactly these variables, so an empty
        // map would leave it without PATH, HOME or (on Windows) SYSTEMROOT.
        // Without the key pylsp passes on its own environment.
        if (jedi.get("env_vars") instanceof Map && ((Map<?, ?>) jedi.get("env_vars")).isEmpty()) {
            jedi.remove("env_vars");
        }
        if (!jedi.isEmpty()) {
            plugins.put("jedi", jedi);
            settings.put("plugins", plugins);
        }
        return new DidChangeConfigurationParams(Map.of("pylsp", settings));
    }

    private static Object configuredEnvironment(Map<String, Object> settings) {
        Object environment = copyMap(copyMap(settings.get("plugins")).get("jedi")).get("environment");
        return environment instanceof String && !((String) environment).isBlank() ? environment : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyMap(Object value) {
        return value instanceof Map ? new HashMap<>((Map<String, Object>) value) : new HashMap<>();
    }

    static Map<String, Object> readSettings() throws IOException {
        String json;
        if (PythonUtility.SETTINGS.isFile()) {
            json = Files.readString(PythonUtility.SETTINGS.toPath());
        } else {
            try (InputStream input = PythonLspConfiguration.class.getResourceAsStream("settings.json")) {
                if (input == null) {
                    throw new IOException("Missing Python language server settings");
                }
                json = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        Map<String, Object> settings = GSON.fromJson(json, SETTINGS_TYPE);
        return settings == null ? Map.of() : settings;
    }

    private static final class PendingConfiguration {

        final Project project;
        final ServerReferences references;

        PendingConfiguration(Project project, ServerReferences references) {
            this.project = project;
            this.references = references;
        }
    }

    /** What the exit callback of a server's process holds: weak references only. */
    private static final class ServerReferences {

        final Reference<LanguageServerDescription> description;
        /** Set once NetBeans has initialized the server; guarded by SERVERS. */
        Reference<LSPBindings> bindings;

        ServerReferences(LanguageServerDescription description) {
            this.description = new WeakReference<>(description);
        }

        void forget() {
            LanguageServerDescription started = description.get();
            if (started != null) {
                PENDING.remove(started);
            }
            synchronized (SERVERS) {
                LSPBindings initialized = bindings == null ? null : bindings.get();
                if (initialized != null) {
                    SERVERS.remove(initialized);
                }
            }
        }
    }
}
