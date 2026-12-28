// minecraft-web by chiikabu (https://github.com/chiikabu)

import java.util.zip.ZipFile
import org.teavm.gradle.api.OptimizationLevel
import org.teavm.gradle.api.WasmDebugInfoLevel
import org.teavm.gradle.api.WasmDebugInfoLocation

plugins {
	id("java")
	id("org.teavm") version "0.12.1-browserport.1"
}

val teaVMVersion by extra("0.12.1-browserport.1")

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(25)
	}
}

val hostJavac by extra(javaToolchains.compilerFor {
	languageVersion.set(JavaLanguageVersion.of(25))
})

val hostLauncher by extra(javaToolchains.launcherFor {
	languageVersion.set(JavaLanguageVersion.of(25))
})

tasks.withType<JavaCompile>().configureEach {
	options.release.set(24)
	options.encoding = "UTF-8"
}

repositories {
	mavenLocal()
	mavenCentral()
	maven { url = uri("https://libraries.minecraft.net/") }
	maven { url = uri("https://repo.viaversion.com/") }
}

sourceSets {
	named("main") {
		java.srcDirs("src/main/java", "../game263-teavm/src/main/java", "vendor/joml", "vendor/guava", "vendor/gson", "vendor/lwjgl")
		java.exclude("sun/**")
		java.exclude("javax/**")
	}
}

val web263 = rootProject.file("gradle/web263")
apply(from = web263.resolve("jar-utils.gradle.kts"))
apply(from = web263.resolve("dependency-patches.gradle.kts"))
apply(from = web263.resolve("teavm-compiler-patches.gradle.kts"))

val classlibSource: Configuration by extra
val patchedViaVersionJar: Provider<RegularFile> by extra
val teaVMCoreSources: Configuration by extra
val longRuntimePath: String by extra
val patchGson = tasks.named("patchGson")
val patchGuava = tasks.named("patchGuava")
val patchDfu = tasks.named("patchDfu")
val patchClasslib = tasks.named("patchClasslib")
val patchTeaVMCore = tasks.named("patchTeaVMCore")
val patchTeaVMTooling = tasks.named("patchTeaVMTooling")

dependencies {
	"teavm"(files(patchClasslib))
	"teavm"("com.jcraft:jzlib:1.1.3")
	"teavm"("org.teavm:teavm-platform:$teaVMVersion")
	"teavm"("org.teavm:teavm-jso-impl:$teaVMVersion")
	"teavm"("org.teavm:teavm-metaprogramming-impl:$teaVMVersion")
	teavm(teavm.libs.jso)
	teavm(teavm.libs.jsoApis)
	"teavm"(files(tasks.named("compileSunMisc")))
	compileOnly("org.teavm:teavm-core:$teaVMVersion")
	compileOnly("org.teavm:teavm-interop:$teaVMVersion")
	compileOnly("org.teavm:teavm-platform:$teaVMVersion")
	compileOnly("org.teavm:teavm-jso:$teaVMVersion")
	compileOnly("org.teavm:teavm-jso-impl:$teaVMVersion")
	compileOnly(files(classlibSource))
	compileOnly("org.jetbrains:annotations:24.1.0")
	compileOnly("com.google.j2objc:j2objc-annotations:3.0.0")
	compileOnly("org.checkerframework:checker-qual:3.43.0")
	compileOnly("com.google.errorprone:error_prone_annotations:2.28.0")
	val gameArchive = if (providers.gradleProperty("game263.reconstructedJar").isPresent)
		"game263-reconstructed-flipped.jar" else "game263-flipped.jar"
	implementation(files("../game263/build/libs/$gameArchive") {
		builtBy(":game263:flippedJar")
	})
	implementation(files(patchGson))
	implementation(files(patchGuava))
	implementation(files(patchDfu))
	implementation(files(patchedViaVersionJar) {
		builtBy(tasks.named("patchViaVersion"))
	})
	implementation("com.google.guava:failureaccess:1.0.3")
	implementation("com.mojang:brigadier:1.3.11")
	implementation("com.mojang:logging:1.7.12")
	implementation("commons-codec:commons-codec:1.23.0")
	implementation("commons-io:commons-io:2.22.0")
	implementation("org.apache.commons:commons-lang3:3.22.0")
	implementation("it.unimi.dsi:fastutil:8.5.19")
	implementation("org.jspecify:jspecify:1.0.1")
}

fun buildFlag(name: String, default: Boolean = false) =
	providers.gradleProperty(name).map { it.isEmpty() || it.toBoolean() }.getOrElse(default)

val isRelease = buildFlag("web263.release")

val isGenModule = buildFlag("web263.gen")
val isServerModule = buildFlag("web263.server") || isGenModule

val isObfuscated = isRelease || buildFlag("web263.obfuscate", default = true)

teavm.js {
	obfuscated = isObfuscated
	sourceMap = false
	targetFileName = if (isGenModule) "../classes263_gen.js" else if (isServerModule) "../classes263_server.js" else "../classes263.js"
	optimization = if (isRelease) OptimizationLevel.BALANCED else OptimizationLevel.NONE
	outOfProcess = true
	fastGlobalAnalysis = !buildFlag("web263.precise")
	processMemory = 12288
	entryPointName.set("main")
	mainClass = if (isGenModule) "net.minecraft.client.web.WebGenMain" else if (isServerModule) "net.minecraft.client.web.WebServerMain" else "net.minecraft.client.web.WebMain"
	outputDir = file("javascript")
	debugInformation = true
}

// The engine that runs mods: the same game with a call table for JavaScript and a check at the start of its
// methods. scripts/mod_engine/EngineWeaver.java prepares the classes, compiler-engine exports the table.
val isModEngine = buildFlag("web263.modEngine")

val wasmGCClientFile = if (isModEngine) "classes263m.wasm" else "classes263.wasm"
val wasmGCServerFile = "classes263_server.wasm"
val wasmGCGenFile = "classes263_gen.wasm"
val wasmGCTargetFile = if (isGenModule) wasmGCGenFile else if (isServerModule) wasmGCServerFile else wasmGCClientFile
val wasmGCOptimization = if (buildFlag("web263.wasmFull")) OptimizationLevel.AGGRESSIVE else OptimizationLevel.BALANCED
val wasmGCMainClass = if (isGenModule) {
	"net.minecraft.client.web.WebGenMain"
} else if (isServerModule) {
	"net.minecraft.client.web.WebServerMain"
} else {
	"net.minecraft.client.web.WebMain"
}

teavm.wasmGC {
	targetFileName = wasmGCTargetFile
	outputDir = file("javascript-wasm-gc")
	relativePathInOutputDir = "wasm-gc"
	mainClass = wasmGCMainClass
	optimization = wasmGCOptimization
	obfuscated = isObfuscated
	strict = true
	copyRuntime = true
	outOfProcess = true
	fastGlobalAnalysis = !buildFlag("web263.precise")
	processMemory = (findProperty("web263.linkMemoryMb") as String?)?.toInt() ?: (if (buildFlag("web263.precise")) 14336 else 8192)
	debugInformation = true
	debugInfoLocation = WasmDebugInfoLocation.EXTERNAL
	debugInfoLevel = WasmDebugInfoLevel.DEOBFUSCATION
	disassembly = false
	minDirectBuffersSize = 1
	maxDirectBuffersSize = 512
	val minimalMetadata = (findProperty("web263.minimalMetadata") as String?)?.lowercase() != "false"
	if (minimalMetadata) {
		properties.put("teavm.minimalMetadata", "true")
		val allowlist = providers.gradleProperty("web263.minimalGenericAllowlist")
			.getOrElse("net.minecraft.client.Options\$1")
		if (allowlist.isNotBlank()) {
			properties.put("teavm.minimalGenericAllowlist", allowlist)
		}
	}
}

val engineWeaverLibs = configurations.detachedConfiguration(
	dependencies.create("org.ow2.asm:asm-tree:9.10.1")
)
val compileEngineWeaver = tasks.register<JavaCompile>("compileEngineWeaver") {
	source("../scripts/mod_engine/EngineWeaver.java")
	classpath = engineWeaverLibs
	destinationDirectory.set(layout.buildDirectory.dir("engine-weaver-classes"))
	options.release.set(17)
}
val compileEnginePlugin = tasks.register<JavaCompile>("compileEnginePlugin") {
	source(fileTree("compiler-engine") { include("**/*.java") })
	classpath = files(patchTeaVMCore) + configurations.detachedConfiguration(
		dependencies.create("org.teavm:teavm-interop:$teaVMVersion"),
		dependencies.create("org.teavm:teavm-jso:$teaVMVersion")
	)
	destinationDirectory.set(layout.buildDirectory.dir("engine-plugin-classes"))
	options.release.set(17)
}
val weaveModEngine = tasks.register<JavaExec>("weaveModEngine") {
	val rules = fileTree("../scripts/mod_engine") { include("*.txt") }
	val woven = layout.buildDirectory.file("mod-engine/engine.jar")
	val table = layout.buildDirectory.file("mod-engine/engine-table.json")
	// First the compiled sources, then the game and the libraries whose classes mods share with it.
	fun jars(vararg names: String) = files(provider {
		configurations.named("runtimeClasspath").get().files.filter { file -> names.any { file.name.startsWith(it) } }
	})
	val shared = jars("commons-lang3-")
	val woven0 = files(sourceSets.main.map { it.output.classesDirs }) + files(provider {
		configurations.named("runtimeClasspath").get().files.filter { file ->
			listOf("game263-", "datafixerupper-", "brigadier-", "fastutil-", "gson-").any { file.name.startsWith(it) }
		}
	})
	dependsOn(tasks.named("classes"), ":game263:flippedJar", patchGson, patchDfu, patchGuava, patchClasslib)
	// EngineWeaver reads the raw ZIP entries in order. Plain input files
	// preserve archive bytes, unlike Gradle's normalized classpath snapshots.
	inputs.files(rules, woven0, shared, patchClasslib, patchGuava).withPathSensitivity(PathSensitivity.ABSOLUTE)
	inputs.property("weaveOrder", provider { woven0.files.map { it.absolutePath } })
	inputs.property("sharedOrder", provider { shared.files.map { it.absolutePath } })
	inputs.property("weaveJdk", javaLauncher.map { it.metadata.javaRuntimeVersion })
	outputs.files(woven, table)
	outputs.cacheIf("Fixed ZIP timestamps and ordered inputs") { true }
	classpath(compileEngineWeaver, engineWeaverLibs)
	mainClass.set("EngineWeaver")
	maxHeapSize = "6g"
	javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
	doFirst {
		setArgs(listOf(
			"--config", file("../scripts/mod_engine/engine.txt").absolutePath,
			"--out", woven.get().asFile.absolutePath,
			"--table", table.get().asFile.absolutePath,
			"--lib", patchClasslib.get().outputs.files.singleFile.absolutePath,
			"--lib", patchGuava.get().outputs.files.singleFile.absolutePath
		) + shared.files.flatMap { listOf("--lib", it.absolutePath) } + woven0.files.map { it.absolutePath })
	}
}
if (isModEngine) {
	tasks.named<org.teavm.gradle.tasks.GenerateWasmGCTask>("generateWasmGC") {
		val upstream = classpath.files.filterNot { file ->
			listOf("game263-", "datafixerupper-", "brigadier-", "fastutil-", "gson-").any { file.name.startsWith(it) }
				|| file.path.replace('\\', '/').endsWith("/build/classes/java/main")
		}
		dependsOn(weaveModEngine, compileEnginePlugin)
		classpath.setFrom(layout.buildDirectory.file("mod-engine/engine.jar"), compileEnginePlugin.map { it.destinationDirectory },
			files("compiler-engine"), upstream)
	}
}

val checkCompilerHost = tasks.register("checkCompilerHost") {
	doLast {
		check(JavaVersion.current() == JavaVersion.VERSION_17) {
			"This TeaVM fork requires a JDK 17 host. Set JAVA_HOME to JDK 17 and keep JDK 25 installed for the game toolchain."
		}
	}
}

tasks.withType<org.teavm.gradle.tasks.TeaVMTask>().configureEach {
	val upstream = daemonClasspath.files.filterNot { it.name.startsWith("teavm-core-") || it.name.startsWith("teavm-tooling-") }
	dependsOn(checkCompilerHost, patchTeaVMCore, patchTeaVMTooling)
	inputs.file(file("async-cut.txt")).optional().withPathSensitivity(PathSensitivity.NONE)
	daemonClasspath.setFrom(patchTeaVMCore, patchTeaVMTooling, upstream)
}

tasks.register("checkCompilerRuntime") {
	dependsOn(checkCompilerHost, patchTeaVMCore, patchTeaVMTooling)
	doLast {
		val archive = patchTeaVMCore.get().outputs.files.singleFile
		val override = file("compiler-runtime/$longRuntimePath").readText()
		val upstreamSource = ZipFile(teaVMCoreSources.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry(longRuntimePath)).bufferedReader().readText()
		}
		fun unchangedRuntimeParts(source: String): Pair<String, String> {
			val start = source.indexOf("let Long_fromNumber")
			val end = source.indexOf("let Long_toNumber")
			if (start < 0 || end <= start) {
				throw GradleException("TeaVM long runtime layout changed")
			}
			return source.substring(0, start) to source.substring(end)
		}
		if (unchangedRuntimeParts(override) != unchangedRuntimeParts(upstreamSource)) {
			throw GradleException("compiler override changes more than Long_fromNumber")
		}
		ZipFile(archive).use { zip ->
			val entries = zip.entries().asSequence().filter { it.name == longRuntimePath }.toList()
			if (entries.size != 1) {
				throw GradleException("patched teavm-core has ${entries.size} copies of $longRuntimePath")
			}
			val source = zip.getInputStream(entries.single()).bufferedReader().readText()
			for (fragment in listOf("Number.isFinite(val)", "val !== val ? Long_ZERO", "9223372036854775807")) {
				if (!source.contains(fragment)) {
					throw GradleException("patched teavm-core long runtime is missing: $fragment")
				}
			}
		}
		for (name in listOf("generateJavaScript", "generateWasmGC")) {
			val compilerTask = tasks.named<org.teavm.gradle.tasks.TeaVMTask>(name).get()
			val coreJars = compilerTask.daemonClasspath.files.filter { it.name.startsWith("teavm-core-") }
			if (coreJars != listOf(archive)) {
				throw GradleException("$name does not use exactly the patched teavm-core: $coreJars")
			}
			val mismatched = compilerTask.daemonClasspath.files.filter {
				it.name.startsWith("teavm-") && !it.name.contains(teaVMVersion)
			}
			if (mismatched.isNotEmpty()) {
				throw GradleException("$name mixes TeaVM versions: $mismatched")
			}
		}
		val jsTask = tasks.named<org.teavm.gradle.tasks.GenerateJavaScriptTask>("generateJavaScript").get()
		val expectedJsFastAnalysis = !buildFlag("web263.precise")
		val expectedJsOptimization = if (isRelease) OptimizationLevel.BALANCED else OptimizationLevel.NONE
		if (jsTask.fastGlobalAnalysis.get() != expectedJsFastAnalysis
				|| jsTask.optimization.get() != expectedJsOptimization
				|| jsTask.obfuscated.get() != isObfuscated) {
			throw GradleException("JavaScript compiler profile does not match the selected build flags")
		}
		val wasmTask = tasks.named<org.teavm.gradle.tasks.GenerateWasmGCTask>("generateWasmGC").get()
		val expectedWasmFastAnalysis = !buildFlag("web263.precise")
		if (wasmTask.fastGlobalAnalysis.get() != expectedWasmFastAnalysis
				|| wasmTask.optimization.get() != wasmGCOptimization
				|| wasmTask.obfuscated.get() != isObfuscated
				|| wasmTask.targetFileName.get() != wasmGCTargetFile
				|| wasmTask.mainClass.get() != wasmGCMainClass) {
			throw GradleException("WasmGC compiler profile lost its size settings")
		}
		println("compiler profiles verified: js fast=${jsTask.fastGlobalAnalysis.get()} "
			+ "optimization=${jsTask.optimization.get()} obfuscated=${jsTask.obfuscated.get()}; "
			+ "wasm-gc fast=${wasmTask.fastGlobalAnalysis.get()} "
			+ "optimization=${wasmTask.optimization.get()} obfuscated=${wasmTask.obfuscated.get()} "
			+ "main=${wasmTask.mainClass.get()} output=${wasmTask.targetFileName.get()}")
	}
}

tasks.named<org.teavm.gradle.tasks.CopyWasmGCRuntimeTask>("copyWasmGCRuntime") {
	obfuscated.set(false)
}

extra["wasmRuntimeFiles"] = listOf(wasmGCClientFile, wasmGCServerFile, wasmGCGenFile)
extra["wasmGCTargetFile"] = wasmGCTargetFile
apply(from = web263.resolve("wasm-runtime-patch.gradle.kts"))

val patchWasmGCRuntime = tasks.named("patchWasmGCRuntime")
tasks.named("copyWasmGCRuntime") {
	finalizedBy(patchWasmGCRuntime)
}

tasks.named("buildWasmGC") {
	finalizedBy(patchWasmGCRuntime)
}
