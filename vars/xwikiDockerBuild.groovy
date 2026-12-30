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

import com.cloudbees.groovy.cps.NonCPS

void call(boolean isParallel = true, body)
{
    def config = [:]
    body.resolveStrategy = Closure.DELEGATE_FIRST
    body.delegate = config
    body()

    echoXWiki "Configurations to execute: ${config.configurations}"
    echoXWiki "Modules to execute: ${config.modules}"

    // Mark build as a Docker build in the Jenkins UI to differentiate it from others "standard" builds
    def badgeText = 'Docker Build'
    def badgeFound = isBadgeFound(badgeText)
    if (!badgeFound) {
        manager.addInfoBadge(badgeText)
        manager.createSummary('green.gif').appendText("${badgeText}", false, false, false, 'green')
        saveCurrentBuildChanges()
    }

    // Start by building the test framework in case there have been recent changes not yet push to the Maven remote
    // repo.
    buildTestFramework(config)

    // Run docker tests on all modules for all supported configurations
    // Note: We don't rebuild the -pageobjects modules for performance reasons and because any commit in a -pageobjects
    // module will have triggered the main build (which rebuilds the -pageobjects modules). This could fail if the main
    // build fails before reaching the -pageobects with the changes but the likelihood is low and we consider that the
    // tradeoff is acceptable.
    def builds = [:]
    // Iterate over a copy of the configuration names rather than over the configuration map: iterating over a map in
    // CPS code keeps its current entry, which isn't serializable, in the program state (see
    // getTestConfigurationSystemProperties()), and the build closures below would also capture it.
    def configurationNames = new ArrayList(config.configurations.keySet())
    configurationNames.eachWithIndex() { configurationName, i ->
        // Use get() since the names are GStrings, which the subscript operator converts to Strings that aren't equal to
        // them, so it wouldn't find the configuration.
        def testConfig = config.configurations.get(configurationName)
        def configurationProperties = getTestConfigurationSystemProperties(testConfig)

        // Execute WCAG tests for the 1st configuration only (executing on several configurations would not result in
        // additional validations but would cost a lot more in time spent).
        // Note that we don't execute WCAG tests on the standard build (ie the non-environment tests build) since that
        // would mean executing the WCAG tests at each commit and they take too long to execute and would lengthen a
        // a lot the build. Running them on "docker-latest" means executing WCAG tests only once per day.
        if (i == 0 && config.type == 'docker-latest') {
            configurationProperties.add('-Dxwiki.test.ui.wcag=true')
        }

        def testConfigurationName = getTestConfigurationName(testConfig)
        // Group several modules per build so that they are executed on the same agent. This amortizes the cost of
        // acquiring an agent, checking out the sources and pulling Docker images over several modules, and lets Maven
        // reuse its local repository across the modules of a batch.
        config.modules.collate(config.batchSize ?: 4).eachWithIndex() { modulePaths, j ->
            def buildName =
                "${configurationName} - Docker tests #${j + 1} for ${getModuleNames(modulePaths).join(', ')}"
            echoXWiki "Build name: ${buildName}"
            def profiles = 'docker,legacy,integration-tests,snapshotModules,distribution,flavor-integration-tests'
            def additionalSystemProperties = [
                "-Dmaven.build.dir=target/${testConfigurationName}"
            ]
            additionalSystemProperties.addAll(getSystemProperties())
            // We pass --fail-at-end so that a failure while building one module doesn't prevent the other modules of the
            // batch from being built and tested (this is a no-op when there's a single module in the batch).
            builds[buildName] = {
                build(
                    name: buildName,
                    profiles: profiles,
                    properties: "${additionalSystemProperties.join(' ')} ${configurationProperties.join(' ')}",
                    mavenFlags: "--projects ${getDockerTestModulePaths(modulePaths).join(',')} -e -U --fail-at-end",
                    xvnc: false,
                    goals: 'clean verify',
                    skipMail: config.skipMail,
                    jobProperties: config.jobProperties,
                    label: config.label ?: 'docker',
                    // Keep builds for 30 days since we want to be able to see all builds if there are a lot at a given
                    // time, to be able to identify flickers, etc.
                    daysToKeepStr: isMasterBranch(env.BRANCH_NAME) ? '30' : null
                )
            }
        }
    }

    if (isParallel) {
        parallel builds
    } else {
        builds.each() { key, build ->
            build.call()
        }
    }

}

// Return the system properties passing the passed test configuration to the docker tests. This is @NonCPS since
// iterating over a map keeps its iterator and current entry, which aren't serializable, in the program state: if
// Jenkins saves that state meanwhile, for instance because another parallel branch is running, the build fails with a
// NotSerializableException.
// The properties which are not specific to the docker test framework are indicated with their complete name.
@NonCPS
private def getTestConfigurationSystemProperties(def testConfig)
{
    return testConfig.collect { key, value ->
        "-D${key.startsWith('xwiki.') ? '' : 'xwiki.test.ui.'}${key}=${value}".toString()
    }
}

private def getTestConfigurationName(def testConfig)
{
    def databasePart =
        "${testConfig.database}-${testConfig.databaseTag ?: 'default'}-${testConfig.jdbcVersion ?: 'default'}"
    def servletEnginePart = "${testConfig.servletEngine}-${testConfig.servletEngineTag ?: 'default'}"
    def browserPart = "${testConfig.browser}"
    // Don't add a blob store part if blob store is not specified to avoid having it in unsupported versions of XWiki.
    def blobStorePart = testConfig.blobStore ? "${testConfig.blobStore}-" : ''
    return "${databasePart}-${servletEnginePart}-${blobStorePart}${browserPart}"
}

private void buildTestFramework(config)
{
    build(
        name: 'Test Framework',
        profiles: 'docker,integration-tests',
        properties: "${getSystemProperties().join(' ')}",
        pom: 'xwiki-platform-core/xwiki-platform-test/pom.xml',
        xvnc: false,
        skipMail: config.skipMail,
        // Pass the job properties since each build sets the job properties, and they would be lost (e.g. the cron
        // trigger of the job) if this build failed, since the other builds wouldn't be executed.
        jobProperties: config.jobProperties,
        label: config.label ?: 'docker',
        daysToKeepStr: isMasterBranch(env.BRANCH_NAME) ? '30' : null
    )
}

private def getSystemProperties()
{
    return [
        '-Dxwiki.checkstyle.skip=true',
        '-Dxwiki.surefire.captureconsole.skip=true',
        '-Dxwiki.revapi.skip=true',
        '-Dxwiki.spoon.skip=true',
        '-Dxwiki.enforcer.skip=true'
    ]
}

// Return the last segment (the Maven module name) of each of the passed module paths, used to build short and readable
// build/step names.
private def getModuleNames(modulePaths)
{
    return modulePaths.collect { it.substring(it.lastIndexOf('/') + 1) }
}

// Return, for each passed top module path, the path of its Docker-based test module (the *-test-docker submodule) which
// is the module that's actually built and executed.
private def getDockerTestModulePaths(modulePaths)
{
    return modulePaths.collect {
        def moduleName = it.substring(it.lastIndexOf('/') + 1)
        "${it}/${moduleName}-test/${moduleName}-test-docker"
    }
}

private void build(map)
{
    node(map.label) {
        xwikiBuild(map.name) {
            // TODO: Remove once https://github.com/testcontainers/testcontainers-java/issues/4203 is fixed.
            mavenOpts = map.mavenOpts ?: '-Xmx3076m -Xms512m'
            // Javadoc execution is on by default but we don't need it for the docker tests.
            javadoc = false
            if (map.goals != null) {
                goals = map.goals
            }
            if (map.profiles != null) {
                profiles = map.profiles
            }
            if (map.properties != null) {
                properties = map.properties
            }
            if (map.pom != null) {
                pom = map.pom
            }
            if (map.mavenFlags != null) {
                mavenFlags = map.mavenFlags
            }
            if (map.skipCheckout != null) {
                skipCheckout = map.skipCheckout
            }
            if (map.xvnc != null) {
                xvnc = map.xvnc
            }
            if (map.skipMail != null) {
                skipMail = map.skipMail
            }
            // Avoid duplicate changelogs in the job execution UI page: the checkout of the job's Jenkinsfile already
            // records them.
            skipChangeLog = true
            if (map.jobProperties != null) {
                jobProperties = map.jobProperties
            }
            if (map.daysToKeepStr != null) {
                daysToKeepStr = map.daysToKeepStr
            }
        }
    }
}
