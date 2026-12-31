// minecraft-web by chiikabu (https://github.com/chiikabu)
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InnerClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.RecordComponentNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * Class files of the classes this port patches, for mixins: Mojang's bytecode, with the port's in the methods it changed.
 * Arguments: the official jar, the list of changed methods, the output zip, the engine's rules, then jars and folders of
 * the port's classes. Both local rules use bytecode. "local" keeps the original, "local-port" requires the browser body.
 */
public final class PortPack {
	private static final Map<String, byte[]> PORT = new HashMap<>();
	private static final Map<String, byte[]> OFFICIAL = new HashMap<>();
	private static final Map<String, List<String>> FAMILIES = new TreeMap<>();
	private static final Set<String> CHANGED = new HashSet<>();
	/** Members of the port's classes: "owner.name desc". */
	private static final Set<String> PORT_MEMBERS = new HashSet<>();
	private static final Set<String> OFFICIAL_MEMBERS = new HashSet<>();
	/** Nested classes whose number means another class in the port. */
	private static final Set<String> MOVED = new TreeSet<>();
	private static final Map<String, Map<String, String>> LAMBDAS = new TreeMap<>();
	private static final Map<String, List<String>> REPLACED = new TreeMap<>();
	private static final Map<String, List<String>> ADDED = new TreeMap<>();
	/** Official methods retained in the pack whose descriptor no longer exists in the port. */
	private static final Map<String, List<String>> ORIGINAL_ONLY = new TreeMap<>();
	private static final Map<String, Set<String>> CALLERS = new TreeMap<>();
	private static final Map<String, Set<String>> INIT_READERS = new TreeMap<>();
	private static final Map<String, Set<String>> INIT_TRIGGERS = new TreeMap<>();
	private static final Set<String> LOCAL = new HashSet<>();
	private static final Set<String> LOCAL_PORT = new HashSet<>();
	private static int kept, replaced, added, whole, portOnly, dragged;

	private PortPack() {
	}

	public static void main(String[] args) throws IOException {
		Set<String> tops = new TreeSet<>();
		for (String line : Files.readAllLines(Path.of(args[1]))) {
			String[] part = line.split("\t");
			if (part[0].equals("C")) {
				tops.add(part[1]);
			} else {
				CHANGED.add(part[1]);
			}
		}
		for (String line : Files.readAllLines(Path.of(args[3]))) {
			String[] part = line.trim().split("\\s+");
			for (int i = 2; part[0].equals("local") && i < part.length; i++) {
				LOCAL.add(part[1] + "." + part[i]);
			}
			if (part[0].equals("local-port")) {
				if (part.length != 3) throw new IllegalArgumentException("Expected local-port CLASS METHOD");
				tops.add(top(part[1]));
				LOCAL_PORT.add(part[1] + "." + part[2]);
			}
			if (part[0].equals("init-reader")) {
				if (part.length != 3) throw new IllegalArgumentException("Expected init-reader CLASS METHOD_DESCRIPTOR");
				tops.add(top(part[1]));
				INIT_READERS.computeIfAbsent(part[1], key -> new TreeSet<>()).add(part[2]);
			}
		}
		for (int i = 4; i < args.length; i++) {
			read(Path.of(args[i]), tops, PORT);
		}
		for (String rule : LOCAL_PORT) {
			String owner = rule.substring(0, rule.lastIndexOf('.')), name = rule.substring(owner.length() + 1);
			if (LOCAL.contains(rule)) throw new IllegalArgumentException("Conflicting local rules for " + rule);
			if (!PORT.containsKey(owner) || node(PORT.get(owner), 0).methods.stream()
					.noneMatch(m -> m.name.equals(name) && m.instructions.size() > 0)) {
				throw new IllegalArgumentException("Missing local browser body for " + rule);
			}
		}
		read(Path.of(args[0]), tops, OFFICIAL);
		for (Map<String, byte[]> side : List.of(OFFICIAL, PORT)) {
			Set<String> members = side == PORT ? PORT_MEMBERS : OFFICIAL_MEMBERS;
			for (Map.Entry<String, byte[]> entry : side.entrySet()) {
				ClassNode node = node(entry.getValue(), ClassReader.SKIP_CODE);
				node.methods.forEach(method -> members.add(node.name + "." + method.name + " " + method.desc));
				node.fields.forEach(field -> members.add(node.name + "." + field.name + " " + field.desc));
			}
		}
		for (Set<String> names : List.of(OFFICIAL.keySet(), PORT.keySet())) {
			for (String name : names) {
				List<String> family = FAMILIES.computeIfAbsent(top(name), key -> new ArrayList<>());
				if (!family.contains(name)) {
					family.add(name);
				}
			}
		}
		for (String name : new TreeSet<>(OFFICIAL.keySet())) {
			if (PORT.containsKey(name) && !sameClass(node(OFFICIAL.get(name), 0), node(PORT.get(name), 0))) {
				MOVED.add(name);
			}
		}
		Map<String, byte[]> result = new TreeMap<>();
		for (Map.Entry<String, List<String>> family : FAMILIES.entrySet()) {
			for (String name : family.getValue()) {
				byte[] official = OFFICIAL.get(name), port = PORT.get(name);
				if (official == null) {
					portOnly++;
					result.put(name, port);
				} else if (port == null) {
					result.put(name, official);
				} else {
					result.put(name, merge(node(official, 0), node(port, 0)));
				}
			}
		}
		for (String owner : INIT_READERS.keySet()) {
			if (!INIT_TRIGGERS.containsKey(owner)) throw new IllegalArgumentException("No merged initializer in " + owner);
		}
		write(Path.of(args[2]), result);
		System.out.println("classes " + result.size() + ", only in the port " + portOnly + ", taken whole " + whole + ", renumbered " + MOVED.size());
		System.out.println("methods kept " + kept + ", changed " + replaced + ", needing the port's members " + dragged + ", added " + added);
		MOVED.forEach(name -> System.out.println("moved " + name));
	}

	private static void read(Path source, Set<String> tops, Map<String, byte[]> into) throws IOException {
		if (Files.isDirectory(source)) {
			try (Stream<Path> files = Files.walk(source)) {
				for (Path file : (Iterable<Path>) files.filter(path -> path.toString().endsWith(".class"))::iterator) {
					String name = source.relativize(file).toString().replace('\\', '/');
					put(name, tops, into, () -> Files.readAllBytes(file));
				}
			}
			return;
		}
		try (ZipFile zip = new ZipFile(source.toFile())) {
			for (Enumeration<? extends ZipEntry> entries = zip.entries(); entries.hasMoreElements();) {
				ZipEntry entry = entries.nextElement();
				if (entry.getName().endsWith(".class")) {
					put(entry.getName(), tops, into, () -> zip.getInputStream(entry).readAllBytes());
				}
			}
		}
	}

	private interface Bytes {
		byte[] get() throws IOException;
	}

	/** Earlier sources win, as on the class path of the engine's build. */
	private static void put(String file, Set<String> tops, Map<String, byte[]> into, Bytes bytes) throws IOException {
		String name = file.substring(0, file.length() - 6);
		if (tops.contains(top(name)) && !into.containsKey(name)) {
			into.put(name, bytes.get());
		}
	}

	private static String top(String name) {
		int dollar = name.indexOf('$', name.lastIndexOf('/') + 2);
		return dollar < 0 ? name : name.substring(0, dollar);
	}

	private static ClassNode node(byte[] bytes, int flags) {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, flags);
		return node;
	}

	private static boolean sameClass(ClassNode official, ClassNode port) {
		if (!numbered(official.name)) {
			return true;
		}
		return official.superName.equals(port.superName) && official.interfaces.equals(port.interfaces)
			&& String.valueOf(official.outerMethod).equals(String.valueOf(port.outerMethod))
			&& shape(official).equals(shape(port));
	}

	private static Set<String> shape(ClassNode node) {
		Set<String> result = new TreeSet<>();
		node.methods.stream().filter(method -> !method.name.startsWith("lambda$")).forEach(method -> result.add(method.name + method.desc));
		node.fields.forEach(field -> result.add(field.name.startsWith("val$") ? field.desc : field.name + field.desc));
		return result;
	}

	private static boolean numbered(String name) {
		int dollar = name.lastIndexOf('$');
		return dollar > 0 && dollar + 1 < name.length() && Character.isDigit(name.charAt(dollar + 1));
	}

	private static List<String> components(ClassNode node) {
		List<String> result = new ArrayList<>();
		if (node.recordComponents != null) {
			for (RecordComponentNode component : node.recordComponents) {
				result.add(component.name + component.descriptor);
			}
		}
		for (FieldNode field : node.fields) {
			if ((field.access & Opcodes.ACC_ENUM) != 0) {
				result.add(field.name);
			}
		}
		return result;
	}

	private static byte[] merge(ClassNode official, ClassNode port) {
		Map<String, String> names = LAMBDAS.computeIfAbsent(official.name, key -> new TreeMap<>());
		if (!official.superName.equals(port.superName) || !components(official).equals(components(port)) || MOVED.contains(official.name)) {
			whole++;
			port.methods.stream().filter(method -> method.name.startsWith("lambda$")).forEach(method -> names.put(method.name + method.desc, method.name + method.desc));
			return bytes(port);
		}
		Map<String, MethodNode> theirs = new LinkedHashMap<>(), ours = new LinkedHashMap<>();
		official.methods.forEach(method -> theirs.put(method.name + method.desc, method));
		port.methods.forEach(method -> ours.put(method.name + method.desc, method));
		if (INIT_READERS.containsKey(official.name)) indexInitializer(official.name, theirs, ours);
		Lambdas lambdas = new Lambdas(official.name, theirs, ours, names);
		List<MethodNode> methods = new ArrayList<>();
		List<String> changes = REPLACED.computeIfAbsent(official.name, key -> new ArrayList<>());
		for (Map.Entry<String, MethodNode> entry : theirs.entrySet()) {
			if (entry.getValue().name.startsWith("lambda$")) {
				continue;
			}
			MethodNode method = entry.getValue(), other = ours.get(entry.getKey());
			boolean localPort = LOCAL_PORT.contains(official.name + "." + method.name);
			if (localPort && (other == null || other.instructions.size() == 0)) {
				throw new IllegalArgumentException("Missing local browser overload " + official.name + "." + entry.getKey());
			}
			if (other == null) {
				if (method.instructions.size() != 0) {
					ORIGINAL_ONLY.computeIfAbsent(official.name, key -> new ArrayList<>()).add(entry.getKey());
				}
				lambdas.keep(method, null, methods);
				continue;
			}
			boolean changed = localPort || CHANGED.contains(official.name + "." + entry.getKey());
			if (!changed && strays(method, theirs, new HashSet<>())) {
				changed = true;
				dragged++;
			} else if (changed) {
				replaced++;
			} else {
				kept++;
			}
			if (changed && !LOCAL.contains(official.name + "." + method.name)) {
				changes.add(entry.getKey());
				indexCallers(official.name, method, other);
				lambdas.replace(method, other, methods);
			} else {
				method.access = open(method.access, other.access);
				lambdas.keep(method, other, methods);
			}
		}
		for (Map.Entry<String, MethodNode> entry : ours.entrySet()) {
			if (!entry.getValue().name.startsWith("lambda$") && !theirs.containsKey(entry.getKey())) {
				added++;
				ADDED.computeIfAbsent(official.name, key -> new ArrayList<>()).add(entry.getKey());
				lambdas.replace(null, entry.getValue(), methods);
			}
		}
		official.methods = methods;
		official.access = open(official.access, port.access);
		for (String added : port.interfaces) {
			if (!official.interfaces.contains(added)) {
				official.interfaces.add(added);
			}
		}
		Map<String, FieldNode> fields = new LinkedHashMap<>();
		official.fields.forEach(field -> fields.put(field.name + field.desc, field));
		for (FieldNode field : port.fields) {
			FieldNode same = fields.get(field.name + field.desc);
			if (same == null) {
				official.fields.add(field);
			} else {
				same.access = open(same.access, field.access);
				same.value = field.value;
			}
		}
		Set<String> inner = new HashSet<>();
		official.innerClasses.forEach(entry -> inner.add(entry.name));
		for (InnerClassNode entry : port.innerClasses) {
			if (inner.add(entry.name)) {
				official.innerClasses.add(entry);
			}
		}
		if (port.nestMembers != null) {
			official.nestMembers = official.nestMembers == null ? new ArrayList<>() : official.nestMembers;
			for (String member : port.nestMembers) {
				if (!official.nestMembers.contains(member)) {
					official.nestMembers.add(member);
				}
			}
		}
		return bytes(official);
	}

	/** The port may have opened a member; the rest of the flags stay Mojang's. */
	private static int open(int access, int port) {
		int visibility = Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE;
		int result = rank(port) > rank(access) ? access & ~visibility | port & visibility : access;
		return (port & Opcodes.ACC_FINAL) == 0 ? result & ~Opcodes.ACC_FINAL : result;
	}

	private static int rank(int access) {
		return (access & Opcodes.ACC_PUBLIC) != 0 ? 3 : (access & Opcodes.ACC_PROTECTED) != 0 ? 2 : (access & Opcodes.ACC_PRIVATE) != 0 ? 0 : 1;
	}

	/** Whether Mojang's body names something that is gone or means something else in the port. */
	/** A directly corresponding call in two otherwise different versions of
	 * a method. A mixin on the old descriptor needs the caller that used it.
	 * Constructors and lambdas need the full Mixin placement machinery. */
	private static void indexCallers(String owner, MethodNode method, MethodNode port) {
		if (method.name.startsWith("<") || method.name.startsWith("lambda$")) return;
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof InvokeDynamicInsnNode) return;
		}
		for (AbstractInsnNode insn : method.instructions) {
			if (!(insn instanceof MethodInsnNode old) || old.name.startsWith("<")
					|| !gone(old.owner, old.name, old.desc)) continue;
			for (AbstractInsnNode now : port.instructions) {
				if (now instanceof MethodInsnNode call && call.owner.equals(old.owner) && call.name.equals(old.name)
						&& !call.desc.equals(old.desc) && call.getOpcode() == old.getOpcode()) {
					CALLERS.computeIfAbsent(old.owner, key -> new TreeSet<>())
						.add(old.name + old.desc + " " + owner + " " + method.name + method.desc);
					break;
				}
			}
		}
	}

	// Some ports move static setup into a lazy holder. If a Mixin changes
	// the old setup, the listed accessors must see the values it actually
	// produced. Only index a removed initializer, direct calls to private
	// class helpers and readers of the fields it writes. Never infer a hook
	// on the basis of a common method name or run two initializer bodies.
	private static void indexInitializer(String owner, Map<String, MethodNode> original, Map<String, MethodNode> port) {
		String init = "<clinit>()V";
		if (!original.containsKey(init) || port.containsKey(init))
			throw new IllegalArgumentException("Expected a removed initializer in " + owner);
		Set<String> triggers = new TreeSet<>(), fields = new HashSet<>();
		triggers.add(init);
		for (AbstractInsnNode insn : original.get(init).instructions) {
			if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTSTATIC && field.owner.equals(owner))
				fields.add(field.name + " " + field.desc);
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC && call.owner.equals(owner)) {
				String key = call.name + call.desc;
				MethodNode body = original.get(key);
				if (body != null && (body.access & Opcodes.ACC_PRIVATE) != 0 && !port.containsKey(key) && body.instructions.size() > 0)
					triggers.add(key);
			}
		}
		for (String key : INIT_READERS.get(owner)) {
			MethodNode reader = original.get(key), local = port.get(key);
			int forbidden = Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_SYNCHRONIZED;
			if (reader == null || local == null || !reader.desc.startsWith("()") ||
					(reader.access & (Opcodes.ACC_STATIC | forbidden)) != Opcodes.ACC_STATIC ||
					(local.access & (Opcodes.ACC_STATIC | forbidden)) != Opcodes.ACC_STATIC)
				throw new IllegalArgumentException("Expected a static reader " + owner + "." + key);
			boolean reads = false;
			for (AbstractInsnNode insn : reader.instructions) {
				if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC && field.owner.equals(owner)
						&& fields.contains(field.name + " " + field.desc)) reads = true;
			}
			if (!reads) throw new IllegalArgumentException("No initialized field read by " + owner + "." + key);
		}
		INIT_TRIGGERS.put(owner, triggers);
	}

	private static boolean strays(MethodNode method, Map<String, MethodNode> all, Set<String> seen) {
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof FieldInsnNode field && gone(field.owner, field.name, field.desc)) {
				return true;
			}
			if (insn instanceof MethodInsnNode call && gone(call.owner, call.name, call.desc)) {
				return true;
			}
			if (insn instanceof TypeInsnNode type && MOVED.contains(type.desc.replaceAll("^\\[+L|;$", ""))) {
				return true;
			}
			if (insn instanceof MultiANewArrayInsnNode array && MOVED.contains(array.desc.replaceAll("^\\[+L|;$", ""))) {
				return true;
			}
			if (insn instanceof LdcInsnNode constant && constant.cst instanceof org.objectweb.asm.Type type && type.getSort() == org.objectweb.asm.Type.OBJECT
				&& MOVED.contains(type.getInternalName())) {
				return true;
			}
			if (insn instanceof InvokeDynamicInsnNode dynamic) {
				for (Object argument : dynamic.bsmArgs) {
					if (!(argument instanceof Handle handle)) {
						continue;
					}
					if (handle.getName().startsWith("lambda$")) {
						MethodNode body = all.get(handle.getName() + handle.getDesc());
						if (body != null && seen.add(body.name + body.desc) && strays(body, all, seen)) {
							return true;
						}
					} else if (gone(handle.getOwner(), handle.getName(), handle.getDesc())) {
						return true;
					}
				}
			}
		}
		return false;
	}

	private static boolean gone(String owner, String name, String desc) {
		String member = owner + "." + name + " " + desc;
		return MOVED.contains(owner) || OFFICIAL_MEMBERS.contains(member) && PORT.containsKey(owner) && !PORT_MEMBERS.contains(member);
	}

	private static byte[] bytes(ClassNode node) {
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}

	/** Lambda bodies follow the method that makes them; a name means the same body to a mixin as in Mojang's class. */
	private static final class Lambdas {
		private final String owner;
		private final Map<String, MethodNode> theirs;
		private final Map<String, MethodNode> ours;
		/** Name and descriptor in the merged class to those in the port's. */
		private final Map<String, String> names;
		private final Set<String> taken = new HashSet<>();
		private final Set<String> reserved = new HashSet<>();

		Lambdas(String owner, Map<String, MethodNode> theirs, Map<String, MethodNode> ours, Map<String, String> names) {
			this.owner = owner;
			this.theirs = theirs;
			this.ours = ours;
			this.names = names;
			// Mixin selectors may name a lambda without its descriptor. A port-only overload
			// must never masquerade as that target, even when its descriptor is different.
			theirs.values().stream().filter(method -> method.name.startsWith("lambda$")).forEach(method -> reserved.add(method.name));
		}

		/** The lambda bodies a method makes itself, in order. */
		private List<Handle> made(MethodNode method) {
			List<Handle> result = new ArrayList<>();
			for (AbstractInsnNode insn : method.instructions) {
				if (insn instanceof InvokeDynamicInsnNode dynamic) {
					for (Object argument : dynamic.bsmArgs) {
						if (argument instanceof Handle handle && handle.getOwner().equals(owner) && handle.getName().startsWith("lambda$")) {
							result.add(handle);
						}
					}
				}
			}
			return result;
		}

		void keep(MethodNode method, MethodNode other, List<MethodNode> into) {
			into.add(method);
			List<Handle> mine = made(method), port = other == null ? List.of() : made(other);
			for (int i = 0; i < mine.size(); i++) {
				String key = mine.get(i).getName() + mine.get(i).getDesc();
				MethodNode body = theirs.get(key);
				if (body == null || !taken.add(key)) {
					continue;
				}
				MethodNode same = mine.size() == port.size() && compatible(port.get(i), mine.get(i)) ? ours.get(port.get(i).getName() + port.get(i).getDesc()) : null;
				if (same != null) {
					names.put(key, same.name + same.desc);
				}
				keep(body, same, into);
			}
		}

		private static boolean compatible(Handle a, Handle b) {
			return a.getTag() == b.getTag() && a.getDesc().equals(b.getDesc());
		}

		/** Mojang's lambda, or the port's copy of it with captured values added in front. */
		private static boolean fits(Handle model, Handle port) {
			if (model.getTag() != port.getTag()) {
				return false;
			}
			if (model.getDesc().equals(port.getDesc())) {
				return true;
			}
			Type[] expected = Type.getArgumentTypes(model.getDesc()), actual = Type.getArgumentTypes(port.getDesc());
			if (actual.length <= expected.length || !Type.getReturnType(model.getDesc()).equals(Type.getReturnType(port.getDesc()))) {
				return false;
			}
			int skip = actual.length - expected.length;
			for (int i = 0; i < expected.length; i++) {
				if (!expected[i].equals(actual[skip + i])) {
					return false;
				}
			}
			return true;
		}

		/** The index of the matching Mojang lambda, trying the same position first. */
		private int matching(List<Handle> mine, Handle handle, int preferred) {
			for (int pass = 0; pass < 2; pass++) {
				int from = pass == 0 && preferred >= 0 ? preferred : 0;
				int to = pass == 0 && preferred >= 0 ? preferred + 1 : mine.size();
				for (int j = from; j < to; j++) {
					Handle candidate = mine.get(j);
					if (candidate != null && fits(candidate, handle) && !taken.contains(candidate.getName() + candidate.getDesc())) {
						return j;
					}
				}
			}
			return -1;
		}

		void replace(MethodNode method, MethodNode other, List<MethodNode> into) {
			into.add(other);
			List<Handle> mine = method == null ? new ArrayList<>() : made(method), port = made(other);
			Map<String, String> renamed = new HashMap<>();
			boolean paired = mine.size() == port.size();
			for (int i = 0; i < port.size(); i++) {
				Handle handle = port.get(i);
				String key = handle.getName() + handle.getDesc();
				MethodNode body = ours.get(key), model = null;
				if (body == null || renamed.containsKey(key)) {
					continue;
				}
				int j = matching(mine, handle, paired ? i : -1);
				if (j >= 0) {
					Handle candidate = mine.get(j);
					model = theirs.get(candidate.getName() + candidate.getDesc());
					mine.set(j, null);
				}
				String name = model != null ? model.name : handle.getName();
				while (model == null && reserved.contains(name)) {
					name += "$port";
				}
				reserved.add(name);
				taken.add(name + handle.getDesc());
				renamed.put(key, name);
				names.put(name + handle.getDesc(), key);
				MethodNode copy = new MethodNode(Opcodes.ASM9, body.access, name, body.desc, body.signature, body.exceptions.toArray(String[]::new));
				body.accept(copy);
				replace(model, copy, into);
			}
			for (AbstractInsnNode insn : other.instructions) {
				if (insn instanceof InvokeDynamicInsnNode dynamic) {
					dynamic.bsmArgs = Arrays.stream(dynamic.bsmArgs).map(argument -> argument instanceof Handle handle && handle.getOwner().equals(owner)
						&& renamed.containsKey(handle.getName() + handle.getDesc())
							? new Handle(handle.getTag(), owner, renamed.get(handle.getName() + handle.getDesc()), handle.getDesc(), handle.isInterface()) : argument).toArray();
				}
			}
		}
	}

	private static void write(Path file, Map<String, byte[]> classes) {
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
			for (Map.Entry<String, byte[]> entry : classes.entrySet()) {
				store(zip, entry.getKey() + ".class", entry.getValue());
			}
			StringBuilder json = new StringBuilder("{\n");
			String separator = "";
			for (String name : new TreeSet<>(classes.keySet())) {
				json.append(separator).append('"').append(name).append("\":[");
				separator = "";
				for (Map<String, List<String>> kind : List.of(REPLACED, ADDED)) {
					json.append('[');
					for (String method : kind.getOrDefault(name, List.of())) {
						json.append(separator).append('"').append(method).append('"');
						separator = ",";
					}
					json.append("],");
					separator = "";
				}
				json.append('{');
				for (Map.Entry<String, String> lambda : LAMBDAS.getOrDefault(name, Map.of()).entrySet()) {
					json.append(separator).append('"').append(lambda.getKey()).append("\":\"").append(lambda.getValue()).append('"');
					separator = ",";
				}
				json.append("},").append(!OFFICIAL.containsKey(name) ? 2 : REPLACED.containsKey(name) || !PORT.containsKey(name) ? 0 : 1);
				if (ORIGINAL_ONLY.containsKey(name)) {
					json.append(",[\"").append(String.join("\",\"", ORIGINAL_ONLY.get(name))).append("\"]");
					if (CALLERS.containsKey(name)) {
						json.append(",[\"").append(String.join("\",\"", CALLERS.get(name))).append("\"]");
					}
					if (INIT_TRIGGERS.containsKey(name)) {
						if (!CALLERS.containsKey(name)) json.append(",[]");
						json.append(",[\"").append(String.join("\",\"", INIT_TRIGGERS.get(name))).append("\"]");
						json.append(",[\"").append(String.join("\",\"", INIT_READERS.get(name))).append("\"]");
					}
				}
				json.append(']');
				separator = ",\n";
			}
			store(zip, "ported.json", json.append("\n}\n").toString().getBytes(StandardCharsets.UTF_8));
		} catch (IOException error) {
			throw new UncheckedIOException(error);
		}
	}

	private static void store(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
		ZipEntry entry = new ZipEntry(name);
		CRC32 crc = new CRC32();
		crc.update(bytes);
		entry.setMethod(ZipEntry.STORED);
		entry.setSize(bytes.length);
		entry.setCrc(crc.getValue());
		entry.setTime(315532800000L);
		zip.putNextEntry(entry);
		zip.write(bytes);
		zip.closeEntry();
	}
}
