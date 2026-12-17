// minecraft-web by chiikabu (https://github.com/chiikabu)

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class FlipClassVersions {
    private static final LocalDateTime ZIP_TIME = LocalDateTime.of(1980, 2, 1, 0, 0);
    private static final byte[] MANIFEST = "Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    public static void main(String[] args) throws IOException {
        Map<String, String> options = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) {
            if (i + 1 == args.length || options.put(args[i], args[i + 1]) != null) {
                throw new IllegalArgumentException("Missing value or duplicate option: " + args[i]);
            }
        }
        boolean fromJar = options.containsKey("--in-jar");
        boolean toJar = options.containsKey("--out-jar");
        Path input = path(options, fromJar ? "--in-jar" : "--in-dir");
        Path output = path(options, toJar ? "--out-jar" : "--out-dir");
        int sourceMajor = major(options, "--source-major");
        int targetMajor = major(options, "--target-major");
        Path excludes = toJar && options.containsKey("--excludes") ? path(options, "--excludes") : null;
        if (!options.isEmpty()) throw new IllegalArgumentException("Unexpected options: " + options.keySet());
        if (input.equals(output) || (!toJar && (input.startsWith(output) || output.startsWith(input)))) {
            throw new IllegalArgumentException("Input and output must not overlap");
        }

        Map<String, byte[]> entries = new TreeMap<>();
        if (fromJar) readJar(input, entries);
        else readDirectory(input, output, entries);
        entries.forEach((name, bytes) -> {
            if (!name.endsWith(".class") || bytes.length <= 8) return;
            int major = (bytes[6] & 0xff) << 8 | (bytes[7] & 0xff);
            if (major == sourceMajor) {
                bytes[6] = (byte) (targetMajor >>> 8);
                bytes[7] = (byte) targetMajor;
            } else if (major > targetMajor) {
                throw new IllegalArgumentException("unexpected class major " + major + " in " + name
                    + "; expected " + sourceMajor);
            }
        });

        // Excluded types may still supply the most specific default method for a retained class.
        BakeDefaultMethods.bake(entries);
        if (toJar) {
            if (excludes != null) entries.keySet().removeIf(exclusions(excludes));
            entries.putIfAbsent(JarFile.MANIFEST_NAME, MANIFEST);
            writeJar(output, entries);
        } else {
            writeDirectory(output, entries);
        }
    }

    private static Path path(Map<String, String> options, String key) {
        String value = options.remove(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return Path.of(value).toAbsolutePath().normalize();
    }

    private static int major(Map<String, String> options, String key) {
        String value = options.remove(key);
        if (value == null) throw new IllegalArgumentException("Missing " + key);
        int major = Integer.parseInt(value);
        if (major < 0 || major > 0xffff) throw new IllegalArgumentException("Invalid " + key + ": " + value);
        return major;
    }

    private static void readJar(Path input, Map<String, byte[]> entries) throws IOException {
        try (ZipFile zip = new ZipFile(input.toFile())) {
            var files = zip.entries();
            while (files.hasMoreElements()) {
                ZipEntry entry = files.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.endsWith(".class")) continue;
                Path path = Path.of(name);
                if (path.getRoot() != null || path.startsWith("..") || name.contains("\\")
                        || !name.equals(path.normalize().toString().replace('\\', '/'))) {
                    throw new IOException("Unsafe class entry: " + name);
                }
                try (var in = zip.getInputStream(entry)) {
                    entries.put(name, in.readAllBytes());
                }
            }
        }
    }

    private static void readDirectory(Path input, Path output, Map<String, byte[]> entries) throws IOException {
        if (!Files.isDirectory(input) || Files.isSymbolicLink(input)) {
            throw new IOException("Expected input directory: " + input);
        }
        try (var paths = Files.walk(input)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                if (path.equals(output)) continue;
                if (Files.isSymbolicLink(path)) throw new IOException("Symlink input: " + path);
                entries.put(input.relativize(path).toString().replace('\\', '/'), Files.readAllBytes(path));
            }
        }
    }

    private static Predicate<String> exclusions(Path file) throws IOException {
        var patterns = Files.readAllLines(file).stream().map(String::strip)
            .filter(line -> !line.isEmpty() && !line.startsWith("#"))
            .map(FlipClassVersions::antPattern).toList();
        if (patterns.isEmpty()) return name -> false;
        // Matching a directory in Gradle also excludes its entire subtree.
        return Pattern.compile("(?:" + String.join("|", patterns) + ")(?:/.*)?").asMatchPredicate();
    }

    // Ant wildcards are segment-local, except for ** as a complete path segment.
    private static String antPattern(String glob) {
        glob = glob.replace('\\', '/');
        if (glob.endsWith("/")) glob += "**";
        StringBuilder regex = new StringBuilder();
        int start = 0;
        for (int i = 0; i < glob.length(); i++) {
            char ch = glob.charAt(i);
            if (ch != '*' && ch != '?') continue;
            regex.append(Pattern.quote(glob.substring(start, i)));
            if ((i == 0 || glob.charAt(i - 1) == '/') && glob.startsWith("**/", i)) {
                regex.append("(?:[^/]+/)*");
                i += 2;
            } else if ((i == 0 || glob.charAt(i - 1) == '/') && glob.substring(i).equals("**")) {
                regex.append(".*");
                i++;
            } else {
                regex.append(ch == '*' ? "[^/]*" : "[^/]");
            }
            start = i + 1;
        }
        return regex.append(Pattern.quote(glob.substring(start))).toString();
    }

    private static void writeJar(Path output, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(output.getParent());
        Path part = Files.createTempFile(output.getParent(), output.getFileName().toString(), ".part");
        try {
            try (var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(part)))) {
                CRC32 crc = new CRC32();
                for (var file : entries.entrySet()) {
                    byte[] bytes = file.getValue();
                    crc.reset();
                    crc.update(bytes);
                    ZipEntry entry = new ZipEntry(file.getKey());
                    entry.setTimeLocal(ZIP_TIME);
                    entry.setMethod(ZipEntry.STORED);
                    entry.setSize(bytes.length);
                    entry.setCrc(crc.getValue());
                    zip.putNextEntry(entry);
                    zip.write(bytes);
                    zip.closeEntry();
                }
            }
            Files.move(part, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private static void writeDirectory(Path output, Map<String, byte[]> entries) throws IOException {
        Map<Path, byte[]> pending = new LinkedHashMap<>();
        Set<Path> directories = new HashSet<>();
        directories.add(output);
        for (var entry : entries.entrySet()) {
            Path file = output.resolve(entry.getKey()).normalize();
            if (!file.startsWith(output) || file.equals(output)) throw new IOException("Unsafe output: " + file);
            pending.put(file, entry.getValue());
            Path dir = file.getParent();
            while (directories.add(dir)) dir = dir.getParent();
        }
        Files.createDirectories(output);
        try (var paths = Files.walk(output)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                if (Files.isSymbolicLink(path)) {
                    Files.delete(path);
                } else if (Files.isDirectory(path)) {
                    if (!directories.contains(path)) Files.delete(path);
                } else if (!pending.containsKey(path)) {
                    Files.delete(path);
                } else if (Arrays.equals(pending.get(path), Files.readAllBytes(path))) {
                    pending.remove(path);
                }
            }
        }
        for (Path dir : directories) Files.createDirectories(dir);
        for (var file : pending.entrySet()) Files.write(file.getKey(), file.getValue());
    }
}
