package org.netbeans.modules.python;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.services.LanguageServer;
import org.eclipse.lsp4j.services.WorkspaceService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.netbeans.api.project.Project;
import org.netbeans.modules.lsp.client.LSPBindings;
import org.netbeans.modules.lsp.client.LanguageServerProviderAccessor;
import org.netbeans.modules.lsp.client.spi.LanguageServerProvider.LanguageServerDescription;
import org.netbeans.modules.python.options.PythonPlatformManager;
import org.openide.filesystems.FileObject;
import org.openide.filesystems.FileUtil;
import org.openide.util.Lookup;

import static org.junit.Assert.*;

/** Issue #144: pylsp must complete with the project's interpreter. */
public class PythonLspConfigurationTest {

    /** Message lists of servers that behave as if they had exited. */
    private static final List<List<DidChangeConfigurationParams>> failing = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    /** Keeps this test's servers reachable, as NetBeans does while they are in use. */
    private final List<Object> servers = new ArrayList<>();
    /** Interpreters the replaced Jedi check was asked about, and the env_vars it got. */
    private final List<String> jediChecks = new CopyOnWriteArrayList<>();
    private final List<Map<?, ?>> jediEnvVars = new ArrayList<>();
    private BiPredicate<String, Map<?, ?>> realJediCheck;

    @Before
    public void replaceJediCheck() {
        // pylsp's Jedi is not available here; PythonLspInterpreterIntegrationTest uses the real check.
        realJediCheck = PythonLspConfiguration.jediCheck;
        PythonLspConfiguration.jediCheck = (interpreter, envVars) -> {
            jediChecks.add(interpreter);
            jediEnvVars.add(envVars);
            return !interpreter.contains("unsupported");
        };
    }

    @After
    public void restoreJediCheck() {
        PythonLspConfiguration.jediCheck = realJediCheck;
    }

    @Test
    public void configurationSetsTheInterpreterWithoutChangingTheGlobalSettings() {
        Map<String, Object> global = Map.of("auto_pop_completion", true,
                "plugins", Map.of("jedi", Map.of("extra_paths", List.of("shared sources")),
                        "jedi_completion", Map.of("enabled", true)));

        DidChangeConfigurationParams first = PythonLspConfiguration.configuration(global, "/first project/bin/python");
        DidChangeConfigurationParams second = PythonLspConfiguration.configuration(global, "C:\\second project\\python.exe");

        assertEquals("/first project/bin/python", jedi(first).get("environment"));
        assertEquals("C:\\second project\\python.exe", jedi(second).get("environment"));
        assertEquals(List.of("shared sources"), jedi(first).get("extra_paths"));
        assertEquals(Map.of("enabled", true), plugins(first).get("jedi_completion"));
        assertFalse(settings(first).containsKey("auto_pop_completion"));
        assertTrue(global.containsKey("auto_pop_completion"));
        assertFalse(((Map<?, ?>) ((Map<?, ?>) global.get("plugins")).get("jedi")).containsKey("environment"));
    }

    @Test
    public void withoutAnInterpreterTheSettingsAreSentAsBefore() {
        Map<String, Object> global = Map.of("plugins", Map.of("jedi", Map.of("environment", "/user choice/python")));
        assertEquals("/user choice/python", jedi(PythonLspConfiguration.configuration(global, null)).get("environment"));
        assertEquals(Map.of("pylsp", Map.of()), PythonLspConfiguration.configuration(Map.of(), null).getSettings());
    }

    @Test
    public void emptyEnvVarsOfTheDefaultSettingsAreNotSent() throws Exception {
        Map<String, Object> defaults = PythonLspConfiguration.readSettings();
        assertEquals("The bundled settings.json has \"env_vars\": {}", Map.of(),
                ((Map<?, ?>) ((Map<?, ?>) defaults.get("plugins")).get("jedi")).get("env_vars"));
        Map<String, Object> jedi = jedi(PythonLspConfiguration.configuration(defaults, "/project/bin/python"));
        assertFalse("Jedi would start the interpreter with no environment variables", jedi.containsKey("env_vars"));
        assertEquals(List.of("numpy"), jedi.get("auto_import_modules"));

        Map<String, Object> custom = Map.of("plugins", Map.of("jedi", Map.of("env_vars", Map.of("A", "1"))));
        assertEquals(Map.of("A", "1"), jedi(PythonLspConfiguration.configuration(custom, "/p/python")).get("env_vars"));
    }

    @Test
    public void projectInterpreterWinsOverTheSettingsAndDefault() throws Exception {
        String python = interpreterFile("selected café interpreter with spaces");
        withDefaultPlatform(interpreterFile("default"), () -> {
            Map<String, Object> userChoice = Map.of("plugins", Map.of("jedi", Map.of("environment", "/user/python")));
            assertEquals(python, PythonLspConfiguration.interpreter(project(python), userChoice));
            assertEquals(python, PythonLspConfiguration.interpreter(project(python), Map.of()));
        });
    }

    @Test
    public void withoutAProjectInterpreterTheSettingsThenTheDefaultPlatformAreUsed() throws Exception {
        String defaultPython = interpreterFile("default");
        withDefaultPlatform(defaultPython, () -> {
            Map<String, Object> userChoice = Map.of("plugins", Map.of("jedi", Map.of("environment", "/user/python")));
            assertNull("The environment in the settings is kept", PythonLspConfiguration.interpreter(project(""), userChoice));
            assertEquals(defaultPython, PythonLspConfiguration.interpreter(project(""), Map.of()));
            assertEquals("Files outside projects", defaultPython, PythonLspConfiguration.interpreter(null, Map.of()));
            Project withoutProperties = project("");
            withoutProperties.getProjectDirectory().getFileObject("nbproject/project.properties").delete();
            assertEquals(defaultPython, PythonLspConfiguration.interpreter(withoutProperties, Map.of()));
        });
    }

    @Test
    public void missingInterpreterIsNotSentBecauseJediWouldFailEveryRequest() throws Exception {
        String deleted = temporaryFolder.getRoot().toPath().resolve("deleted venv/bin/python").toString();
        withDefaultPlatform(deleted, () -> {
            assertNull(PythonLspConfiguration.interpreter(project(deleted), Map.of()));
            assertNull(PythonLspConfiguration.interpreter(project(""), Map.of()));
            assertNull("A folder is not an interpreter",
                    PythonLspConfiguration.interpreter(project(temporaryFolder.getRoot().toString()), Map.of()));
        });
    }

    @Test
    public void nonExecutableInterpreterIsNotSentBecauseJediCannotStartIt() throws Exception {
        String python = interpreterFile("not executable");
        File file = new File(python);
        Assume.assumeTrue("The file system has execute permissions",
                file.setExecutable(false, false) && !file.canExecute());
        withDefaultPlatform(python, () -> {
            assertNull(PythonLspConfiguration.interpreter(project(python), Map.of()));
            assertNull("Default platform", PythonLspConfiguration.interpreter(project(""), Map.of()));
        });
        assertTrue("Rejected before asking Jedi", jediChecks.isEmpty());
    }

    @Test
    public void interpreterThatJediCannotUseIsNotSent() throws Exception {
        String python = interpreterFile("unsupported Python 3.9");
        withDefaultPlatform(python, () -> {
            assertNull(PythonLspConfiguration.interpreter(project(python), Map.of()));
            assertNull("Default platform", PythonLspConfiguration.interpreter(project(""), Map.of()));
        });
        assertEquals(List.of(python, python), jediChecks);
    }

    @Test
    public void jediIsCheckedWithTheEnvVarsPylspWillUse() throws Exception {
        String python = interpreterFile("env vars");
        assertEquals(python, PythonLspConfiguration.interpreter(project(python), PythonLspConfiguration.readSettings()));
        Map<String, Object> custom = Map.of("plugins", Map.of("jedi", Map.of("env_vars", Map.of("A", "1"))));
        assertEquals(python, PythonLspConfiguration.interpreter(project(python), custom));
        assertEquals("The default empty env_vars are not sent, so pylsp uses its own environment",
                Arrays.asList(null, Map.of("A", "1")), jediEnvVars);
    }

    @Test
    public void nonAsciiInterpreterSavedByProjectPropertiesReachesTheServer() throws Exception {
        String python = interpreterFile("café 日本 environment");
        Project project = diskProject("projet été");
        // As the General panel saves the selected interpreter,
        Properties general = PythonUtility.getProperties(project, true);
        general.setProperty("nbproject.python_path", python);
        PythonUtility.storeProperties(project, general);
        // and another panel then saves its own setting.
        Properties run = PythonUtility.getProperties(project, true);
        run.setProperty("nbproject.run.params", "--naïve");
        PythonUtility.storeProperties(project, run);

        assertEquals(python, PythonLspConfiguration.projectInterpreter(project));
        assertEquals("--naïve", PythonUtility.getProperties(project, true).getProperty("nbproject.run.params"));
        List<DidChangeConfigurationParams> messages = new ArrayList<>();
        PythonLspConfiguration.configure(bindings(messages), project, Map.of());
        assertEquals(python, environment(messages.get(0)));
    }

    @Test
    public void projectPropertiesAreSavedInTheStandardEscapedFormat() throws Exception {
        Project project = diskProject("escaped");
        Properties properties = new Properties();
        properties.setProperty("nbproject.python_path", "/opt/café/bin/python");
        PythonUtility.storeProperties(project, properties);

        byte[] saved = Files.readAllBytes(PythonUtility.createProperties(project).toPath());
        String text = new String(saved, StandardCharsets.ISO_8859_1);
        assertTrue(text, text.chars().allMatch(c -> c < 0x80));
        assertTrue(text, text.contains("caf\\u00E9"));
        Properties earlierReader = new Properties();
        earlierReader.load(new ByteArrayInputStream(saved));
        assertEquals("Earlier versions read it too", "/opt/café/bin/python",
                earlierReader.getProperty("nbproject.python_path"));
    }

    @Test
    public void projectPropertiesSavedByEarlierVersionsAreRead() throws Exception {
        String python = "/opt/café/bin/python";
        String line = "nbproject.python_path=" + python + "\n";
        assertEquals("UTF-8, as FileWriter saved it on JDK 18 and later",
                python, projectInterpreter(line.getBytes(StandardCharsets.UTF_8)));
        assertEquals("Escaped, as NetBeans and this version save it", python,
                projectInterpreter("nbproject.python_path=/opt/caf\\u00e9/bin/python\n".getBytes(StandardCharsets.US_ASCII)));
        assertEquals("ISO-8859-1, as before", python, projectInterpreter(line.getBytes(StandardCharsets.ISO_8859_1)));
    }

    @Test
    public void serverStartingOnNewDefaultDoesNotHideTheChangeFromExistingServers() throws Exception {
        String first = interpreterFile("default A");
        String second = interpreterFile("default B");
        List<DidChangeConfigurationParams> existing = new ArrayList<>();
        List<DidChangeConfigurationParams> newcomer = new ArrayList<>();
        withDefaultPlatform(first, () -> start(project(""), existing));
        assertEquals(first, environment(last(existing)));

        // Model the order during the debounce delay without depending on wall-clock timing.
        // platforms.json already contains B when the new server starts, before the queued refresh runs.
        withDefaultPlatform(second, () -> {
            start(project(""), newcomer);
            assertEquals(second, environment(last(newcomer)));
            PythonLspConfiguration.platformsChanged();
            PythonLspConfiguration.waitForPendingUpdates();
            assertEquals(second, environment(last(existing)));
            assertEquals(second, environment(last(newcomer)));
        });
    }

    @Test
    public void changingTheDefaultPlatformReconfiguresTheServersThatUseIt() throws Exception {
        String first = interpreterFile("first default");
        String second = interpreterFile("second default");
        String own = interpreterFile("own");
        withPlatforms(List.of(first, second), first, () -> {
            List<DidChangeConfigurationParams> usingDefault = new ArrayList<>();
            List<DidChangeConfigurationParams> outsideProjects = new ArrayList<>();
            List<DidChangeConfigurationParams> usingOwn = new ArrayList<>();
            start(project(""), usingDefault);
            start(null, outsideProjects);
            start(project(own), usingOwn);
            assertEquals(first, environment(last(usingDefault)));

            platformAction("setSelected", second, "true"); // Make Default
            PythonLspConfiguration.waitForPendingUpdates();
            assertEquals(second, environment(last(usingDefault)));
            assertEquals(second, environment(last(outsideProjects)));
            assertEquals(own, environment(last(usingOwn)));

            int sent = usingDefault.size();
            PythonPlatformManager.setName(second, "renamed");
            PythonLspConfiguration.waitForPendingUpdates();
            assertEquals("Nothing is sent while the default stays the same", sent, usingDefault.size());

            platformAction("delete", second); // Remove the default
            PythonLspConfiguration.waitForPendingUpdates();
            String fallback = PythonUtility.getPlatformPythonExe(); // The first Python on the PATH, if any
            assertEquals(sent + 1, usingDefault.size());
            assertEquals(fallback.isBlank() ? null : fallback, environment(last(usingDefault)));
            assertEquals(own, environment(last(usingOwn)));
        });
    }

    @Test
    public void startedServerIsConfiguredOnceNetBeansHasInitializedIt() throws Exception {
        String python = interpreterFile("first");
        List<DidChangeConfigurationParams> messages = new ArrayList<>();
        LanguageServerDescription description = description();
        PythonLspConfiguration.serverStarted(project(python), description);
        PythonLspConfiguration.configurePendingServers();
        PythonLspConfiguration.waitForPendingUpdates();
        assertTrue("Nothing is sent before the server is initialized", messages.isEmpty());

        LanguageServerProviderAccessor.getINSTANCE().setBindings(description, bindings(messages));
        PythonLspConfiguration.configurePendingServers();
        PythonLspConfiguration.waitForPendingUpdates();
        assertEquals(1, messages.size());
        assertEquals(python, jedi(messages.get(0)).get("environment"));

        PythonLspConfiguration.configurePendingServers();
        PythonLspConfiguration.waitForPendingUpdates();
        assertEquals("Startup configuration is sent once", 1, messages.size());
    }

    @Test
    public void settingsAndInterpreterChangesKeepEachProjectsInterpreter() throws Exception {
        String firstPython = interpreterFile("first");
        String secondPython = interpreterFile("second");
        String updatedPython = interpreterFile("updated first");
        Project firstProject = project(firstPython);
        Project secondProject = project(secondPython);
        List<DidChangeConfigurationParams> firstMessages = new ArrayList<>();
        List<DidChangeConfigurationParams> secondMessages = new ArrayList<>();
        start(firstProject, firstMessages);
        start(secondProject, secondMessages);

        writeInterpreter(firstProject, updatedPython);
        PythonLspConfiguration.configureProject(firstProject);
        PythonLspConfiguration.waitForPendingUpdates();
        assertEquals(updatedPython, jedi(last(firstMessages)).get("environment"));
        assertEquals("Another project's server is not touched", 1, secondMessages.size());

        PythonLspConfiguration.configureRunningServers(Map.of("plugins",
                Map.of("jedi_completion", Map.of("enabled", false))));
        PythonLspConfiguration.waitForPendingUpdates();
        assertEquals(updatedPython, jedi(last(firstMessages)).get("environment"));
        assertEquals(secondPython, jedi(last(secondMessages)).get("environment"));
        assertEquals(Map.of("enabled", false), plugins(last(firstMessages)).get("jedi_completion"));

        List<DidChangeConfigurationParams> restartMessages = new ArrayList<>();
        start(firstProject, restartMessages);
        assertEquals("A restarted server gets the interpreter again",
                updatedPython, jedi(restartMessages.get(0)).get("environment"));
    }

    @Test
    public void serverThatHasExitedDoesNotStopTheOthersFromBeingConfigured() throws Exception {
        String python = interpreterFile("alive");
        List<DidChangeConfigurationParams> dead = new ArrayList<>();
        List<DidChangeConfigurationParams> alive = new ArrayList<>();
        start(project(python), dead);
        start(project(python), alive);
        dead.clear();
        alive.clear();
        failing.add(dead);
        try {
            PythonLspConfiguration.configureRunningServers(Map.of());
            PythonLspConfiguration.waitForPendingUpdates();
            PythonLspConfiguration.configureRunningServers(Map.of());
            PythonLspConfiguration.waitForPendingUpdates();
        } finally {
            failing.removeIf(list -> list == dead);
        }
        assertEquals(2, alive.size());
        assertEquals("The exited server is forgotten after its first failure", 1, dead.size());
    }

    @Test
    public void serverThatExitsAfterInitializationIsForgotten() throws Exception {
        Process process = process();
        LanguageServerDescription description = LanguageServerDescription.create(
                process.getInputStream(), process.getOutputStream(), process);
        Project project = project(interpreterFile("exits later"));
        List<DidChangeConfigurationParams> messages = new ArrayList<>();
        PythonLspConfiguration.serverStarted(project, description);
        LanguageServerProviderAccessor.getINSTANCE().setBindings(description, bindings(messages));
        PythonLspConfiguration.configurePendingServers();
        PythonLspConfiguration.waitForPendingUpdates();
        assertEquals(1, messages.size());
        process.destroy();
        PythonLspConfiguration.configureProject(project);
        PythonLspConfiguration.waitForPendingUpdates();
        assertEquals("An exited server gets no more settings", 1, messages.size());
    }

    @Test
    public void damagedPlatformListFallsBackToTheServersOwnEnvironment() throws Exception {
        Path platforms = PythonUtility.PLATFORMS.toPath();
        byte[] previous = Files.exists(platforms) ? Files.readAllBytes(platforms) : null;
        try {
            Files.createDirectories(platforms.getParent());
            Files.writeString(platforms, "[{\"cmd\": ");
            assertNull(PythonLspConfiguration.interpreter(project(""), Map.of()));
        } finally {
            if (previous == null) {
                Files.deleteIfExists(platforms);
            } else {
                Files.write(platforms, previous);
            }
        }
    }

    @Test
    public void serverThatExitsBeforeInitializationIsForgotten() throws Exception {
        Process process = process();
        LanguageServerDescription description = LanguageServerDescription.create(
                process.getInputStream(), process.getOutputStream(), process);
        PythonLspConfiguration.serverStarted(project(interpreterFile("exited")), description);
        process.destroy();
        List<DidChangeConfigurationParams> messages = new ArrayList<>();
        LanguageServerProviderAccessor.getINSTANCE().setBindings(description, bindings(messages));
        PythonLspConfiguration.configurePendingServers();
        PythonLspConfiguration.waitForPendingUpdates();
        assertTrue("A failed server must not receive startup configuration", messages.isEmpty());
    }

    @Test
    public void runningServerIsNotKeptReachableUntilItsProcessExits() throws Exception {
        // The JDK keeps the exit callbacks of a running process reachable; so does this test.
        Process process = process();
        LanguageServerDescription description = LanguageServerDescription.create(
                process.getInputStream(), process.getOutputStream(), process);
        Project project = project(interpreterFile("released"));
        List<DidChangeConfigurationParams> messages = new ArrayList<>();
        LSPBindings bindings = bindings(messages);
        PythonLspConfiguration.serverStarted(project, description);
        LanguageServerProviderAccessor.getINSTANCE().setBindings(description, bindings);
        PythonLspConfiguration.configurePendingServers();
        PythonLspConfiguration.waitForPendingUpdates();
        assertEquals(1, messages.size());

        Reference<LSPBindings> releasedBindings = new WeakReference<>(bindings);
        Reference<LanguageServerDescription> releasedDescription = new WeakReference<>(description);
        Reference<Project> releasedProject = new WeakReference<>(project);
        bindings = null;
        description = null;
        project = null;
        assertCollected("NetBeans can stop the idle server", releasedBindings);
        assertCollected("description", releasedDescription);
        assertCollected("project", releasedProject);
        assertTrue(process.isAlive());
    }

    private static void assertCollected(String message, Reference<?> reference) throws Exception {
        for (int i = 0; i < 100 && reference.get() != null; i++) {
            // Lets the server list drop entries whose bindings were collected.
            PythonLspConfiguration.configureRunningServers(Map.of());
            PythonLspConfiguration.waitForPendingUpdates();
            System.gc();
            Thread.sleep(10);
        }
        assertNull(message, reference.get());
    }

    private static Process process() {
        CompletableFuture<Process> exited = new CompletableFuture<>();
        return new Process() {
            @Override public InputStream getInputStream() { return InputStream.nullInputStream(); }
            @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
            @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
            @Override public int waitFor() { return 0; }
            @Override public int exitValue() { return 0; }
            @Override public boolean isAlive() { return !exited.isDone(); }
            @Override public void destroy() { exited.complete(this); }
            @Override public CompletableFuture<Process> onExit() { return exited; }
        };
    }

    private void start(Project project, List<DidChangeConfigurationParams> messages) throws Exception {
        LanguageServerDescription description = description();
        LSPBindings bindings = bindings(messages);
        servers.add(bindings);
        PythonLspConfiguration.serverStarted(project, description);
        LanguageServerProviderAccessor.getINSTANCE().setBindings(description, bindings);
        PythonLspConfiguration.configurePendingServers();
        PythonLspConfiguration.waitForPendingUpdates();
    }

    private interface Check {
        void run() throws Exception;
    }

    private static void withDefaultPlatform(String python, Check check) throws Exception {
        withPlatforms(List.of(python), python, check);
    }

    private static void withPlatforms(List<String> pythons, String defaultPython, Check check) throws Exception {
        Path platforms = PythonUtility.PLATFORMS.toPath();
        byte[] previous = Files.exists(platforms) ? Files.readAllBytes(platforms) : null;
        try {
            Files.createDirectories(platforms.getParent());
            JSONArray list = new JSONArray();
            for (String python : pythons) {
                list.put(new JSONObject(Map.of("cmd", python, "name", "Python", "version", "Python 3",
                        "state", String.valueOf(python.equals(defaultPython)))));
            }
            Files.writeString(platforms, list.toString());
            check.run();
        } finally {
            if (previous == null) {
                Files.deleteIfExists(platforms);
            } else {
                Files.write(platforms, previous);
            }
        }
    }

    /** Runs an action of the Python Platform options, as its buttons do. */
    private static void platformAction(String name, String... arguments) throws Exception {
        Class<?>[] types = new Class<?>[arguments.length];
        Arrays.fill(types, String.class);
        Method action = PythonPlatformManager.class.getDeclaredMethod(name, types);
        action.setAccessible(true);
        action.invoke(null, (Object[]) arguments);
    }

    private String interpreterFile(String name) throws Exception {
        File file = new File(temporaryFolder.newFolder(name, "bin"), "python");
        assertTrue(file.createNewFile());
        assertTrue(file.setExecutable(true));
        return file.getPath();
    }

    private Project diskProject(String name) throws Exception {
        FileObject directory = FileUtil.toFileObject(FileUtil.normalizeFile(temporaryFolder.newFolder(name)));
        return new Project() {
            @Override public FileObject getProjectDirectory() { return directory; }
            @Override public Lookup getLookup() { return Lookup.EMPTY; }
        };
    }

    private static String projectInterpreter(byte[] properties) throws Exception {
        Project project = project("");
        try (OutputStream output = project.getProjectDirectory()
                .getFileObject("nbproject/project.properties").getOutputStream()) {
            output.write(properties);
        }
        return PythonLspConfiguration.projectInterpreter(project);
    }

    private static Project project(String interpreter) throws Exception {
        FileObject directory = FileUtil.createMemoryFileSystem().getRoot().createFolder("project");
        Project project = new Project() {
            @Override public FileObject getProjectDirectory() { return directory; }
            @Override public Lookup getLookup() { return Lookup.EMPTY; }
        };
        writeInterpreter(project, interpreter);
        return project;
    }

    private static void writeInterpreter(Project project, String interpreter) throws Exception {
        Properties properties = new Properties();
        properties.setProperty("nbproject.python_path", interpreter);
        try (OutputStream output = FileUtil.createData(project.getProjectDirectory(),
                "nbproject/project.properties").getOutputStream()) {
            properties.store(output, null);
        }
    }

    private static LanguageServerDescription description() {
        return LanguageServerDescription.create(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), null);
    }

    /** LSPBindings has a private constructor: (server, result, process) on NetBeans 29, plus a LanguageIdResolver on 31. */
    private static LSPBindings bindings(List<DidChangeConfigurationParams> messages) throws Exception {
        WorkspaceService workspace = new WorkspaceService() {
            @Override public void didChangeConfiguration(DidChangeConfigurationParams params) {
                messages.add(params);
                if (failing.stream().anyMatch(list -> list == messages)) {
                    // As lsp4j does when the server's stream is closed.
                    throw new IllegalStateException("server exited");
                }
            }
            @Override public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) { }
        };
        LanguageServer server = (LanguageServer) Proxy.newProxyInstance(LanguageServer.class.getClassLoader(),
                new Class<?>[]{LanguageServer.class}, (proxy, method, args) ->
                        "getWorkspaceService".equals(method.getName()) ? workspace : null);
        for (Constructor<?> constructor : LSPBindings.class.getDeclaredConstructors()) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length >= 3 && types[0] == LanguageServer.class && types[1] == InitializeResult.class
                    && types[2] == Process.class) {
                Object[] arguments = new Object[types.length];
                arguments[0] = server;
                arguments[1] = new InitializeResult(new ServerCapabilities());
                constructor.setAccessible(true);
                return (LSPBindings) constructor.newInstance(arguments);
            }
        }
        throw new AssertionError(Arrays.toString(LSPBindings.class.getDeclaredConstructors()));
    }

    private static DidChangeConfigurationParams last(List<DidChangeConfigurationParams> messages) {
        return messages.get(messages.size() - 1);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> settings(DidChangeConfigurationParams params) {
        return (Map<String, Object>) ((Map<?, ?>) params.getSettings()).get("pylsp");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> plugins(DidChangeConfigurationParams params) {
        return (Map<String, Object>) settings(params).get("plugins");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> jedi(DidChangeConfigurationParams params) {
        return (Map<String, Object>) plugins(params).get("jedi");
    }

    private static Object environment(DidChangeConfigurationParams params) {
        Map<String, Object> plugins = plugins(params);
        Object jedi = plugins == null ? null : plugins.get("jedi");
        return jedi instanceof Map ? ((Map<?, ?>) jedi).get("environment") : null;
    }
}
