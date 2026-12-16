/*
 * See the NOTICE file distributed with this work for additional
 * information regarding copyright ownership.
 *
 * This is free software; you can redistribute it and/or modify it
 * under the terms of the GNU Lesser General Public License as
 * published by the Free Software Foundation; either version 2.1 of
 * the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with this software; if not, write to the Free
 * Software Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA
 * 02110-1301 USA, or see the FSF site: http://www.fsf.org.
 */
package org.xwiki.jenkins.pipeline;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.lesfurets.jenkins.unit.BasePipelineTest;

import groovy.lang.Closure;
import groovy.lang.Script;

import static com.lesfurets.jenkins.unit.MethodSignature.method;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the {@code pnpmAudit} pipeline library step.
 *
 * @version $Id$
 */
class PnpmAuditTest extends BasePipelineTest
{
    private static final String PLUGIN = "com.github.eirslett:frontend-maven-plugin";

    private final List<String> shellCommands = new ArrayList<>();

    private final List<String> messages = new ArrayList<>();

    private final List<String> mails = new ArrayList<>();

    private final List<String> lockFiles = new ArrayList<>();

    private final Map<String, String> pomProperties = new HashMap<>();

    private final List<Map<String, String>> plugins = new ArrayList<>();

    private final List<Map<String, String>> managedPlugins = new ArrayList<>();

    private final Map<String, String> writtenFiles = new HashMap<>();

    private final Map<String, Integer> statuses = new HashMap<>();

    private final List<String> stages = new ArrayList<>();

    private final List<String> failedStages = new ArrayList<>();

    private final List<Map<?, ?>> catchErrorArguments = new ArrayList<>();

    private final List<String> mavenOptsSeenByMaven = new ArrayList<>();

    private final List<Object> mavenOptsPassedToMaven = new ArrayList<>();

    private final Map<String, Object> env = new HashMap<>();

    private Map<String, Object> currentBuild;

    private Script script;

    private String currentStage;

    private String caughtError;

    private CountDownLatch auditStarted = new CountDownLatch(1);

    @BeforeEach
    @Override
    public void setUp() throws Exception
    {
        super.setUp();
        this.shellCommands.clear();
        this.messages.clear();
        this.mails.clear();
        this.lockFiles.clear();
        this.statuses.clear();
        this.stages.clear();
        this.failedStages.clear();
        this.catchErrorArguments.clear();
        this.mavenOptsSeenByMaven.clear();
        this.mavenOptsPassedToMaven.clear();
        this.env.clear();
        getBinding().setVariable("env", this.env);
        this.script = null;
        this.currentStage = null;
        this.caughtError = null;
        this.pomProperties.clear();
        this.plugins.clear();
        this.managedPlugins.clear();
        this.writtenFiles.clear();
        this.pomProperties.put("node.version", "v24.21.0");
        this.pomProperties.put("pnpm.version", "11.28.4");
        this.currentBuild = new HashMap<>();
        this.currentBuild.put("result", "SUCCESS");
        getBinding().setVariable("currentBuild", this.currentBuild);

        getHelper().registerAllowedMethod(method("echoXWiki", String.class),
            (Object message) -> this.messages.add(String.valueOf(message)));
        getHelper().registerAllowedMethod(method("stage", String.class, Closure.class), new Closure<Void>(this)
        {
            public void doCall(String name, Closure<?> body) throws Exception
            {
                PnpmAuditTest.this.stages.add(name);
                PnpmAuditTest.this.currentStage = name;
                try {
                    body.call();
                } catch (Exception e) {
                    PnpmAuditTest.this.failedStages.add(name);
                    throw e;
                } finally {
                    PnpmAuditTest.this.currentStage = null;
                }
            }
        });
        getHelper().registerAllowedMethod(method("catchError", Map.class, Closure.class), new Closure<Void>(this)
        {
            public void doCall(Map<?, ?> arguments, Closure<?> body) throws Throwable
            {
                PnpmAuditTest.this.catchErrorArguments.add(new HashMap<>(arguments));
                try {
                    body.call();
                } catch (Throwable e) {
                    if (e instanceof InterruptedException && Boolean.FALSE.equals(arguments.get("catchInterruptions"))) {
                        throw e;
                    }
                    PnpmAuditTest.this.worsenBuildResult(String.valueOf(arguments.get("buildResult")));
                    if ("FAILURE".equals(arguments.get("stageResult"))) {
                        PnpmAuditTest.this.failedStages.add(PnpmAuditTest.this.currentStage);
                    }
                    PnpmAuditTest.this.caughtError = e.getMessage();
                }
            }
        });
        getHelper().registerAllowedMethod(method("pwd"), new Closure<String>(this)
        {
            public String doCall()
            {
                return "/ws";
            }
        });
        getHelper().registerAllowedMethod(method("pwd", Map.class), (Object arg) -> "/ws@tmp");
        getHelper().registerAllowedMethod(method("error", String.class), (Object message) -> {
            throw new IllegalStateException(String.valueOf(message));
        });
        getHelper().registerAllowedMethod(method("findFiles", Map.class), (Object arg) -> {
            List<Map<String, String>> foundFiles = new ArrayList<>();
            this.lockFiles.forEach(path -> foundFiles.add(Map.of("path", path)));
            return foundFiles;
        });
        // The default withEnv of the test helper doesn't restore the previous values like the real step does.
        getHelper().registerAllowedMethod(method("withEnv", List.class, Closure.class), new Closure<Void>(this)
        {
            public void doCall(List<String> variables, Closure<?> body)
            {
                Map<String, Object> previous = new HashMap<>(PnpmAuditTest.this.env);
                variables.forEach(variable -> PnpmAuditTest.this.env.put(variable.substring(0, variable.indexOf('=')),
                    variable.substring(variable.indexOf('=') + 1)));
                try {
                    body.call();
                } finally {
                    PnpmAuditTest.this.env.clear();
                    PnpmAuditTest.this.env.putAll(previous);
                }
            }
        });
        getHelper().registerAllowedMethod(method("withMaven", Map.class, Closure.class), new Closure<Void>(this)
        {
            public void doCall(Map<?, ?> arguments, Closure<?> body)
            {
                PnpmAuditTest.this.mavenOptsPassedToMaven.add(arguments.get("mavenOpts"));
                PnpmAuditTest.this.mavenOptsSeenByMaven.add(String.valueOf(PnpmAuditTest.this.env.get("MAVEN_OPTS")));
                body.call();
            }
        });
        for (String publisher : List.of("artifactsPublisher", "dependenciesFingerprintPublisher", "invokerPublisher",
            "junitPublisher")) {
            getHelper().registerAllowedMethod(method(publisher, Map.class), (Object arg) -> publisher);
        }
        getHelper().registerAllowedMethod(method("readMavenPom", Map.class), (Object arg) -> {
            Properties properties = new Properties();
            properties.putAll(this.pomProperties);
            return Map.of("properties", properties, "build",
                Map.of("plugins", this.plugins, "pluginManagement", Map.of("plugins", this.managedPlugins)));
        });
        getHelper().registerAllowedMethod(method("writeFile", Map.class), (Object arg) -> {
            Map<?, ?> parameters = (Map<?, ?>) arg;
            this.writtenFiles.put(String.valueOf(parameters.get("file")), String.valueOf(parameters.get("text")));
        });
        getHelper().registerAllowedMethod(method("sendMail", String.class, String.class), new Closure<Void>(this)
        {
            public void doCall(String status, String name)
            {
                PnpmAuditTest.this.mails.add(status + ":" + name);
            }
        });
        getHelper().registerAllowedMethod(method("sh", Map.class), (Object arg) -> {
            Map<?, ?> parameters = (Map<?, ?>) arg;
            String command = String.valueOf(parameters.get("script"));
            this.shellCommands.add(command);
            return this.statuses.entrySet().stream().filter(entry -> command.contains(entry.getKey()))
                .map(Map.Entry::getValue).findFirst().orElse(0);
        });
    }

    @Test
    void noLockFile()
    {
        pnpmAudit(new HashMap<>());

        assertTrue(this.shellCommands.isEmpty(), this.shellCommands.toString());
        assertEquals("SUCCESS", this.currentBuild.get("result"));
        assertTrue(this.mails.isEmpty());
    }

    @Test
    void oneLockFile()
    {
        this.lockFiles.add("pnpm-lock.yaml");

        pnpmAudit(new HashMap<>());

        assertEquals(3, this.shellCommands.size(), this.shellCommands.toString());
        assertEquals("mvn -f 'pom.xml' -N -q help:effective-pom -Doutput='/ws@tmp/pnpm-audit/effective-pom.xml'",
            this.shellCommands.get(0));
        assertEquals("mvn -f '/ws@tmp/pnpm-audit/pom.xml' -N --no-transfer-progress " + PLUGIN
            + ":install-node-and-pnpm -DinstallDirectory='/ws@tmp/pnpm-audit' -DnodeVersion=v24.21.0 "
            + "-DpnpmVersion=11.28.4", this.shellCommands.get(1));
        assertEquals("mvn -f '/ws@tmp/pnpm-audit/pom.xml' -N --no-transfer-progress " + PLUGIN + ":pnpm "
            + "-DinstallDirectory='/ws@tmp/pnpm-audit' -DworkingDirectory='/ws/.' "
            + "'-Dfrontend.pnpm.arguments=audit --audit-level=high'", this.shellCommands.get(2));
        assertEquals("SUCCESS", this.currentBuild.get("result"));
        assertTrue(this.mails.isEmpty());
    }

    @Test
    void agentMavenOptsAreNotInheritedByTheAudit()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.env.put("MAVEN_OPTS", "-XX:MaxPermSize=512m");

        pnpmAudit(new HashMap<>());

        assertEquals(List.of("-Xmx1920m"), this.mavenOptsPassedToMaven);
        assertEquals(List.of(""), this.mavenOptsSeenByMaven);
        assertEquals("-XX:MaxPermSize=512m", this.env.get("MAVEN_OPTS"));
        assertEquals("SUCCESS", this.currentBuild.get("result"));
    }

    @Test
    void mavenOptsAreNotSetOutsideTheAudit()
    {
        this.lockFiles.add("pnpm-lock.yaml");

        pnpmAudit(new HashMap<>());

        assertEquals(List.of(""), this.mavenOptsSeenByMaven);
        assertFalse(this.env.containsKey("MAVEN_OPTS"), this.env.toString());
    }

    @Test
    void severalLockFiles()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.lockFiles.add("module/sub/pnpm-lock.yaml");

        pnpmAudit(new HashMap<>());

        // The effective pom is read once, Node and pnpm are installed once, and each lockfile is audited from its own
        // directory.
        assertEquals(4, this.shellCommands.size(), this.shellCommands.toString());
        assertEquals(1, this.shellCommands.stream().filter(command -> command.contains(":install-node")).count());
        assertTrue(this.shellCommands.get(2).contains("-DworkingDirectory='/ws/.' "));
        assertTrue(this.shellCommands.get(3).contains("-DworkingDirectory='/ws/module/sub' "));
        assertEquals("SUCCESS", this.currentBuild.get("result"));
    }

    @Test
    void customPomFile()
    {
        this.lockFiles.add("pnpm-lock.yaml");

        Map<String, Object> config = new HashMap<>();
        config.put("pom", "other/pom.xml");
        pnpmAudit(config);

        // Only the project pom is read from the project, the audit itself runs on the generated pom.
        assertTrue(this.shellCommands.get(0).startsWith("mvn -f 'other/pom.xml' "), this.shellCommands.toString());
        assertTrue(this.shellCommands.stream().skip(1)
            .allMatch(command -> command.startsWith("mvn -f '/ws@tmp/pnpm-audit/pom.xml' ")),
            this.shellCommands.toString());
    }

    @Test
    void generatedPomHasThePluginVersionOfThePluginManagement()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.managedPlugins.add(Map.of("groupId", "org.other", "artifactId", "frontend-maven-plugin", "version", "9"));
        this.managedPlugins.add(frontendPlugin("2.0.2"));

        pnpmAudit(new HashMap<>());

        String pom = this.writtenFiles.get("/ws@tmp/pnpm-audit/pom.xml");
        assertTrue(pom.contains("<version>2.0.2</version>"), pom);
        assertFalse(pom.contains("<version>9</version>"), pom);
    }

    @Test
    void generatedPomHasThePluginVersionOfThePlugins()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.plugins.add(frontendPlugin("2.0.3"));
        this.managedPlugins.add(frontendPlugin("2.0.2"));

        pnpmAudit(new HashMap<>());

        String pom = this.writtenFiles.get("/ws@tmp/pnpm-audit/pom.xml");
        assertTrue(pom.contains("<version>2.0.3</version>"), pom);
        assertFalse(pom.contains("2.0.2"), pom);
    }

    @Test
    void generatedPomHasNoVersionWhenTheProjectDoesNotDeclareThePlugin()
    {
        this.lockFiles.add("pnpm-lock.yaml");

        pnpmAudit(new HashMap<>());

        String pom = this.writtenFiles.get("/ws@tmp/pnpm-audit/pom.xml");
        assertTrue(pom.contains("<artifactId>frontend-maven-plugin</artifactId>"), pom);
        assertFalse(pom.contains("<version>2"), pom);
        assertEquals(1, pom.split("<version>", -1).length - 1, pom);
    }

    @Test
    void projectPluginConfigurationDoesNotReachTheGeneratedPom()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        Map<String, String> configured = new HashMap<>(frontendPlugin("2.0.2"));
        configured.put("configuration", "<workingDirectory>${basedir}/src/test/node</workingDirectory>"
            + "<installDirectory>${project.build.directory}</installDirectory><skip>true</skip>");
        this.managedPlugins.add(configured);

        pnpmAudit(new HashMap<>());

        String pom = this.writtenFiles.get("/ws@tmp/pnpm-audit/pom.xml");
        assertFalse(pom.contains("configuration"), pom);
        assertFalse(pom.contains("workingDirectory"), pom);
        assertFalse(pom.contains("installDirectory"), pom);
        assertFalse(pom.contains("skip"), pom);
        assertTrue(this.shellCommands.stream().skip(1).noneMatch(command -> command.contains("'pom.xml'")),
            this.shellCommands.toString());
    }

    @Test
    void auditFailure()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.lockFiles.add("module/pnpm-lock.yaml");
        this.statuses.put("-DworkingDirectory='/ws/module' ", 1);

        pnpmAudit(new HashMap<>());

        // The other lockfile is still audited, and the pipeline goes on.
        assertEquals("pnpm audit failed: pnpm audit failed for module/pnpm-lock.yaml (exit code 1), see the audit "
            + "output above", this.caughtError);
        assertEquals(List.of("pnpm audit"), this.failedStages);
        assertEquals(4, this.shellCommands.size(), this.shellCommands.toString());
        assertEquals("FAILURE", this.currentBuild.get("result"));
        assertEquals(List.of("ERROR:Default"), this.mails);
        assertTrue(this.messages.contains("ERROR: pnpm audit failed for module/pnpm-lock.yaml (exit code 1), see the "
            + "audit output above"), this.messages.toString());
    }

    @Test
    void auditFailureIsCaughtWithTheExpectedArguments()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.statuses.put(":pnpm ", 1);

        pnpmAudit(new HashMap<>());

        assertEquals(List.of(Map.of("buildResult", "FAILURE", "stageResult", "FAILURE", "catchInterruptions", false)),
            this.catchErrorArguments);
    }

    @Test
    void auditFailureDoesNotLowerAnAbortedBuild()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.statuses.put(":pnpm ", 1);
        this.currentBuild.put("result", "ABORTED");

        pnpmAudit(new HashMap<>());

        assertEquals("ABORTED", this.currentBuild.get("result"));
    }

    @Test
    void auditFailureWithSkipMail()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.statuses.put(":pnpm ", 1);

        Map<String, Object> config = new HashMap<>();
        config.put("skipMail", true);
        pnpmAudit(config);

        assertEquals("FAILURE", this.currentBuild.get("result"));
        assertEquals(List.of("pnpm audit"), this.failedStages);
        assertTrue(this.mails.isEmpty());
    }

    @Test
    void installFailure()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.statuses.put(":install-node-and-pnpm ", 1);

        pnpmAudit(new HashMap<>());

        assertEquals(List.of("pnpm audit"), this.failedStages);
        assertEquals(2, this.shellCommands.size(), this.shellCommands.toString());
        assertEquals("FAILURE", this.currentBuild.get("result"));
        assertEquals(List.of("ERROR:Default"), this.mails);
    }

    @Test
    void missingVersionProperties()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.pomProperties.remove("pnpm.version");

        pnpmAudit(new HashMap<>());

        // No guessed version: nothing is installed or audited.
        assertTrue(this.shellCommands.stream().noneMatch(command -> command.contains(PLUGIN)),
            this.shellCommands.toString());
        assertEquals("FAILURE", this.currentBuild.get("result"));
        assertEquals(List.of("pnpm audit"), this.failedStages);
        assertEquals(List.of("ERROR:Default"), this.mails);
        assertTrue(this.messages.contains("ERROR: Cannot run the pnpm audit: the node.version [v24.21.0] and "
            + "pnpm.version [null] properties must be defined in pom.xml"), this.messages.toString());
    }

    @Test
    void errorDuringTheAuditIsReportedLikeAFailure()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        getHelper().registerAllowedMethod(method("withMaven", Map.class, Closure.class), new Closure<Void>(this)
        {
            public void doCall(Map<?, ?> arguments, Closure<?> body)
            {
                throw new NoSuchMethodError("No such DSL method 'invokerPublisher'");
            }
        });

        pnpmAudit(new HashMap<>());

        assertEquals("FAILURE", this.currentBuild.get("result"));
        assertEquals(List.of("pnpm audit"), this.failedStages);
        assertEquals(List.of("ERROR:Default"), this.mails);
        assertTrue(this.messages.contains("ERROR: Cannot run the pnpm audit: No such DSL method 'invokerPublisher'"),
            this.messages.toString());
    }

    @Test
    void auditStageNamedAfterTheBuild()
    {
        this.lockFiles.add("pnpm-lock.yaml");

        pnpmAudit(new HashMap<>(), "Main");

        assertEquals(List.of("pnpm audit"), this.stages);
        assertTrue(this.messages.contains("Running the pnpm audit for build Main"), this.messages.toString());
    }

    @Test
    void laterCallReusesTheCachedResult()
    {
        this.lockFiles.add("pnpm-lock.yaml");

        pnpmAudit(new HashMap<>(), "Main");
        int commands = this.shellCommands.size();
        pnpmAudit(new HashMap<>(), "Distribution");

        assertEquals(commands, this.shellCommands.size(), this.shellCommands.toString());
        assertEquals(List.of("pnpm audit"), this.stages);
        assertEquals("SUCCESS", this.currentBuild.get("result"));
    }

    @Test
    void laterCallWithoutLockFileReusesTheCachedResult()
    {
        pnpmAudit(new HashMap<>(), "Main");
        this.lockFiles.add("pnpm-lock.yaml");
        pnpmAudit(new HashMap<>(), "Distribution");

        assertTrue(this.shellCommands.isEmpty(), this.shellCommands.toString());
    }

    @Test
    void laterCallAfterFailureDoesNotRerunTheAudit()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        this.statuses.put(":pnpm ", 1);
        pnpmAudit(new HashMap<>(), "Main");
        int commands = this.shellCommands.size();

        pnpmAudit(new HashMap<>(), "Distribution");

        assertEquals(commands, this.shellCommands.size());
        assertEquals(List.of("pnpm audit"), this.stages);
        assertEquals(List.of("pnpm audit"), this.failedStages);
        assertEquals(List.of("ERROR:Main"), this.mails);
        assertEquals("FAILURE", this.currentBuild.get("result"));
    }

    @Test
    void concurrentCallReturnsImmediatelyWithoutRunningTheAudit() throws Exception
    {
        this.lockFiles.add("pnpm-lock.yaml");
        CountDownLatch release = blockTheAudit();

        Future<?> first = startInBackground("Main");
        assertTrue(this.auditStarted.await(10, TimeUnit.SECONDS));
        pnpmAudit(new HashMap<>(), "Distribution");
        assertFalse(first.isDone());
        release.countDown();
        first.get(10, TimeUnit.SECONDS);

        assertEquals(1, this.shellCommands.stream().filter(command -> command.contains(":pnpm ")).count(),
            this.shellCommands.toString());
        assertEquals(List.of("pnpm audit"), this.stages);
        assertTrue(this.failedStages.isEmpty(), this.failedStages.toString());
        assertTrue(this.mails.isEmpty());
        assertEquals("SUCCESS", this.currentBuild.get("result"));
    }

    @Test
    void interruptedFirstCallPropagatesAndLaterCallsDoNothing()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        getHelper().registerAllowedMethod(method("sh", Map.class), new Closure<Object>(this)
        {
            public Object doCall(Map<?, ?> parameters) throws InterruptedException
            {
                String command = String.valueOf(parameters.get("script"));
                PnpmAuditTest.this.shellCommands.add(command);
                if (command.contains(":pnpm ")) {
                    throw new FlowInterruptedException("The build was aborted");
                }
                return 0;
            }
        });

        Throwable error = assertThrows(Throwable.class, () -> pnpmAudit(new HashMap<>(), "Main"));

        assertEquals("The build was aborted", rootCause(error).getMessage());
        assertTrue(rootCause(error) instanceof InterruptedException, error.toString());
        // An interruption is not an audit result worth a mail.
        assertTrue(this.mails.isEmpty());
        assertNull(this.caughtError);
        assertEquals("SUCCESS", this.currentBuild.get("result"));
        int commands = this.shellCommands.size();

        pnpmAudit(new HashMap<>(), "Later");

        assertEquals(commands, this.shellCommands.size(), this.shellCommands.toString());
        assertEquals(List.of("pnpm audit"), this.stages);
    }

    @Test
    void callsFromDifferentScriptInstancesRunTheAuditOnce()
    {
        this.lockFiles.add("pnpm-lock.yaml");
        // Jenkins creates one instance of the step per calling script: the Jenkinsfile and xwikiITBuild each get one.
        Script fromJenkinsfile = loadScript("vars/pnpmAudit.groovy");
        Script fromXWikiITBuild = loadScript("vars/pnpmAudit.groovy");

        callAudit(fromJenkinsfile, "Main");
        callAudit(fromXWikiITBuild, "IT");

        assertEquals(1, this.shellCommands.stream().filter(command -> command.contains(":pnpm ")).count(),
            this.shellCommands.toString());
        assertEquals(List.of("pnpm audit"), this.stages);
    }

    private void worsenBuildResult(String result)
    {
        List<String> order = List.of("SUCCESS", "UNSTABLE", "FAILURE", "ABORTED");
        if (order.indexOf(result) > order.indexOf((String) this.currentBuild.get("result"))) {
            this.currentBuild.put("result", result);
        }
    }

    private CountDownLatch blockTheAudit()
    {
        CountDownLatch release = new CountDownLatch(1);
        this.auditStarted = new CountDownLatch(1);
        getHelper().registerAllowedMethod(method("sh", Map.class), (Object arg) -> {
            Map<?, ?> parameters = (Map<?, ?>) arg;
            String command = String.valueOf(parameters.get("script"));
            this.shellCommands.add(command);
            if (command.contains(":pnpm ")) {
                this.auditStarted.countDown();
                awaitQuietly(release);
            }
            return 0;
        });
        // Load the script before starting the threads.
        loadAuditScript();
        return release;
    }

    /** Stand-in for the {@code FlowInterruptedException} of the workflow API, which is an InterruptedException. */
    private static class FlowInterruptedException extends InterruptedException
    {
        FlowInterruptedException(String message)
        {
            super(message);
        }
    }

    private static Map<String, String> frontendPlugin(String version)
    {
        return Map.of("groupId", "com.github.eirslett", "artifactId", "frontend-maven-plugin", "version", version);
    }

    private static Throwable rootCause(Throwable error)
    {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

    private static void awaitQuietly(CountDownLatch latch)
    {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Future<?> startInBackground(String name)
    {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            return executor.submit(() -> pnpmAudit(new HashMap<>(), name));
        } finally {
            executor.shutdown();
        }
    }

    private Script loadAuditScript()
    {
        if (this.script == null) {
            this.script = loadScript("vars/pnpmAudit.groovy");
        }
        return this.script;
    }

    private void pnpmAudit(Map<String, Object> config)
    {
        pnpmAudit(config, "Default");
    }

    private void pnpmAudit(Map<String, Object> config, String name)
    {
        callAudit(loadAuditScript(), config, name);
    }

    private void callAudit(Script audit, String name)
    {
        callAudit(audit, new HashMap<>(), name);
    }

    private void callAudit(Script audit, Map<String, Object> config, String name)
    {
        Map<String, Object> javaMavenConfig = new HashMap<>();
        javaMavenConfig.put("jdk", "java21");
        javaMavenConfig.put("mavenOpts", "-Xmx1920m");
        audit.invokeMethod("call", new Object[] { config, javaMavenConfig, name });
    }
}
