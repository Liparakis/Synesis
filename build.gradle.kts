import java.net.URLDecoder

plugins {
    base
}

val repositoryRoot = rootProject.layout.projectDirectory.asFile
val maintainedMarkdownRoots = listOf(
        rootProject.layout.projectDirectory.file("README.md").asFile,
        rootProject.layout.projectDirectory.file("AGENTS.md").asFile,
        rootProject.layout.projectDirectory.file("CONTRIBUTING.md").asFile,
        rootProject.layout.projectDirectory.file("SECURITY.md").asFile,
        rootProject.layout.projectDirectory.file("CODE_OF_CONDUCT.md").asFile,
        rootProject.layout.projectDirectory.file("THIRD_PARTY_NOTICES.md").asFile,
        rootProject.layout.projectDirectory.dir("docs/getting-started").asFile,
        rootProject.layout.projectDirectory.dir("docs/providers").asFile,
        rootProject.layout.projectDirectory.dir("docs/architecture").asFile,
        rootProject.layout.projectDirectory.dir("docs/operations").asFile,
        rootProject.layout.projectDirectory.dir("docs/development").asFile,
        rootProject.layout.projectDirectory.dir("docs/installation").asFile,
        rootProject.layout.projectDirectory.dir("docs/integration").asFile,
        rootProject.layout.projectDirectory.dir("docs/cli").asFile,
        rootProject.layout.projectDirectory.dir("docs/diagnostics").asFile,
        rootProject.layout.projectDirectory.dir("docs/security").asFile
).filter { it.exists() }

abstract class RepositoryHygieneTask : DefaultTask() {
    @get:Internal
    abstract val repositoryRoot: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val markdownFiles: ConfigurableFileCollection

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val scriptsDirectory: DirectoryProperty

    @TaskAction
    fun check() {
        val repoRoot = repositoryRoot.get().asFile
        val files = markdownFiles.files.sortedBy { it.relativeTo(repoRoot).path }
        require(files.isNotEmpty()) { "No maintained Markdown files found" }
        val failures = mutableListOf<String>()
        val linkPattern = Regex("\\[[^]]*]\\(([^)]+)\\)")
        val scriptPattern = Regex("(?:scripts|install)/[A-Za-z0-9._/-]+\\.(?:ps1|cmd|bat|sh)")
        val countPattern = Regex("(?i)\\b(\\d+)\\s*[- ]?tools?\\b")
        val staleProviderPattern =
                Regex("(?i)synesis\\s+provider\\s+(?:install|status|uninstall|migrate)\\s+claude-code\\b")
        files.forEach { file ->
            val relative = file.relativeTo(repoRoot).invariantSeparatorsPath
            val text = file.readText()
            text.lineSequence().forEachIndexed { index, line ->
                if (line.endsWith(" ") || line.endsWith("\t")) failures += "$relative:${index + 1}: trailing whitespace"
                if (Regex("(?i)(?:[A-Z]:[\\\\/](?:Users|home)|/(?:Users|home)/|file://)").containsMatchIn(line)) {
                    failures += "$relative:${index + 1}: machine-specific absolute path"
                }
            }
            linkPattern.findAll(text).forEach { match ->
                val raw = match.groupValues[1].trim().substringBefore(" ").substringBefore("\"")
                if (raw.isBlank() || raw.startsWith("#") || raw.startsWith("http://") || raw.startsWith("https://") || raw.startsWith(
                                "mailto:"
                        )
                ) return@forEach
                val target = URLDecoder.decode(raw, Charsets.UTF_8)
                val resolved = file.parentFile.resolve(target).normalize()
                if (!resolved.exists()) failures += "$relative: missing Markdown target $raw"
            }

            scriptPattern.findAll(text).forEach { match ->
                val script = repoRoot.resolve(match.value.replace('/', File.separatorChar))
                if (!script.isFile) failures += "$relative: missing script ${match.value}"
            }

            if (staleProviderPattern.containsMatchIn(text)) failures += "$relative: canonical provider command uses claude-code"
            countPattern.findAll(text).forEach { match ->
                if (match.groupValues[1] != "11") failures += "$relative: MCP tool count is ${match.groupValues[1]}, expected 11"
            }
        }
        val scripts = scriptsDirectory.get().asFile.listFiles()
                ?.filter { it.isFile && it.extension in setOf("ps1", "cmd", "bat", "sh") }
                ?.map { it.nameWithoutExtension.lowercase() } ?: emptyList()

        val duplicateNames =
                scripts.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.filterNot { it == "install" }

        if (duplicateNames.isNotEmpty()) {
            failures += "duplicate active script entrypoints: ${duplicateNames.joinToString()}"
        }

        require(failures.isEmpty()) { "Repository hygiene failures:\n${failures.joinToString("\n")}" }
        logger.lifecycle("Repository hygiene: ${files.size} maintained Markdown files checked; script references and tool-count claims are valid.")
    }
}

tasks.named("clean") {
    dependsOn(":link:clean")
    dependsOn(":cli:clean")
    dependsOn(":project-record:clean")
    dependsOn(":workspace:clean")
    dependsOn(":coordination:clean")
    dependsOn(":mcp:clean")
    dependsOn(":mcp-contract:clean")
    dependsOn(":web-ui:clean")
}

tasks.named("check") {
    dependsOn(":link:check")
    dependsOn(":cli:check")
    dependsOn(":project-record:check")
    dependsOn(":workspace:check")
    dependsOn(":coordination:check")
    dependsOn(":mcp:check")
    dependsOn(":mcp-contract:check")
    dependsOn(":web-ui:check")
    dependsOn("repositoryHygieneCheck")
}

tasks.register<RepositoryHygieneTask>("repositoryHygieneCheck") {
    group = "verification"
    description = "Checks maintained Markdown links, paths, provider names, scripts, and MCP claims."
    repositoryRoot.set(layout.projectDirectory)
    markdownFiles.from(maintainedMarkdownRoots.map { root ->
        if (root.isDirectory) fileTree(root) { include("**/*.md") } else root
    })
    scriptsDirectory.set(layout.projectDirectory.dir("scripts"))
}

// Tests initialize real projects, provider sessions, and worktrees. Point every
// per-user state root at a disposable directory so a suite run can never fill
// the developer's known-project registry or leave workspaces in their profile.
// The directory lives under the system temporary directory rather than the build
// directory because Synesis state is by contract outside the project it serves,
// and tests assert that.
subprojects {
    tasks.withType<Test>().configureEach {
        val stateRoot = providers.gradleProperty("synesisTestState").orNull?.takeIf { it.isNotBlank() }
                ?: File(System.getProperty("java.io.tmpdir"), "synesis-test-state").absolutePath
        // Canonical, because a Windows temporary directory is often spelled with an 8.3 short
        // name; containment checks resolve real paths and would see the state root as an escape.
        val testState = File(stateRoot, project.name).canonicalFile
        val testHome = testState.resolve("home")
        val testLocalAppData = testState.resolve("local")
        environment("USERPROFILE", testHome.absolutePath)
        environment("HOME", testHome.absolutePath)
        environment("LOCALAPPDATA", testLocalAppData.absolutePath)
        environment("APPDATA", testHome.resolve("AppData/Roaming").absolutePath)
        environment("XDG_STATE_HOME", testHome.resolve(".local/state").absolutePath)
        environment("XDG_DATA_HOME", testHome.resolve(".local/share").absolutePath)
        systemProperty("user.home", testHome.absolutePath)
        // Tests run ordinary commands in temporary folders; the sandbox has its own adversarial tests that pass a real
        // sandbox explicitly. A JVM option is not something a sandboxed command can set for the server (ADR-0104).
        systemProperty("synesis.sandbox.unconfinedForTests", "true")
        // Tests, and the CLI processes they start, must not ask a public STUN server.
        environment("SYNESIS_STUN_SERVER", "off")
        doFirst {
            // Git leaves its object files read-only, and Windows refuses to delete a read-only
            // file, so File.deleteRecursively would give up silently on a Git repository.
            testState.walkBottomUp().forEach {
                it.setWritable(true)
                check(it.delete() || !it.exists()) { "Unable to delete isolated test state: $it" }
            }
            check(testHome.mkdirs() && testLocalAppData.mkdirs()) { "Unable to create isolated test state: $testState" }
        }
    }
}
