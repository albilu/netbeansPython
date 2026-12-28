package org.netbeans.modules.python;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import org.eclipse.lsp4j.ClientCapabilities;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.netbeans.api.project.Project;
import org.openide.filesystems.FileObject;
import org.openide.filesystems.FileUtil;
import org.openide.util.Lookup;

import static org.junit.Assert.*;

/**
 * Issue #144 with a real pylsp. Run with
 * -Dpython.lsp.test.executable=/absolute/path/to/python-with-pylsp.
 */
public class PythonLspInterpreterIntegrationTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void sharedServerCompletesLibraryInstalledOnlyInSelectedProjectEnvironment() throws Exception {
        String serverPython = serverPython();
        Path root = temporaryFolder.newFolder("projet café with spaces").toPath();
        Path environment = root.resolve("project environment");
        run(serverPython, "-m", "venv", "--without-pip", environment.toString());
        String projectPython = environment.resolve(System.getProperty("os.name").startsWith("Windows")
                ? "Scripts/python.exe" : "bin/python").toString();
        Path packages = Path.of(run(projectPython, "-c", "import sysconfig; print(sysconfig.get_path('purelib'))").strip());
        Files.createDirectories(packages);
        Files.writeString(packages.resolve("nb_project_only_library.py"), "project_only_symbol = 42\n");
        assertEquals("None", run(projectPython, "-c", "import importlib.util; print(importlib.util.find_spec('pylsp'))").strip());
        assertEquals("None", run(serverPython, "-c", "import importlib.util; print(importlib.util.find_spec('nb_project_only_library'))").strip());
        // Selected as Project Properties saves it, then read and checked as the plugin does.
        FileObject directory = FileUtil.toFileObject(FileUtil.normalizeFile(root.toFile()));
        Project project = new Project() {
            @Override public FileObject getProjectDirectory() { return directory; }
            @Override public Lookup getLookup() { return Lookup.EMPTY; }
        };
        Properties properties = PythonUtility.getProperties(project, true);
        properties.setProperty("nbproject.python_path", projectPython);
        PythonUtility.storeProperties(project, properties);
        BiPredicate<String, Map<?, ?>> previousCheck = PythonLspConfiguration.jediCheck;
        PythonLspConfiguration.jediCheck = (interpreter, envVars) ->
                PythonLspConfiguration.jediAccepts(serverPython, interpreter, envVars, 30, TimeUnit.SECONDS);
        String selected;
        try {
            selected = PythonLspConfiguration.interpreter(project, PythonLspConfiguration.readSettings());
        } finally {
            PythonLspConfiguration.jediCheck = previousCheck;
        }
        assertEquals(projectPython, selected);

        Process process = new ProcessBuilder(serverPython, "-m", "pylsp")
                .directory(root.toFile()).redirectError(root.resolve("pylsp.log").toFile()).start();
        Future<Void> listening = null;
        LanguageServer server = null;
        try {
            LanguageClient client = (LanguageClient) Proxy.newProxyInstance(LanguageClient.class.getClassLoader(),
                    new Class<?>[]{LanguageClient.class}, (proxy, method, args) ->
                            CompletableFuture.class.isAssignableFrom(method.getReturnType())
                                    ? CompletableFuture.completedFuture(null) : null);
            Launcher<LanguageServer> launcher = LSPLauncher.createClientLauncher(client,
                    process.getInputStream(), process.getOutputStream());
            listening = launcher.startListening();
            server = launcher.getRemoteProxy();
            InitializeParams initialize = new InitializeParams();
            initialize.setRootUri(root.toUri().toString());
            initialize.setCapabilities(new ClientCapabilities());
            server.initialize(initialize).get(30, TimeUnit.SECONDS);
            server.initialized(new InitializedParams());
            String source = "import nb_project_only_library\nnb_project_only_library.project_";
            String uri = root.resolve("lesson.py").toUri().toString();
            server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                    new TextDocumentItem(uri, "python", 1, source)));
            CompletionParams completion = new CompletionParams(new TextDocumentIdentifier(uri),
                    new Position(1, "nb_project_only_library.project_".length()));

            Map<String, Object> defaults = PythonLspConfiguration.readSettings();
            server.getWorkspaceService().didChangeConfiguration(PythonLspConfiguration.configuration(defaults, null));
            assertFalse("Without the interpreter the server reproduces issue #144",
                    labels(server, completion).contains("project_only_symbol"));
            server.getWorkspaceService().didChangeConfiguration(
                    PythonLspConfiguration.configuration(defaults, selected));
            assertTrue("Completion must find the selected interpreter's installed module",
                    labels(server, completion).contains("project_only_symbol"));

            server.getWorkspaceService().didChangeConfiguration(
                    PythonLspConfiguration.configuration(defaults, serverPython));
            assertFalse("Switching interpreters must stop using the previous environment",
                    labels(server, completion).contains("project_only_symbol"));
        } finally {
            if (server != null && process.isAlive()) {
                try {
                    server.shutdown().get(5, TimeUnit.SECONDS);
                    server.exit();
                } catch (Exception ignored) {
                    // The process is still terminated below if startup or a request failed.
                }
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            if (listening != null) {
                listening.cancel(true);
            }
        }
    }

    @Test
    public void onlyInterpretersThatJediCanStartAreAccepted() throws Exception {
        String serverPython = serverPython();
        assertTrue(PythonLspConfiguration.jediAccepts(serverPython, serverPython, null, 30, TimeUnit.SECONDS));
        assertFalse("Checked with the env_vars that pylsp would use", PythonLspConfiguration.jediAccepts(
                serverPython, serverPython, Map.of("PYTHONHOME", "/nonexistent"), 30, TimeUnit.SECONDS));
        Assume.assumeFalse("Uses shell scripts", System.getProperty("os.name").startsWith("Windows"));

        Path copy = temporaryFolder.getRoot().toPath().resolve("python without execute permission");
        Files.copy(Path.of(serverPython).toRealPath(), copy);
        assertTrue(copy.toFile().setExecutable(false, false));
        assertFalse("Not executable", PythonLspConfiguration.jediAccepts(serverPython, copy.toString(), null, 30, TimeUnit.SECONDS));

        Path notPython = script("not python", "exit 0");
        assertFalse("Not Python", PythonLspConfiguration.jediAccepts(serverPython, notPython.toString(), null, 30, TimeUnit.SECONDS));

        Path pid = temporaryFolder.getRoot().toPath().resolve("hanging.pid");
        Path hanging = script("hanging python", "echo $$ > '" + pid + "'\nexec sleep 60");
        long start = System.nanoTime();
        assertFalse("Hangs", PythonLspConfiguration.jediAccepts(serverPython, hanging.toString(), null, 3, TimeUnit.SECONDS));
        assertTrue("Gave up after the timeout", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(20));
        ProcessHandle interpreter = ProcessHandle.of(Long.parseLong(Files.readString(pid).strip())).orElse(null);
        for (int i = 0; i < 50 && interpreter != null && interpreter.isAlive(); i++) {
            Thread.sleep(100);
        }
        assertFalse("The interpreter that did not answer is stopped", interpreter != null && interpreter.isAlive());
    }

    private static String serverPython() {
        String serverPython = System.getProperty("python.lsp.test.executable");
        Assume.assumeTrue("Set python.lsp.test.executable to run the real pylsp integration test",
                serverPython != null && !serverPython.isBlank());
        return serverPython;
    }

    private Path script(String name, String body) throws Exception {
        Path script = temporaryFolder.getRoot().toPath().resolve(name);
        Files.writeString(script, "#!/bin/sh\n" + body + "\n");
        assertTrue(script.toFile().setExecutable(true));
        return script;
    }

    private List<String> labels(LanguageServer server, CompletionParams params) throws Exception {
        var result = server.getTextDocumentService().completion(params).get(30, TimeUnit.SECONDS);
        List<CompletionItem> items = result.isLeft() ? result.getLeft() : result.getRight().getItems();
        List<String> labels = new ArrayList<>();
        for (CompletionItem item : items) {
            labels.add(item.getLabel());
        }
        return labels;
    }

    private String run(String... command) throws Exception {
        Path output = temporaryFolder.newFile().toPath();
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue("Python command timed out", process.waitFor(30, TimeUnit.SECONDS));
            String text = Files.readString(output, StandardCharsets.UTF_8);
            assertEquals(text, 0, process.exitValue());
            return text;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
