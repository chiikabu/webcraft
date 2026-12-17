// minecraft-web by chiikabu (https://github.com/chiikabu)

import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.LocalDateTime
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// Retain the Gradle Zip timestamp in local DOS time, independent of the host time zone.
val archiveTime = LocalDateTime.of(1980, 2, 1, 0, 0)

fun ZipOutputStream.store(name: String, bytes: ByteArray) {
	putNextEntry(ZipEntry(name).apply {
		method = ZipEntry.STORED
		setTimeLocal(archiveTime)
		size = bytes.size.toLong()
		crc = CRC32().apply { update(bytes) }.value
	})
	write(bytes)
	closeEntry()
}

fun writePatchedJar(source: File, output: File, excludes: List<String>, overlay: FileTree?) {
	// The only wildcard in these filters is a single '*' in a class filename.
	val exact = excludes.toSet()
	val patterns = excludes.filter { '*' in it }.map { pattern ->
		Regex(pattern.split('*').joinToString("[^/]*") { Regex.escape(it) })
	}
	val replacements = sortedMapOf<String, File>()
	overlay?.visit {
		if (!isDirectory) {
			val name = relativePath.pathString
			check(replacements.put(name, file) == null) { "Duplicate overlay entry $name" }
		}
	}

	output.parentFile.mkdirs()
	val part = output.resolveSibling(output.name + ".part")
	try {
		ZipOutputStream(part.outputStream().buffered()).use { out ->
			// Keep directory entries, including empty directories left by the exclusions.
			val directories = mutableSetOf<String>()
			fun directory(name: String) {
				if (name.isEmpty() || !directories.add(name)) return
				directory(name.substringBeforeLast('/', ""))
				out.store("$name/", byteArrayOf())
			}
			for ((name, file) in replacements) {
				directory(name.substringBeforeLast('/', ""))
				out.store(name, file.readBytes())
			}
			ZipFile(source).use { zip ->
				for (entry in zip.entries().asSequence().sortedBy { it.name }) {
					val name = entry.name
					directory(name.substringBeforeLast('/', ""))
					if (entry.isDirectory || name in exact || patterns.any { it.matches(name) }) continue
					out.store(name, zip.getInputStream(entry).use { it.readBytes() })
				}
			}
		}
		Files.move(part.toPath(), output.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
	} finally {
		Files.deleteIfExists(part.toPath())
	}
}

// Share only Gradle and Kotlin types across the applied scripts. Callers opt into caching
// when their overlays are relocatable. The source archive is read only during execution.
fun configurePatchedJar(task: Task, source: FileCollection, path: String, excludes: List<String>, overlay: FileTree?) {
	val archive = layout.buildDirectory.file(path)
	task.inputs.files(source).withPropertyName("sourceJar").withPathSensitivity(PathSensitivity.NONE)
	task.inputs.property("excludes", excludes)
	if (overlay != null) {
		task.inputs.files(overlay).withPropertyName("overlay").withPathSensitivity(PathSensitivity.RELATIVE)
	}
	task.outputs.file(archive)
	task.doLast {
		writePatchedJar(source.singleFile, archive.get().asFile, excludes, overlay)
	}
}

extra["patchedJar"] = ::configurePatchedJar
