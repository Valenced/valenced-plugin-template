import com.android.build.api.dsl.LibraryExtension
import com.android.build.api.variant.LibraryAndroidComponentsExtension
import groovy.json.JsonSlurper
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.concurrent.Callable
import javax.inject.Inject
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension

plugins {
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
}

val compileSdkVer = libs.versions.compileSdk.get()
val minSdkVer = libs.versions.minSdk.get()
val javaVer = libs.versions.javaVersion.get()
val valencedApiDep = libs.valenced.api.get().toString()
val xposedApiDep = libs.xposed.api.get().toString()
val coroutinesDep = libs.kotlinx.coroutines.android.get().toString()
val androidLibraryPluginId = libs.plugins.android.library.get().pluginId

// Gradle 9 removed Project.exec from task actions
interface ExecOpsProvider {
    @get:Inject val execOps: ExecOperations
}

val rootExecOps = objects.newInstance<ExecOpsProvider>().execOps

tasks.register<Delete>("clean") {
    group = "build"
    description = "Deletes the root build directory."
    delete(layout.buildDirectory)
}

// `./gradlew clean packageAllPlugins` also runs every `:plugins:<name>:clean`,
// which would delete freshly built artifacts mid-build; the tasks below `mustRunAfter` these.
val cleanTasks = Callable { rootProject.allprojects.mapNotNull { it.tasks.findByName("clean") } }

// ---------------------------------------------------------------------------------------------
// Plugins declared under plugins/<name>/manifest.json and themes/<name>/manifest.json
// ---------------------------------------------------------------------------------------------

@Suppress("UNCHECKED_CAST")
fun parseJson(file: File) = JsonSlurper().parse(file) as Map<String, Any?>

@Suppress("UNCHECKED_CAST")
fun Map<String, Any?>.obj(key: String) = this[key] as? Map<String, Any?>

fun Map<String, Any?>.str(key: String) = this[key] as? String

data class PluginDef(
    val dir: File,
    val id: String,
    val version: String,
    val jarName: String?,
    val scriptName: String?,
    val dylibName: String?,
)

val pluginRoots = listOf("plugins", "themes")

val pluginDefs = pluginRoots.flatMap { file(it).listFiles().orEmpty().sortedBy(File::getName) }
    .filter(File::isDirectory)
    .mapNotNull { dir ->
        val manifest = File(dir, "manifest.json").takeIf(File::isFile)?.let(::parseJson)
            ?: return@mapNotNull null
        val id = manifest.str("id") ?: return@mapNotNull null
        val version = manifest.str("version") ?: return@mapNotNull null
        val dist = manifest.obj("dist").orEmpty()
        val dylibName = dist.obj("ios")?.str("path")
        PluginDef(dir, id, version, dist.obj("android")?.str("path"), dist.str("script"), dylibName)
    }

// ---------------------------------------------------------------------------------------------
// JS toolchain discovery
// ---------------------------------------------------------------------------------------------

// Gradle's exec runs with a minimal, non-login PATH that usually omits user-level install dirs,
// so the well-known locations are probed explicitly.
data class JsTool(val kind: String, val exe: File) {
    val installCommand: List<String>
        get() = when (kind) {
            "bun" -> listOf(exe.absolutePath, "install", "--silent")
            "npm" -> listOf(exe.absolutePath, "install", "--no-audit", "--no-fund", "--silent")
            "deno" -> listOf(exe.absolutePath, "install", "--quiet")
            else -> error("Unknown JS tool: $kind")
        }

    fun buildCommand(args: List<String>): List<String> = when (kind) {
        "npm" -> listOf(exe.absolutePath, "run", "build", "--") + args
        "bun" -> listOf(exe.absolutePath, "--bun", "run", "build") + args
        // Deno creates no node_modules/.bin shims, so `deno task build` cannot resolve the CLI,
        // so we run its bin file directly.
        "deno" -> listOf(
            exe.absolutePath, "run", "-A",
            "node_modules/@valenced/plugin-cli/bin/valenced-plugin.js", "build",
        ) + args
        else -> error("Unknown JS tool: $kind")
    }

    // Put the tool's own dir on PATH so nested calls (npm -> node, script -> bin shims) resolve.
    val path: String
        get() = exe.parentFile.absolutePath + File.pathSeparator + System.getenv("PATH").orEmpty()
}

fun jsToolOrWarn(): JsTool? = findJsTool().also {
    if (it == null) {
        logger.warn(
            "No JS toolchain found (bun, npm, deno). Install Node >= 22.18, Bun or Deno 2, " +
                "or pass -PjsTool=/-PjsToolPath=. Skipping JS build.",
        )
    }
}

fun findJsTool(): JsTool? {
    val kindOverride = findProperty("jsTool") as String?
    val pathOverride = (findProperty("jsToolPath") as String?) ?: System.getenv("BUN")
    if (!pathOverride.isNullOrBlank()) {
        val exe = File(pathOverride).takeIf(File::isFile) ?: return null
        return JsTool(kindOverride ?: exe.name.substringBefore('.'), exe)
    }

    val homes = buildSet {
        System.getProperty("user.home")?.let(::add)
        System.getenv("HOME")?.let(::add)
        System.getProperty("user.name")?.let { user ->
            add("/home/$user")
            add("/var/home/$user") // atomic/ostree distros: /home -> /var/home
        }
    }
    val pathDirs = System.getenv("PATH").orEmpty().split(File.pathSeparator).filter(String::isNotEmpty)

    fun candidatesFor(kind: String): List<File> = buildList {
        pathDirs.forEach { add(File(it, kind)) }
        when (kind) {
            "bun" -> homes.forEach { add(File(it, ".bun/bin/bun")) }
            // nvm keeps npm next to node, under versions/node/<ver>/bin.
            "npm" -> homes.forEach { home ->
                File(home, ".nvm/versions/node").listFiles()
                    ?.sortedDescending()
                    ?.forEach { add(File(it, "bin/npm")) }
            }
            "deno" -> homes.forEach { add(File(it, ".deno/bin/deno")) }
        }
        add(File("/usr/local/bin/$kind"))
        add(File("/opt/homebrew/bin/$kind"))
    }

    val kinds = kindOverride?.let(::listOf) ?: listOf("bun", "npm", "deno")
    return kinds.firstNotNullOfOrNull { kind ->
        candidatesFor(kind).firstOrNull(File::isFile)?.let { JsTool(kind, it) }
    }
}

// ---------------------------------------------------------------------------------------------
// Native plugin modules (:plugins:<name>, :themes:<name>) are configured entirely from here,
// so a native plugin needs nothing but a src/main folder and a manifest.json.
// ---------------------------------------------------------------------------------------------

configure(subprojects.filter { project -> pluginRoots.any { project.path.startsWith(":$it:") } }) {
    val execOps = objects.newInstance<ExecOpsProvider>().execOps

    // Android native half. Plugins without src/main never get the Android library plugin.
    if (file("src/main").isDirectory) {
        // AGP 9 has built-in Kotlin support, so org.jetbrains.kotlin.android isn't applied.
        pluginManager.apply(androidLibraryPluginId)

        extensions.configure<LibraryExtension> {
            namespace = "valenced.plugin." + name.replace(Regex("[^A-Za-z0-9]"), "_")
            compileSdk = compileSdkVer.toInt()
            defaultConfig { minSdk = minSdkVer.toInt() }
            compileOptions {
                sourceCompatibility = JavaVersion.toVersion(javaVer)
                targetCompatibility = JavaVersion.toVersion(javaVer)
            }
            sourceSets {
                named("main") { kotlin.directories += "src/main/kotlin" }
            }
        }

        extensions.configure<KotlinAndroidProjectExtension> {
            jvmToolchain(javaVer.toInt())
        }

        tasks.configureEach {
            if (name.contains("Lint") || name.startsWith("lint")) enabled = false
        }

        dependencies {
            // Provided at runtime by the host, so never bundled
            add("compileOnly", valencedApiDep)
            add("compileOnly", xposedApiDep)
            add("compileOnly", coroutinesDep)
        }

        val androidExt = extensions.getByType<LibraryExtension>()
        val sdkDirProvider = extensions.getByType<LibraryAndroidComponentsExtension>().sdkComponents.sdkDirectory

        tasks.register("dexJar") {
            group = "valenced"
            description = "Compiles this plugin into a DEX-containing JAR loadable by DexClassLoader."
            dependsOn("compileReleaseKotlin", "compileReleaseJavaWithJavac")
            mustRunAfter(cleanTasks)

            val classDirs = files(
                layout.buildDirectory.dir("intermediates/built_in_kotlinc/release/compileReleaseKotlin/classes"),
                layout.buildDirectory.dir("tmp/kotlin-classes/release"),
                layout.buildDirectory.dir("intermediates/javac/release/classes"),
            )
            inputs.files(classDirs).withPropertyName("classDirs").optional()

            val resources = fileTree("src/main/resources")
            inputs.files(resources).withPropertyName("resources").optional()

            val outJar = layout.buildDirectory.file("outputs/plugin/plugin.jar")
            outputs.file(outJar).withPropertyName("dexJar")

            val buildToolsVersion = androidExt.buildToolsVersion

            doLast {
                val classFiles = classDirs.asFileTree.matching { include("**/*.class") }.files
                if (classFiles.isEmpty()) error("No compiled classes found to dex in $path.")

                val sdkDir = sdkDirProvider.get().asFile
                val d8 = File(sdkDir, "build-tools").listFiles()
                    ?.sortedByDescending(File::getName)
                    ?.map { File(it, "d8") }
                    ?.firstOrNull(File::isFile)
                    ?: file("$sdkDir/build-tools/$buildToolsVersion/d8")
                val androidJar = file("$sdkDir/platforms/android-$compileSdkVer/android.jar")
                require(d8.exists()) { "d8 not found at $d8" }
                require(androidJar.exists()) { "android.jar not found at $androidJar" }

                val out = outJar.get().asFile
                out.parentFile.mkdirs()
                execOps.exec {
                    commandLine(
                        d8.absolutePath,
                        "--min-api", minSdkVer,
                        "--lib", androidJar.absolutePath,
                        "--output", out.absolutePath,
                        *classFiles.map { it.absolutePath }.toTypedArray(),
                    )
                }

                if (!resources.isEmpty) {
                    FileSystems.newFileSystem(out.toPath()).use { jar ->
                        resources.visit {
                            val target = jar.getPath(relativePath.pathString)
                            if (isDirectory) Files.createDirectories(target)
                            else Files.copy(file.toPath(), target)
                        }
                    }
                }

                logger.lifecycle("Dexed $path -> ${out.relativeTo(rootProject.projectDir)}")
            }
        }
    }

    if (file("src/ios").isDirectory) {
        val iosDir = file("src/ios")
        val iosSources = fileTree(iosDir) { include("**/*.m", "**/*.mm", "**/*.x", "**/*.xm") }

        tasks.register("dylib") {
            group = "valenced"
            description = "Compiles this plugin's iOS sources into a dylib loadable by the Valenced iOS loader."
            mustRunAfter(cleanTasks)

            inputs.files(iosSources).withPropertyName("iosSources")
            val outDylib = layout.buildDirectory.file("outputs/ios/plugin.dylib")
            outputs.file(outDylib).withPropertyName("dylib")

            doLast {
                val theos = File(
                    (findProperty("theosPath") as String?)
                        ?: System.getenv("THEOS")
                        ?: File(System.getProperty("user.home"), "theos").absolutePath,
                )
                require(theos.isDirectory) {
                    "Theos not found at $theos. Install Theos or pass -PtheosPath=<dir> (or set THEOS)."
                }

                fun sdkVersionParts(name: String): List<Int> =
                    Regex("iPhoneOS([0-9.]+)\\.sdk").find(name)?.groupValues?.get(1)
                        ?.split('.')?.mapNotNull(String::toIntOrNull) ?: listOf(0)

                val pinnedSdk = theos.resolve("sdks/iPhoneOS16.5.sdk").takeIf(File::isDirectory)
                val sdk = (findProperty("iosSdk") as String?)?.let(::File)
                    ?: pinnedSdk
                    ?: theos.resolve("sdks").listFiles()
                        ?.filter { it.isDirectory && it.name.startsWith("iPhoneOS") && it.name.endsWith(".sdk") }
                        ?.maxWithOrNull { a, b ->
                            val pa = sdkVersionParts(a.name)
                            val pb = sdkVersionParts(b.name)
                            var result = 0
                            for (i in 0 until maxOf(pa.size, pb.size)) {
                                result = pa.getOrElse(i) { 0 }.compareTo(pb.getOrElse(i) { 0 })
                                if (result != 0) break
                            }
                            result
                        }
                    ?: error("No iPhoneOS SDK under $theos/sdks. Pass -PiosSdk=<path to iPhoneOS*.sdk>.")
                val sdkVersion = Regex("iPhoneOS([0-9.]+)\\.sdk").find(sdk.name)?.groupValues?.get(1) ?: "16.5"

                val hostTag = if (System.getProperty("os.name").equals("Mac OS X", ignoreCase = true)) "macos" else "linux"
                val toolchainBin = theos.resolve("toolchain/$hostTag/iphone/bin")
                fun tool(name: String, override: String?, vararg fallbacks: String): File {
                    override?.let { candidate ->
                        val file = File(candidate)
                        if (file.isFile) return file
                    }
                    val bundled = toolchainBin.resolve(name)
                    if (bundled.isFile) return bundled
                    for (fallback in fallbacks) {
                        val file = File("/usr/bin/$fallback")
                        if (file.isFile) return file
                    }
                    return System.getenv("PATH").orEmpty().split(File.pathSeparator)
                        .map { File(it, name) }.firstOrNull(File::isFile)
                        ?: error("$name not found (looked in $toolchainBin and PATH). Install Theos or the tool itself.")
                }

                val clang = tool("clang++", findProperty("clangPath") as String?)
                val ld64 = tool("ld64.lld", null, "ld")
                val ldid = tool("ldid", findProperty("ldidPath") as String?)

                val workDir = layout.buildDirectory.dir("tmp/iosDylib").get().asFile
                workDir.deleteRecursively()
                val logosDir = workDir.resolve("logos").apply { mkdirs() }

                fun logos(source: File): File {
                    val out = logosDir.resolve(source.nameWithoutExtension + ".mm")
                    val stdout = java.io.ByteArrayOutputStream()
                    execOps.exec {
                        commandLine(
                            "perl", theos.resolve("bin/logos.pl").absolutePath,
                            "-c", "generator=libhooker",
                            source.absolutePath,
                        )
                        standardOutput = stdout
                    }
                    out.writeBytes(stdout.toByteArray())
                    return out
                }

                val objects = iosSources.files.sorted().map { source ->
                    val compileSource = if (source.extension in setOf("x", "xm")) logos(source) else source
                    val flatName = source.relativeTo(iosDir).path.replace(File.separatorChar, '_')
                    val obj = workDir.resolve(flatName.removeSuffix("." + source.extension) + ".o")
                    execOps.exec {
                        commandLine(
                            clang.absolutePath,
                            "-target", "arm64-apple-ios14.0",
                            "-isysroot", sdk.absolutePath,
                            "-fobjc-arc", "-fblocks",
                            "-I", rootProject.file("ios/include").absolutePath,
                            "-I", iosDir.absolutePath,
                            "-I", theos.resolve("vendor/include").absolutePath,
                            "-c", compileSource.absolutePath, "-o", obj.absolutePath,
                        )
                    }
                    obj
                }
                require(objects.isNotEmpty()) { "No iOS sources (.m/.mm/.x/.xm) found in $iosDir." }

                val out = outDylib.get().asFile
                out.parentFile.mkdirs()
                execOps.exec {
                    commandLine(
                        ld64.absolutePath,
                        "-dylib", "-arch", "arm64",
                        "-platform_version", "ios", "14.0", sdkVersion,
                        "-undefined", "dynamic_lookup",
                        "-syslibroot", sdk.absolutePath,
                        "-L", theos.resolve("vendor/lib").absolutePath,
                        "-rpath", "/var/jb/usr/lib",
                        "-rpath", "@loader_path/.jbroot/usr/lib",
                        "-o", out.absolutePath,
                        *objects.map(File::getAbsolutePath).toTypedArray(),
                        "-framework", "Foundation", "-framework", "UIKit",
                        "-lhooker", "-lblackjack",
                    )
                }
                execOps.exec { commandLine(ldid.absolutePath, "-S", out.absolutePath) }

                logger.lifecycle("Built $path -> ${out.relativeTo(rootProject.projectDir)}")
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// JS bundles (one task per plugin) and per-plugin packaging into build/dist/<id>@<version>.zip
// ---------------------------------------------------------------------------------------------

// The bundler is @valenced/plugin-cli, so the lockfiles (which pin its revision) are the inputs.
val jsConfigFiles = files(
    "package.json", "tsconfig.base.json", "biome.json",
    "bun.lock", "bun.lockb", "package-lock.json",
)

val installJs = tasks.register("installJs") {
    group = "valenced"
    description = "Installs the JS dependencies needed to build plugin bundles."
    mustRunAfter(cleanTasks)

    inputs.files(jsConfigFiles).withPropertyName("config")
    // A stamp instead of node_modules itself, which would be slow to fingerprint.
    val stamp = layout.buildDirectory.file("tmp/installJs.stamp")
    outputs.file(stamp).withPropertyName("stamp")
    outputs.upToDateWhen { File(rootDir, "node_modules").isDirectory }

    doLast {
        val tool = jsToolOrWarn() ?: return@doLast
        logger.lifecycle("Installing JS dependencies with ${tool.kind} (${tool.exe})")
        rootExecOps.exec {
            workingDir = rootDir
            environment("PATH", tool.path)
            commandLine(tool.installCommand)
        }
        stamp.get().asFile.apply { parentFile.mkdirs() }.writeText(tool.kind)
    }
}

val buildJs = tasks.register("buildJs") {
    group = "valenced"
    description = "Builds every plugin's JS bundle via the valenced-plugin CLI."
}

// `-Pdev` builds unminified bundles with __DEV__ set, e.g. `./gradlew packageExamplePlugin -Pdev`.
val jsDev = providers.gradleProperty("dev").map { it != "false" }.orElse(false)

fun taskSuffix(dirName: String): String =
    dirName.split(Regex("[^A-Za-z0-9]")).filter(String::isNotEmpty)
        .joinToString("") { it.replaceFirstChar(Char::uppercase) }

val buildJsTasks = pluginDefs.filter { it.scriptName != null }.associate { def ->
    val name = def.dir.name
    val task = tasks.register("buildJs${taskSuffix(name)}") {
        group = "valenced"
        description = "Builds the JS bundle of '${def.id}' via the valenced-plugin CLI."
        dependsOn(installJs)
        mustRunAfter(cleanTasks)

        inputs.files(jsConfigFiles).withPropertyName("config")
        inputs.property("dev", jsDev)
        // Everything this plugin's bundle can be built from.
        inputs.files(fileTree(def.dir) { exclude("build/**", "src/**") }).withPropertyName("sources")
        outputs.dir(File(def.dir, "build/js")).withPropertyName("bundle")

        doLast {
            val tool = jsToolOrWarn() ?: return@doLast
            val dev = jsDev.get()
            logger.lifecycle("Building $name's ${if (dev) "dev " else ""}JS bundle with ${tool.kind} (${tool.exe})")
            rootExecOps.exec {
                workingDir = rootDir
                environment("PATH", tool.path)
                val args = listOf("--plugins-dir", def.dir.parentFile.name, name)
                commandLine(tool.buildCommand(args + listOfNotNull("--dev".takeIf { dev })))
            }
        }
    }
    buildJs.configure { dependsOn(task) }
    def.dir to task
}

// Packaging always starts from an empty dist directory. Archive names only contain the
// plugin id and version, so retaining a same-name archive would keep its old digest in the index.
val cleanDist = tasks.register<Delete>("cleanDist") {
    group = "valenced"
    description = "Deletes packaged plugin archives so their digests are regenerated."
    delete(layout.buildDirectory.dir("dist"))
    outputs.upToDateWhen { false }
}

val packageAllPlugins = tasks.register("packageAllPlugins") {
    group = "valenced"
    description = "Builds and packages every plugin into build/dist/<id>@<version>.zip."
}

pluginDefs.forEach { (dir, id, version, jarName, scriptName, dylibName) ->
    val pkg = tasks.register<Zip>("package${taskSuffix(dir.name)}") {
        group = "valenced"
        description = "Packages '$id' into a distributable ZIP."
        dependsOn(cleanDist)
        buildJsTasks[dir]?.let { dependsOn(it) }
        mustRunAfter(cleanTasks)

        from(File(dir, "manifest.json"))

        if (jarName != null && File(dir, "src/main").isDirectory) {
            val nativePath = ":${dir.parentFile.name}:${dir.name}"
            dependsOn("$nativePath:dexJar")
            from(provider { project(nativePath).tasks.named("dexJar").get().outputs.files.singleFile }) {
                rename { jarName }
            }
        }

        if (dylibName != null && File(dir, "src/ios").isDirectory) {
            val nativePath = ":${dir.parentFile.name}:${dir.name}"
            dependsOn("$nativePath:dylib")
            from(provider { project(nativePath).tasks.named("dylib").get().outputs.files.singleFile }) {
                rename { dylibName }
            }
        }

        if (scriptName != null) {
            from(File(dir, "build/js")) {
                include("index.js")
                rename { scriptName }
            }
        }

        // Extra files the plugin reads at runtime (fonts, images), kept under `assets/` in the ZIP
        val assets = File(dir, "assets")
        if (assets.isDirectory) from(assets) { into("assets") }

        archiveFileName.set("$id@$version.zip")
        destinationDirectory.set(layout.buildDirectory.dir("dist"))
        doLast { logger.lifecycle("Packaged $id -> ${archiveFile.get().asFile.relativeTo(rootDir)}") }
    }

    packageAllPlugins.configure { dependsOn(pkg) }
}
