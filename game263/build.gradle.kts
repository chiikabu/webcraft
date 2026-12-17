// minecraft-web by chiikabu (https://github.com/chiikabu)

import groovy.json.JsonSlurper

plugins {
	id("java")
}

@Suppress("UNCHECKED_CAST")
val portConfig = JsonSlurper().parse(rootProject.file("port_version.json")) as Map<String, Any?>
fun portString(name: String) = portConfig[name]?.toString()
	?: throw GradleException("port_version.json is missing $name")
val minecraftVersion = portString("version")
val clientJar = rootProject.file(portString("client_jar"))
val assetIndexId = portString("asset_index_id")
val javaRelease = portString("java_release").toInt()
val sourceClassMajor = portString("source_class_major").toInt()
val targetClassMajor = portString("target_class_major").toInt()

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(javaRelease)
	}
}

tasks.withType<JavaCompile>().configureEach {
	options.release.set(javaRelease)
	options.encoding = "UTF-8"
}

val reconstructedJar = providers.gradleProperty("game263.reconstructedJar").orNull?.let(rootProject::file)
val flippedName = if (reconstructedJar == null) "game263-flipped.jar" else "game263-reconstructed-flipped.jar"
val flippedClasses = layout.buildDirectory.dir(if (reconstructedJar == null) "flipped-classes" else "reconstructed-flipped-classes")
val flippedExcludes = rootProject.file("gradle/game263/flipped-jar-excludes.txt")

val defaultMethodTool: Configuration by configurations.creating
dependencies {
	defaultMethodTool("org.ow2.asm:asm:9.10.1")
	defaultMethodTool("org.ow2.asm:asm-tree:9.10.1")
}
val compileDefaultMethodTool = tasks.register<JavaCompile>("compileDefaultMethodTool") {
	javaCompiler.set(javaToolchains.compilerFor { languageVersion.set(JavaLanguageVersion.of(javaRelease)) })
	source(rootProject.file("scripts/fabric_bake/BakeDefaultMethods.java"),
		rootProject.file("scripts/fabric_bake/FlipClassVersions.java"))
	classpath = defaultMethodTool
	destinationDirectory.set(layout.buildDirectory.dir("default-method-tool/classes"))
}
val defaultMethodLauncher = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(javaRelease)) }

// Both tasks run the same pass. Only explicit directory builds materialize individual classes.
fun Task.configureFlip(toJar: Boolean) {
	val source = reconstructedJar ?: layout.buildDirectory.dir("classes/java/main").get().asFile
	val output = if (toJar) layout.buildDirectory.file("libs/$flippedName").get().asFile else flippedClasses.get().asFile
	val toolClasspath = files(compileDefaultMethodTool.flatMap { it.destinationDirectory }) + defaultMethodTool
	if (reconstructedJar == null) {
		dependsOn(tasks.named("compileJava"))
		inputs.files(source).withPropertyName("inputClasses").withPathSensitivity(PathSensitivity.RELATIVE)
	} else {
		inputs.file(source).withPropertyName("inputJar").withPathSensitivity(PathSensitivity.RELATIVE)
	}
	inputs.property("sourceMode", if (reconstructedJar == null) "dir" else "jar")
	inputs.property("sourceClassMajor", sourceClassMajor)
	inputs.property("targetClassMajor", targetClassMajor)
	inputs.property("javaRelease", javaRelease)
	inputs.files(toolClasspath).withPropertyName("toolClasspath").withNormalizer(ClasspathNormalizer::class.java)
	inputs.file(flippedExcludes).withPropertyName("excludes").withPathSensitivity(PathSensitivity.RELATIVE)
	if (toJar) outputs.file(output).withPropertyName("archiveFile")
	else outputs.dir(output).withPropertyName("classesDirectory")
	outputs.cacheIf { true }

	doLast {
		// A NO-SOURCE compileJava need not create its destination directory.
		val input = if (reconstructedJar == null && !source.exists()) temporaryDir.resolve("empty").apply { mkdirs() }
			else source
		val result = providers.javaexec {
			executable = defaultMethodLauncher.get().executablePath.asFile.absolutePath
			classpath = toolClasspath
			mainClass.set("FlipClassVersions")
			args(if (reconstructedJar == null) "--in-dir" else "--in-jar", input)
			args("--source-major", sourceClassMajor, "--target-major", targetClassMajor)
			if (toJar) args("--out-jar", output, "--excludes", flippedExcludes)
			else args("--out-dir", output)
			isIgnoreExitValue = true
		}
		val exit = result.result.get()
		if (exit.exitValue != 0) logger.error(result.standardError.asText.get())
		exit.assertNormalExitValue()
		result.standardOutput.asText.get().lineSequence()
			.filter { it.startsWith("DEFAULT_METHODS") }.forEach { logger.lifecycle(it) }
	}
}

tasks.register("flipClassVersions") { configureFlip(toJar = false) }
tasks.register("flippedJar") { configureFlip(toJar = true) }
