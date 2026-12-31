// minecraft-web by chiikabu (https://github.com/chiikabu)

val teaVMVersion: String by extra
val hostJavac: Provider<JavaCompiler> by extra
val hostLauncher: Provider<JavaLauncher> by extra
val patchedJar: Task.(FileCollection, String, List<String>, FileTree?) -> Unit by extra

val classlibSource by extra(configurations.detachedConfiguration(
	dependencies.create("org.teavm:teavm-classlib:$teaVMVersion")
).apply { isTransitive = false })

tasks.register<Exec>("compileSunMisc") {
	val outDir = layout.buildDirectory.dir("sunmisc-classes")
	val hostPkgSources = fileTree("src/main/java") { include("sun/**/*.java", "javax/**/*.java") }
	inputs.files(hostPkgSources).withPathSensitivity(PathSensitivity.RELATIVE)
	inputs.files(classlibSource).withPathSensitivity(PathSensitivity.NONE)
	inputs.property("release", 8)
	inputs.property("compiler", hostJavac.map { it.metadata.javaRuntimeVersion })
	outputs.dir(outDir)
	doFirst {
		commandLine(
			listOf(
				hostJavac.get().executablePath.asFile.absolutePath,
				"--release", "8", "-nowarn",
				"-cp", classlibSource.singleFile.absolutePath,
				"-d", outDir.get().asFile.absolutePath
			) + hostPkgSources.files.map { it.absolutePath }
		)
	}
}

val replacedClasslibClasses = listOf(
	"org/teavm/classlib/java/io/TFile",
	"org/teavm/classlib/java/io/TBufferedReader",
	"org/teavm/classlib/java/io/TReader",
	"org/teavm/classlib/java/io/TRandomAccessFile",
	"org/teavm/classlib/java/io/TFilterOutputStream",
	"org/teavm/classlib/java/nio/TByteBuffer",
	"org/teavm/classlib/java/nio/TByteBufferImpl",
	"org/teavm/classlib/java/nio/TByteBufferNative",
	"org/teavm/classlib/impl/console/JsConsolePrintStream",
	"org/teavm/classlib/java/util/TFormatter",
	"org/teavm/classlib/java/util/TObjects",
	"org/teavm/classlib/java/util/TOptional",
	"org/teavm/classlib/java/util/TOptionalDouble",
	"org/teavm/classlib/java/util/TOptionalInt",
	"org/teavm/classlib/java/util/TOptionalLong",
	"org/teavm/classlib/java/util/TAbstractMap",
	"org/teavm/classlib/java/util/TCollections",
	"org/teavm/classlib/java/util/TArrayDeque",
	"org/teavm/classlib/java/util/stream/impl/TSimpleStreamSpliterator",
	"org/teavm/classlib/java/util/stream/impl/TSimpleStreamImpl",
	"org/teavm/classlib/java/util/TUUID",
	"org/teavm/classlib/java/util/TDate",
	"org/threeten/bp/Duration",
	"org/teavm/classlib/java/util/TTemplateCollections",
	"org/teavm/classlib/java/lang/TCharacter",
	"org/teavm/classlib/java/lang/TInteger",
	"org/teavm/classlib/java/lang/TLong",
	"org/teavm/classlib/java/lang/TMath",
	"org/teavm/classlib/java/lang/TSystem",
	"org/teavm/classlib/java/lang/TRuntime",
	"org/teavm/classlib/java/util/concurrent/TConcurrentHashMap",
	"org/teavm/classlib/java/util/concurrent/atomic/TAtomicInteger",
	"org/teavm/classlib/java/util/stream/TStream",
	"org/teavm/classlib/java/util/stream/TStreamSupport",
	"org/teavm/classlib/java/lang/TClass",
	"org/teavm/classlib/java/lang/TClassLoader",
	"org/teavm/classlib/java/lang/TStackTraceElement",
	"org/teavm/classlib/java/util/TSpliterators",
	"org/teavm/classlib/java/util/TBase64",
	"org/teavm/classlib/java/lang/annotation/TElementType",
	"org/teavm/classlib/java/util/TServiceLoader",
	"org/teavm/classlib/java/lang/invoke/TMethodHandles",
	"org/teavm/classlib/java/lang/invoke/TMethodHandle",
	"org/teavm/classlib/java/lang/invoke/TMethodType",
	"org/teavm/classlib/java/lang/reflect/TType",
	"org/teavm/classlib/java/lang/TSecurityManager",
	"org/teavm/classlib/java/lang/TThread",
	"org/teavm/classlib/java/lang/ref/TReferenceQueue",
	"org/teavm/classlib/java/security/TSecureRandom",
	"org/teavm/classlib/java/net/TURL",
	"org/teavm/classlib/java/util/TLocale",
	"org/teavm/classlib/java/util/TProperties",
	"org/teavm/classlib/java/util/zip/TDeflater",
	"org/teavm/classlib/java/util/zip/TInflater",
	"org/teavm/classlib/java/util/zip/TZipFile"
)

val gsonSource = configurations.detachedConfiguration(
	dependencies.create("com.google.code.gson:gson:2.15.0")
).apply { isTransitive = false }

fun classFiles(classes: List<String>) = classes.flatMap { listOf("$it.class", "$it\$*.class") }

tasks.register("patchGson") {
	inputs.property("patchRev", 5)
	val replaced = listOf(
		"com/google/gson/internal/bind/TypeAdapters",
		"com/google/gson/internal/sql/SqlTypesSupport",
		"com/google/gson/internal/UnsafeAllocator",
		"com/google/gson/internal/reflect/ReflectionHelper",
		"com/google/gson/internal/ReflectionAccessFilterHelper"
	)
	patchedJar(gsonSource, "patched-gson/gson-2.15.0-patched.jar", classFiles(replaced), null)
	outputs.cacheIf { true }
}

val guavaSource = configurations.detachedConfiguration(
	dependencies.create("com.google.guava:guava:33.8.0-jre")
).apply { isTransitive = false }

tasks.register("patchGuava") {
	inputs.property("patchRev", 2)
	patchedJar(guavaSource, "patched-guava/guava-33.8.0-jre-patched.jar",
		listOf("com/google/common/util/concurrent/AbstractFutureState*.class"), null)
	outputs.cacheIf { true }
}

val dfuSource = configurations.detachedConfiguration(
	dependencies.create("com.mojang:datafixerupper:11.0.22")
).apply { isTransitive = false }

val flipDfu = tasks.register("flipDfu") {
	val flipped = layout.buildDirectory.file("flipped-dfu/datafixerupper-11.0.22-flipped.jar")
	inputs.files(dfuSource).withPathSensitivity(PathSensitivity.NONE)
	inputs.property("targetMajor", 68)
	outputs.file(flipped)
	outputs.cacheIf { true }
	doLast {
		val outFile = flipped.get().asFile
		outFile.parentFile.mkdirs()
		val part = outFile.resolveSibling(outFile.name + ".part")
		val archiveTime = java.time.LocalDateTime.of(1980, 2, 1, 0, 0)
		try {
			java.util.zip.ZipOutputStream(part.outputStream().buffered()).use { out ->
				java.util.zip.ZipFile(dfuSource.singleFile).use { zip ->
					for (entry in zip.entries().asSequence().sortedBy { it.name }) {
						val bytes = if (entry.isDirectory) ByteArray(0) else zip.getInputStream(entry).use { it.readBytes() }
						if (!entry.isDirectory && entry.name.endsWith(".class") && bytes.size > 8) {
							val major = ((bytes[6].toInt() and 0xff) shl 8) or (bytes[7].toInt() and 0xff)
							if (major == 69) {
								bytes[6] = 0
								bytes[7] = 68
							}
						}
						out.putNextEntry(java.util.zip.ZipEntry(entry.name).apply {
							method = java.util.zip.ZipEntry.STORED
							setTimeLocal(archiveTime)
							size = bytes.size.toLong()
							crc = java.util.zip.CRC32().apply { update(bytes) }.value
						})
						if (bytes.isNotEmpty()) out.write(bytes)
						out.closeEntry()
					}
				}
			}
			java.nio.file.Files.move(part.toPath(), outFile.toPath(),
				java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
		} finally {
			java.nio.file.Files.deleteIfExists(part.toPath())
		}
	}
}

val dfuPatchAsm = configurations.detachedConfiguration(
	dependencies.create("org.ow2.asm:asm:9.10.1")
).apply { isTransitive = false }

// DFU Codec.of(Encoder, Decoder), xmap, comapFlatMap, flatComapMap, and flatXmap eagerly build
// recursive toString() names at codec construction time (unlike MapCodec which uses a lazy Supplier).
// Patch Codec.class to delegate those five factories to LazyNamedCodec so names are only formatted
// if toString() is actually called.
val prepareDfuPatch = tasks.register<Sync>("prepareDfuPatch") {
	val sources = rootProject.file("gradle/web263/tools/dfu")
	val outDir = layout.buildDirectory.dir("dfu-patch-source")
	inputs.property("patchRev", 1)
	inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE)
	outputs.dir(outDir)
	from(sources)
	into(outDir)
}

val compileDfuPatch = tasks.register<JavaCompile>("compileDfuPatch") {
	dependsOn(flipDfu)
	javaCompiler.set(hostJavac)
	source(prepareDfuPatch)
	classpath = files(flipDfu) + dfuPatchAsm
	destinationDirectory.set(layout.buildDirectory.dir("dfu-patch-tool-classes"))
	options.release.set(24)
}

val applyDfuPatch = tasks.register<JavaExec>("applyDfuPatch") {
	dependsOn(compileDfuPatch, flipDfu)
	inputs.files(flipDfu).withPathSensitivity(PathSensitivity.NONE)
	inputs.files(compileDfuPatch).withPathSensitivity(PathSensitivity.RELATIVE)
	val outDir = layout.buildDirectory.dir("dfu-patched-classes")
	outputs.dir(outDir)
	classpath(compileDfuPatch, dfuPatchAsm)
	mainClass.set("PatchDfuCodec")
	javaLauncher.set(hostLauncher)
	doFirst {
		setArgs(listOf(
			flipDfu.get().outputs.files.singleFile.absolutePath,
			compileDfuPatch.get().destinationDirectory.get().asFile.absolutePath,
			outDir.get().asFile.absolutePath
		))
	}
}

tasks.register("patchDfu") {
	dependsOn(flipDfu)
	inputs.property("patchRev", 2)
	patchedJar(files(flipDfu), "patched-dfu/datafixerupper-11.0.22-patched.jar",
		listOf("com/mojang/serialization/Codec.class"), files(applyDfuPatch).asFileTree)
	outputs.cacheIf { true }
}

val viaversionSource = configurations.detachedConfiguration(
	dependencies.create("com.viaversion:viaversion-common:5.13.2")
).apply { isTransitive = false }

val viaPatchAsm = configurations.detachedConfiguration(
	dependencies.create("org.ow2.asm:asm:9.10.1"),
	dependencies.create("org.ow2.asm:asm-commons:9.10.1")
).apply { isTransitive = false }

val prepareViaVersionPatch = tasks.register<Sync>("prepareViaVersionPatch") {
	val sources = rootProject.file("gradle/web263/tools/viaversion")
	val outDir = layout.buildDirectory.dir("viaversion-patch-tool")
	inputs.property("patchRev", 8)
	inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE)
	outputs.dir(outDir)
	from(sources)
	into(outDir)
}

val compileViaVersionPatch = tasks.register<JavaCompile>("compileViaVersionPatch") {
	source(prepareViaVersionPatch)
	classpath = viaPatchAsm
	destinationDirectory.set(layout.buildDirectory.dir("viaversion-patch-tool-classes"))
	options.release.set(17)
}

val patchedViaVersionJar by extra(layout.buildDirectory.file("patched-viaversion/viaversion-common-5.13.2-patched.jar"))
val viaVersionAssetsDir = layout.buildDirectory.dir("viaversion-assets")

// The ViaVersion tool assigns current timestamps to its JAR entries. Keep it local.
tasks.register<JavaExec>("patchViaVersion") {
	dependsOn(compileViaVersionPatch)
	inputs.files(viaversionSource).withPathSensitivity(PathSensitivity.NONE)
	inputs.files(compileViaVersionPatch).withPathSensitivity(PathSensitivity.RELATIVE)
	outputs.file(patchedViaVersionJar)
	outputs.dir(viaVersionAssetsDir)
	classpath(compileViaVersionPatch, viaPatchAsm)
	mainClass.set("PatchViaVersion")
	doFirst {
		setArgs(listOf(
			viaversionSource.singleFile.absolutePath,
			patchedViaVersionJar.get().asFile.absolutePath,
			viaVersionAssetsDir.get().asFile.absolutePath
		))
	}
}

tasks.register("patchClasslib") {
	patchedJar(classlibSource, "patched-classlib/teavm-classlib-$teaVMVersion-patched.jar",
		classFiles(replacedClasslibClasses), null)
	outputs.cacheIf { true }
}

configurations.configureEach {
	if (name != classlibSource.name) {
		exclude(group = "org.teavm", module = "teavm-classlib")
		exclude(group = "org.slf4j")
		exclude(group = "org.apache.logging.log4j")
		exclude(group = "com.mojang", module = "logging")
		exclude(group = "org.joml")
		if (name != guavaSource.name) {
			exclude(group = "com.google.guava", module = "guava")
		}
		if (name != gsonSource.name) {
			exclude(group = "com.google.code.gson", module = "gson")
		}
		if (name != dfuSource.name) {
			exclude(group = "com.mojang", module = "datafixerupper")
		}
	}
}
