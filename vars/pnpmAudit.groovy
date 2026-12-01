#!/usr/bin/env groovy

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

import groovy.transform.Field

/**
 * State of the audit for the current run: {@code null} before any audit, then {@code 'RUNNING'} while a build runs it,
 * then {@code 'PASSED'} or {@code 'FAILED'}. The script instance is shared by all the builds (and parallel branches) of
 * the run.
 */
@Field def pnpmAuditState = null

/**
 * Run {@code pnpm audit} on every {@code pnpm-lock.yaml} of the workspace, once per run. The first build to call
 * this step runs the audit in a {@code pnpm audit} stage. The builds called while it runs wait for its result in a
 * {@code Wait for pnpm audit} stage, and the later builds reuse it. Node and pnpm are installed in the temporary
 * directory of the workspace with the frontend-maven-plugin, using the {@code node.version} and {@code pnpm.version}
 * properties and the frontend-maven-plugin version of the effective pom. A failing audit sends a mail and stops the pipeline.
 *
 * @param config the configuration map passed to the {@code xwikiBuild} step
 * @param javaMavenConfig the result of {@code configureJavaTool}
 * @param name a string representing the current build
 */
void call(config, javaMavenConfig, name = 'Default')
{
    // No pipeline step between the read and the write of the state, so that the CPS thread cannot switch to another
    // branch in between and let two builds run the audit.
    def firstCaller = pnpmAuditState == null
    if (firstCaller) {
        pnpmAuditState = 'RUNNING'
        try {
            stage('pnpm audit') {
                echoXWiki "Running the pnpm audit for build ${name}"
                runAudit(config, javaMavenConfig, name)
            }
        } catch (Throwable e) {
            // Release the builds waiting for the result, also when the audit is interrupted.
            if (pnpmAuditState == 'RUNNING') {
                pnpmAuditState = 'FAILED'
            }
            throw e
        }
    } else if (pnpmAuditState == 'RUNNING') {
        // Fail inside the stage so that it shows as failed.
        stage('Wait for pnpm audit') {
            waitUntil {
                pnpmAuditState != 'RUNNING'
            }
            failIfAuditFailed()
        }
    } else {
        failIfAuditFailed()
    }
}

private void failIfAuditFailed()
{
    if (pnpmAuditState == 'FAILED') {
        error "pnpm audit failed, see stage \"pnpm audit\""
    }
}

private void runAudit(config, javaMavenConfig, name)
{
    def lockFiles = findFiles(glob: '**/pnpm-lock.yaml', excludes: '**/node_modules/**,**/target/**')
    if (lockFiles.size() == 0) {
        pnpmAuditState = 'PASSED'
        echoXWiki "No pnpm-lock.yaml file found, skipping the pnpm audit"
        return
    }

    def plugin = 'com.github.eirslett:frontend-maven-plugin'
    def pomFile = config.pom ?: 'pom.xml'
    def installDirectory = "${pwd(tmp: true)}/pnpm-audit"
    def effectivePomFile = "${installDirectory}/effective-pom.xml"
    def auditPomFile = "${installDirectory}/pom.xml"
    def quotedPom = shellQuote(pomFile)
    def quotedAuditPom = shellQuote(auditPomFile)
    def quotedInstallDirectory = shellQuote(installDirectory)
    def mavenTool = config.mavenTool?.trim() ?: ''
    def failures = []
    try {
        // Note: withMaven is concatenating any passed "mavenOpts" with env.MAVEN_OPTS. Thus in order to fully
        // control the maven options used (the agent may define some that the selected Java rejects, e.g.
        // -XX:MaxPermSize on Java 17) we set MAVEN_OPTS to empty, only for the audit.
        withEnv(['MAVEN_OPTS=']) {
            withMaven(maven: mavenTool, jdk: javaMavenConfig.jdk, mavenOpts: javaMavenConfig.mavenOpts, options: [
                artifactsPublisher(disabled: true),
                dependenciesFingerprintPublisher(disabled: true),
                invokerPublisher(disabled: true),
                junitPublisher(disabled: true)
            ])
            {
                sh script: "mvn -f ${quotedPom} -N -q help:effective-pom -Doutput=${shellQuote(effectivePomFile)}"
                def effectivePom = readMavenPom file: effectivePomFile
                def nodeVersion = effectivePom.properties['node.version']
                def pnpmVersion = effectivePom.properties['pnpm.version']
                if (!nodeVersion || !pnpmVersion) {
                    failures.add("Cannot run the pnpm audit: the node.version [${nodeVersion}] and pnpm.version " +
                        "[${pnpmVersion}] properties must be defined in ${pomFile}")
                } else {
                    // The audit runs against a standalone pom since the plugin configuration of the project (working
                    // directory, install directory, skip) would override the arguments of the audit.
                    writeFile file: auditPomFile, text: auditPom(getPluginVersion(effectivePom))
                    echoXWiki "Installing Node [${nodeVersion}] and pnpm [${pnpmVersion}] in ${installDirectory}"
                    def installStatus = sh script: "mvn -f ${quotedAuditPom} -N --no-transfer-progress ${plugin}:" +
                        "install-node-and-pnpm -DinstallDirectory=${quotedInstallDirectory} " +
                        "-DnodeVersion=${nodeVersion} " +
                        "-DpnpmVersion=${pnpmVersion}", returnStatus: true
                    if (installStatus != 0) {
                        failures.add("Cannot run the pnpm audit: failed to install Node and pnpm (exit code " +
                            "${installStatus})")
                    } else {
                        // Note: don't use each() since it leads to unserializable exceptions
                        for (def lockFile in lockFiles) {
                            def directory = lockFile.path.contains('/') ?
                                lockFile.path.substring(0, lockFile.path.lastIndexOf('/')) : '.'
                            echoXWiki "Running pnpm audit for ${lockFile.path}"
                            def auditStatus = sh script: "mvn -f ${quotedAuditPom} -N --no-transfer-progress " +
                                "${plugin}:pnpm " +
                                "-DinstallDirectory=${quotedInstallDirectory} " +
                                "-DworkingDirectory=${shellQuote(pwd() + '/' + directory)} " +
                                "'-Dfrontend.pnpm.arguments=audit --audit-level=high'", returnStatus: true
                            if (auditStatus != 0) {
                                failures.add("pnpm audit failed for ${lockFile.path} (exit code ${auditStatus}), see " +
                                    "the audit output above")
                            }
                        }
                    }
                }
            }
        }
    } catch (InterruptedException e) {
        throw e
    } catch (Throwable e) {
        // Also catch the errors (such as NoSuchMethodError for a missing plugin step) to report them like any failure.
        failures.add("Cannot run the pnpm audit: ${e.message}")
    }

    if (failures.isEmpty()) {
        pnpmAuditState = 'PASSED'
        echoXWiki "pnpm audit passed for all the pnpm-lock.yaml files"
    } else {
        pnpmAuditState = 'FAILED'
        for (def failure in failures) {
            echoXWiki "ERROR: ${failure}"
        }
        currentBuild.result = 'FAILURE'
        if (!config.skipMail) {
            sendMail('ERROR', name)
        }
        error "pnpm audit failed: ${failures.join('; ')}"
    }
}

// Same as the webjar-node lifecycle: the version comes from the plugins or the pluginManagement of the project.
private def getPluginVersion(effectivePom)
{
    def candidates = (effectivePom.build?.plugins ?: []) + (effectivePom.build?.pluginManagement?.plugins ?: [])
    for (def candidate in candidates) {
        if (candidate.groupId == 'com.github.eirslett' && candidate.artifactId == 'frontend-maven-plugin'
            && candidate.version)
        {
            return candidate.version
        }
    }
    return null
}

private String auditPom(version)
{
    return '''<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>org.xwiki.jenkins</groupId>
  <artifactId>pnpm-audit</artifactId>
  <version>1.0</version>
  <packaging>pom</packaging>
  <build>
    <plugins>
      <plugin>
        <groupId>com.github.eirslett</groupId>
        <artifactId>frontend-maven-plugin</artifactId>
''' + (version ? "        <version>${version}</version>\n" : '') + '''      </plugin>
    </plugins>
  </build>
</project>
'''
}

// Single-quote a value for the shell: the paths come from the repository, which is not trusted.
private String shellQuote(value)
{
    return "'" + value.toString().replace("'", "'\\''") + "'"
}
