/*
 * SonarQube Text Plugin
 * Copyright (C) SonarSource Sàrl
 * mailto:info AT sonarsource DOT com
 *
 * You can redistribute and/or modify this program under the terms of
 * the Sonar Source-Available License Version 1, as published by SonarSource Sàrl.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the Sonar Source-Available License for more details.
 *
 * You should have received a copy of the Sonar Source-Available License
 * along with this program; if not, see https://sonarsource.com/license/ssal/
 */
plugins {
    id("org.sonarsource.cloud-native.code-style-conventions")
    id("org.sonarsource.cloud-native.artifactory-configuration")
    id("org.sonarsource.cloud-native.rule-api")
    id("org.sonarsource.text.sonarqube")
}

tasks.artifactoryPublish { skip = true }

val cliArtifacts = mapOf(
    "linux-x86-64" to "bin",
    "linux-arm64" to "bin",
    "macos-arm64" to "bin",
    "windows-x86-64" to "exe"
).map { (classifier, extension) -> "com.sonarsource.text:sonar-secrets:$extension:$classifier" }
    .joinToString(",")

artifactoryConfiguration {
    buildName = providers.environmentVariable("PROJECT").orElse("sonar-text")
    artifactsToPublish = "org.sonarsource.text:sonar-text-plugin:jar," + cliArtifacts
    artifactsToDownload = ""
    repoKeyEnv = "ARTIFACTORY_DEPLOY_REPO"
    usernameEnv = "ARTIFACTORY_DEPLOY_USERNAME"
    passwordEnv = "ARTIFACTORY_DEPLOY_ACCESS_TOKEN"
}

spotless {
    // Mainly used to define spotless configuration for the build-logic
    encoding(Charsets.UTF_8)
    java {
        target("/build-logic/text/src/**/*.java")
        targetExclude("**/templates/*.java")
    }
    kotlinGradle {
        target("*.gradle.kts", "build-logic/text/*.gradle.kts", "/build-logic/text/src/**/*.gradle.kts")
    }
    kotlin {
        ktlint().setEditorConfigPath("$rootDir/build-logic/common/.editorconfig")
        target("/build-logic/text/src/**/*.kt")
        licenseHeaderFile(rootProject.file("LICENSE_HEADER"))
    }
}

ruleApi {
    languageToSonarpediaDirectory = mapOf(
        "Secrets" to "sonar-text-plugin/sonarpedia-secrets",
        "Text" to "sonar-text-plugin/sonarpedia-text"
    )
}

// These modules have tests with OS conditions (for example @EnabledOnOs, @DisabledOnOs, @OnCaseSensitiveFileSystem
// and @OnCaseInsensitiveFileSystem), so their results differ per OS.
// The OS name is a task input to stop one OS from reusing a test result cached by another one.
// Add a module here when it gets an OS-specific test. Other modules keep sharing the cache between OSes.
// Modules that are not part of the build (the private ones in the public mirror) are skipped.
listOf(
    ":sonar-text-plugin",
    ":private:sonar-secrets-cli",
    ":private:sonar-text-developer-plugin"
).mapNotNull { findProject(it) }.forEach { module ->
    module.tasks.withType<Test>().matching { it.name == "test" }.configureEach {
        inputs.property("os.name", providers.systemProperty("os.name"))
    }
}

sonar {
    properties {
        property("sonar.projectName", "SonarText Enterprise")
        property("sonar.projectKey", System.getenv("SONAR_PROJECT_KEY"))
        property("sonar.organization", "sonarsource")
        // The secrets CLI's TLS fixtures hold throwaway keys generated for the mTLS tests; our own secrets analysis
        // rightly flags them, so they are kept out of the self-analysis instead of being marked false positive.
        property("sonar.exclusions", "**/build/**/*,private/sonar-secrets-cli/src/test/resources/ssl/**")
        property("sonar.links.ci", "https://cirrus-ci.com/github/SonarSource/sonar-text-enterprise")
        property("sonar.links.scm", "https://github.com/SonarSource/sonar-text-enterprise")
        property("sonar.links.issue", "https://jira.sonarsource.com/browse/SECRETS")

        (properties["sonar.sources"] as MutableCollection<String>).apply {
            add(gradle.includedBuild("build-logic-text").projectDir.resolve("src/main/java").toString())
            add(gradle.includedBuild("build-logic-text").projectDir.resolve("src/main/kotlin").toString())
        }
        property(
            "sonar.sca.exclusions",
            "private/its/benchmark/src/integrationTest/resources/sources/**," +
                "private/its/ruling/src/integrationTest/resources/sources/**," +
                "private/its/plugin/projects/**"
        )

        val binaries = properties["sonar.java.binaries"] as? MutableCollection<String> ?: mutableSetOf()
        properties["sonar.java.binaries"] = binaries.apply {
            add(gradle.includedBuild("build-logic-text").projectDir.resolve("build/classes/java/main").toString())
            add(gradle.includedBuild("build-logic-text").projectDir.resolve("build/classes/kotlin/main").toString())
        }
        val libraries = properties["sonar.java.libraries"] as? MutableCollection<String> ?: mutableSetOf()
        properties["sonar.java.libraries"] = libraries + buildscript.configurations.getByName("classpath")
        properties["sonar.coverage.jacoco.xmlReportPaths"] =
            gradle.includedBuild("build-logic-text").projectDir.resolve("build/reports/jacoco/test/jacocoTestReport.xml").toString()
    }
}
