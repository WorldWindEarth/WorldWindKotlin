import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
    id("dev.icerock.mobile.multiplatform-resources")
    id("maven-publish")
    id("signing")
    id("org.jetbrains.dokka")
}

multiplatformResources {
    resourcesPackage.set(project.group.toString())
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
        testRuns["test"].executionTask.configure {
            useJUnit()
        }
    }
    js {
        browser {
            commonWebpackConfig {
                cssSupport {
                    enabled.set(true)
                }
            }
        }
    }
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        // Opt in at the target level so it also covers the shared webMain files when they are
        // compiled for wasm; the js compilation of webMain is unaffected.
        compilerOptions {
            optIn.add("kotlin.js.ExperimentalWasmJsInterop")
        }
        browser {
            commonWebpackConfig {
                cssSupport {
                    enabled.set(true)
                }
            }
        }
    }
    iosArm64()
    iosSimulatorArm64()
    @Suppress("UnstableApiUsage")
    android {
        namespace = project.group.toString()
        compileSdk = providers.gradleProperty("worldwind.targetSdk").get().toInt()
        minSdk = providers.gradleProperty("worldwind.minSdk").get().toInt()

        enableCoreLibraryDesugaring = true

        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }

        withHostTestBuilder { }.configure {
            // android.jar shipped with unit tests is a stub: every method throws
            // by default. Returning defaults instead (false / 0 / null) lets
            // commonTest code that touches android.util.Log (via Logger) run
            // without each test pre-mocking the framework.
            isReturnDefaultValues = true
        }
        withDeviceTestBuilder {
            sourceSetTreeName = "test"
        }.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }

        optimization {
            consumerKeepRules.publish = true
            consumerKeepRules.files.add(file("proguard-rules.pro"))
        }
    }
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("nonIos") {
                group("web") {
                    withJs()
                    withWasmJs()
                }
                group("jvmCommon") {
                    withJvm()
                    withCompilations { it.target.platformType == KotlinPlatformType.androidJvm }
                }
            }
        }
    }
    sourceSets {
        commonMain {
            dependencies {
                // Bundled imagery, star catalogue and EGM96 grid. `api` so the generated MR types
                // stay visible to consumers that pass their own resources to the same parameters.
                api(project(":worldwind-assets"))
                api(libs.kotlinx.datetime)
                api(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.serialization.xml)
                api(libs.ktor.client.core)
                implementation(libs.uri.kmp)
                implementation(libs.geojson)
                api(libs.moko.resources)
            }
        }
        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.moko.resources.test)
            }
        }
        getByName("webMain") {
            // Opt in at the source-set level so the shared-metadata compilation (compileWebMainKotlinMetadata)
            // is covered, not just the per-target compilations.
            languageSettings.optIn("kotlin.js.ExperimentalWasmJsInterop")
            dependencies {
                implementation(libs.kotlinx.browser)
                // Shared by both browser targets (Ktor publishes js + wasmJs variants; the npm
                // packages back the per-target MIL-STD-2525 @JsModule bindings).
                implementation(libs.ktor.client.js)
                npm("canvg", ">= 4.0.3")
                npm("@armyc2.c5isr.renderer/mil-sym-ts-web", libs.versions.mil.sym.ts.get())
            }
        }
        getByName("jvmCommonMain") {
            dependencies {
                implementation(libs.ktor.client.okhttp)
                implementation(libs.pngj)
                implementation(libs.geopackage.core.get().toString()) {
                    exclude(group = "com.j256.ormlite")
                }
                compileOnly(libs.ormlite.core)
            }
        }
        getByName("jvmCommonTest") {
            dependencies {
                implementation(kotlin("test-junit"))
                implementation(libs.mockk.jvm)
            }
        }
        jvmMain {
            dependencies {
                // api: the JVM WorldWindow exposes JOGL types such as GLCapabilities.
                api(libs.gluegen)
                api(libs.jogl)

                implementation(libs.lwjgl)
                implementation(libs.lwjgl.assimp)
                implementation(libs.lwjgl.glfw)
                implementation(libs.lwjgl.openal)
                implementation(libs.lwjgl.opengl)
                implementation(libs.lwjgl.stb)

                implementation(libs.mil.sym.java)
                implementation(libs.geopackage.java)
                implementation(libs.ormlite.jdbc)
                implementation(libs.webp.imageio)

                implementation(libs.kotlinx.coroutines.swing)

                // Optional video-texture backends. All compileOnly: heavyweight (each pulls
                // ~200 MB+ of native binaries), and apps choose at most one or two. Apps that
                // want video texturing must add the matching dependency themselves.
                //
                // VLCJ — libVLC bindings, requires VLC 3.0+ installed on the host.
                compileOnly(libs.vlcj)
                // JavaCV / FFmpeg via javacpp-presets — bundles its own ffmpeg natives.
                // Used by both JavaCvVideoTexture (high-level FFmpegFrameGrabber) and
                // FFmpegVideoTexture (raw avformat/avcodec/swscale).
                compileOnly(libs.javacv.platform)
                // JavaFX Media — bundles its own gstreamer-based media decoder. Used by
                // JavaFxVideoTexture (off-screen MediaView snapshot loop). The no-classifier
                // openjfx JARs on Maven Central are empty placeholders; the actual classes
                // live in the platform-classified JARs (any platform has the same classes,
                // they only differ in bundled native libs). Pick the host classifier so
                // the engine compiles wherever it's built.
                val javafxVersion = libs.versions.javafx.get()
                val javafxPlatform = when {
                    System.getProperty("os.name").lowercase().contains("win") -> "win"
                    System.getProperty("os.name").lowercase().contains("mac") -> "mac"
                    else -> "linux"
                }
                compileOnly("org.openjfx:javafx-base:$javafxVersion:$javafxPlatform")
                compileOnly("org.openjfx:javafx-graphics:$javafxVersion:$javafxPlatform")
                compileOnly("org.openjfx:javafx-media:$javafxVersion:$javafxPlatform")
                compileOnly("org.openjfx:javafx-swing:$javafxVersion:$javafxPlatform")
            }
        }
        jsMain {
            // Mirror webMain's opt-in (a dependent source set must declare all of its dependency's
            // opt-ins); JsAny/js() interop is used in the shared webMain files.
            languageSettings.optIn("kotlin.js.ExperimentalWasmJsInterop")
        }
        jsTest {
            dependencies {
                implementation(kotlin("test-js"))
            }
        }
        wasmJsMain {
            languageSettings.optIn("kotlin.js.ExperimentalWasmJsInterop")
        }
        wasmJsTest {
            dependencies {
                implementation(kotlin("test-wasm-js"))
            }
        }
        getByName("iosMain") {
            dependencies {
                implementation(libs.ktor.client.darwin)
            }
        }
        androidMain {
            dependencies {
                implementation(libs.androidx.annotation)
                implementation(libs.androidx.appcompat.resources)
                implementation(libs.mil.sym.android)
                implementation(libs.geopackage.android)
                implementation(libs.ormlite.android)
            }
        }
        // androidHostTest -> jvmCommonTest is wired automatically by the hierarchy template.
        getByName("androidDeviceTest") {
            dependencies {
                implementation(kotlin("test-junit"))
                implementation(libs.mockk.android)
                implementation(libs.androidx.junit)
                implementation(libs.androidx.rules)
            }
        }
        all {
            languageSettings {
                @Suppress("OPT_IN_USAGE")
                compilerOptions {
                    freeCompilerArgs.add("-Xexpect-actual-classes")
                    optIn.add("kotlin.time.ExperimentalTime")
                }
            }
        }
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar)
}

// Do not generate Intrinsics runtime assertion for performance reasons
tasks.withType(org.jetbrains.kotlin.gradle.tasks.KotlinCompile::class)
    .configureEach {
        compilerOptions {
            freeCompilerArgs.addAll(
                listOf(
                    "-Xno-call-assertions",
                    "-Xno-receiver-assertions",
                    "-Xno-param-assertions"
                )
            )
        }
    }

val dokkaOutputDir = layout.buildDirectory.dir("dokka")
val deleteDokkaOutputDir = tasks.register<Delete>("deleteDokkaOutputDirectory") {
    delete(dokkaOutputDir)
}
// Not attached to any publication — kept so the docs site can be produced on demand.
tasks.register<Jar>("javadocJar") {
    dependsOn(deleteDokkaOutputDir, tasks.dokkaGeneratePublicationHtml)
    archiveClassifier.set("javadoc")
    from(dokkaOutputDir)
}
// Empty javadoc jar for every publication; satisfies Maven Central without shipping Dokka output.
// The full HTML from `javadocJar` is ~31 MB — 21% of a release — and it is re-uploaded verbatim on
// every version bump. Build it on demand (`./gradlew :worldwind:javadocJar`) and host it instead.
val emptyJavadocJar = tasks.register<Jar>("emptyJavadocJar") {
    archiveClassifier.set("javadoc")
    archiveAppendix.set("empty")
}

// Karakum's Java-style KDoc refs in C5Ren.kt fail Dokka link resolution. Stage a copy with
// those KDoc blocks stripped and feed it to Dokka instead of the original.
val dokkaJsSourcesDir = layout.buildDirectory.dir("dokkaSources/jsMain")
val prepareDokkaJsSources = tasks.register<Sync>("prepareDokkaJsSources") {
    from(file("src/jsMain/kotlin"))
    into(dokkaJsSourcesDir)
    doLast {
        val c5ren = dokkaJsSourcesDir.get().file("earth/worldwind/shape/milstd2525/C5Ren.kt").asFile
        if (c5ren.exists()) {
            c5ren.writeText(c5ren.readText().replace(Regex("""/\*\*[\s\S]*?\*/\s*"""), ""))
        }
    }
}

dokka {
    moduleName.set("WorldWind Kotlin")
    pluginsConfiguration.html { footerMessage.set("(c) WorldWind Earth") }
    dokkaPublications.html { outputDirectory.set(dokkaOutputDir) }
    dokkaSourceSets.named("jsMain") {
        sourceRoots.setFrom(dokkaJsSourcesDir)
        // C5Ren.kt is JS bindings only — keep it out of the published output too.
        suppressedFiles.from(dokkaJsSourcesDir.map { it.file("earth/worldwind/shape/milstd2525/C5Ren.kt") })
    }
}

tasks.named("dokkaGeneratePublicationHtml") { dependsOn(prepareDokkaJsSources) }

publishing {
    publications {
        withType<MavenPublication> {
            // Every publication carries an empty javadoc jar — see emptyJavadocJar above.
            artifact(emptyJavadocJar)
            pom {
                name.set("WorldWind Kotlin")
                description.set("The WorldWind Kotlin SDK (WWK) includes the library, examples and tutorials for building multiplatform 3D virtual globe applications for Android, Web and Java.")
                licenses {
                    license {
                        name.set("Apache License, Version 2.0")
                        url.set("http://www.apache.org/licenses/LICENSE-2.0")
                    }
                }
                url.set("https://worldwind.earth")
                issueManagement {
                    system.set("Github")
                    url.set("https://github.com/WorldWindEarth/WorldWindKotlin/issues")
                }
                scm {
                    connection.set("https://github.com/WorldWindEarth/WorldWindKotlin.git")
                    url.set("https://github.com/WorldWindEarth/WorldWindKotlin")
                }
                developers {
                    developer {
                        name.set("Eugene Maksymenko")
                        email.set("support@worldwind.earth")
                    }
                }
            }
        }
    }
}

signing {
    useInMemoryPgpKeys(
        System.getenv("GPG_PRIVATE_KEY"),
        System.getenv("GPG_PRIVATE_PASSWORD")
    )
    // Skip signing for local MavenLocal publishes (no GPG key configured). CI sets the env vars.
    if (!System.getenv("GPG_PRIVATE_KEY").isNullOrBlank()) sign(publishing.publications)
}

/**
 * Build-time guard: refuse to compile shader programs that contain non-ASCII bytes inside
 * their `programSources` triple-quoted strings. GLSL ES drivers are spec-permitted to
 * silently fail to compile sources containing bytes > 0x7F, which produces empty programs
 * and transparent draws with no compiler error log. Catching this at build time means we
 * never ship a shader source that's invisibly broken on a subset of platforms.
 *
 * Scope: matches `*ShaderProgram*.kt` and `*Glsl*.kt` under `commonMain/kotlin` (the latter
 * captures shared GLSL helpers like `ShadowReceiverGlsl` whose triple-quoted bodies are
 * `${...}`-interpolated into shader programs and reach the GLSL compiler the same way).
 * Triple-quoted strings inside those files are scanned for any byte outside the printable
 * ASCII range. Comments and KDoc OUTSIDE the strings are left alone (they never reach the
 * GLSL compiler). Failure prints the file, line number, and offending substring.
 */
val checkShaderSourcesAscii = tasks.register("checkShaderSourcesAscii") {
    val shaderFiles = fileTree("src/commonMain/kotlin") {
        include("**/*ShaderProgram*.kt", "**/*Glsl*.kt")
    }
    inputs.files(shaderFiles)
    doLast {
        val violations = mutableListOf<String>()
        shaderFiles.forEach { file ->
            // Cheap heuristic: walk the file character-by-character with a single boolean
            // tracking whether we're inside a triple-quoted string. That's enough to
            // separate KDoc / comments / Kotlin code from the shader-source payloads we
            // actually care about, without pulling in a full Kotlin parser.
            val text = file.readText()
            var inTripleQuote = false
            var line = 1
            var col = 1
            var i = 0
            while (i < text.length) {
                if (!inTripleQuote && i + 2 < text.length && text[i] == '"' && text[i+1] == '"' && text[i+2] == '"') {
                    inTripleQuote = true; i += 3; col += 3; continue
                }
                if (inTripleQuote && i + 2 < text.length && text[i] == '"' && text[i+1] == '"' && text[i+2] == '"') {
                    inTripleQuote = false; i += 3; col += 3; continue
                }
                val c = text[i]
                if (inTripleQuote && c.code > 0x7F) {
                    violations += "${file.path}:$line:$col  non-ASCII U+${"%04X".format(c.code)} ('$c') in shader source"
                }
                if (c == '\n') { line++; col = 1 } else col++
                i++
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Non-ASCII characters in GLSL shader sources (will silently fail on some drivers):\n  " +
                    violations.joinToString("\n  ")
            )
        }
    }
}

tasks.named("compileKotlinJvm") { dependsOn(checkShaderSourcesAscii) }
tasks.named("compileKotlinJs") { dependsOn(checkShaderSourcesAscii) }
// AGP registers the Android Kotlin compile task lazily, so match by name rather than `named`.
tasks.matching { it.name == "compileKotlinAndroid" }
    .configureEach { dependsOn(checkShaderSourcesAscii) }

// moko-resources emits every resource twice for the browser targets, and both copies land in the
// published klib: once into the compilation output at `default/resources/moko-resources-js/`, and
// again via `processedResources/<target>/main`, which the archive task packages at the archive
// root as `images/`, `assets/`, `files/`. That doubles ~6 MB per browser target per release.
//
// Only `default/resources` is load-bearing for published consumers. The generated `MR` resolves
// resources as `require("./images/<name>.png")`, and when the klib is consumed from a repository
// Kotlin/JS unpacks `default/resources` into the `kotlin/` directory webpack resolves against.
// The archive-root copy is redundant there: an in-repo project dependency reads the
// `processedResources` directory off the classpath, never the archive.
//
// Verified by publishing to Maven Local and building :worldwind-tutorials:jsBrowserDistribution
// with the project dependency substituted for the published module. Excluding `default/resources`
// instead fails that build with 18 "Can't resolve './images/...'" errors, so keep this exclusion
// pointed at the archive root. `package.json` (npm deps) and `default/**` must survive.
listOf("jsJar", "wasmJsJar").forEach { taskName ->
    // named() (not matching()) so a Kotlin upgrade that renames the archive task fails the build
    // instead of silently going back to shipping both copies. The three directory names mirror
    // the top level of src/commonMain/moko-resources.
    tasks.named<Jar>(taskName) { exclude("images/**", "assets/**", "files/**") }
}

// Strip moko-resources' iOS PackAppleResourcesToKLibAction on non-macOS hosts. Two failure
// modes converge here: (a) Windows can't write the action's output directory because its name
// embeds the klib's Maven `unique_name` (`<group>:<artifact>`) and `:` is illegal in NTFS;
// (b) Linux (CI) has no `xcrun`, which the action shells out to for asset compilation. macOS
// is the only host where packing actually works — let it run there; iOS apps need it or
// moko-resources lookups crash with "FileResource retrieval failed".
val isMacHost = System.getProperty("os.name").lowercase().contains("mac")
afterEvaluate {
    if (isMacHost) return@afterEvaluate
    val unwrap: (Any) -> String = { wrapper ->
        var current: Any = wrapper
        var name = current.javaClass.name
        repeat(4) {
            val field = current.javaClass.declaredFields
                .firstOrNull { it.name in listOf("action", "delegate", "originalAction") }
            if (field != null) {
                field.isAccessible = true
                val next = field.get(current)
                if (next != null) {
                    current = next
                    name = current.javaClass.name
                }
            }
        }
        name
    }
    tasks.matching { it.name.startsWith("compileKotlinIos") }.configureEach {
        val task = this
        val before = task.actions.size
        task.actions.removeAll { unwrap(it).contains("PackAppleResources") }
        val removed = before - task.actions.size
        if (removed > 0) {
            logger.lifecycle("[ios-pack-strip] dropped $removed moko-resources action(s) on ${task.name}")
        }
    }
}

// https://github.com/gradle/gradle/issues/26091
tasks.withType<AbstractPublishToMaven>().configureEach {
    val signingTasks = tasks.withType<Sign>()
    mustRunAfter(signingTasks)
}