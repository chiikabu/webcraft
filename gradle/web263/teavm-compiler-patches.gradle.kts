// minecraft-web by chiikabu (https://github.com/chiikabu)

import java.util.zip.CRC32
import java.util.zip.ZipFile

val teaVMVersion: String by extra
val hostJavac: Provider<JavaCompiler> by extra
val patchedJar: Task.(FileCollection, String, List<String>, FileTree?) -> Unit by extra

val teaVMCoreSource = configurations.detachedConfiguration(
	dependencies.create("org.teavm:teavm-core:$teaVMVersion")
).apply { isTransitive = false }
val teaVMCoreSources by extra(configurations.detachedConfiguration(
	dependencies.create("org.teavm:teavm-core:$teaVMVersion:sources")
).apply { isTransitive = false })

val longRuntimePath by extra("org/teavm/backend/javascript/long.js")
val fastAnalyzerPath = "org/teavm/dependency/FastDependencyAnalyzer"
val inferencePath = "org/teavm/model/analysis/ClassInference"
val escapePath = "org/teavm/model/analysis/EscapeAnalysis"
val inliningPath = "org/teavm/model/optimization/Inlining"
val loopAnalyzerPath = "org/teavm/model/optimization/LoopInvariantAnalyzer"
val heapPath = "org/teavm/runtime/heap/Heap"
val emitterPath = "org/teavm/model/emit/ValueEmitter"
val linkagePath = "org/teavm/diagnostics/ReflectionLinkageDiagnostics"
val corePatchClasspath = configurations.detachedConfiguration(
	dependencies.create("org.teavm:teavm-core:$teaVMVersion")
)
val prepareCorePatch = tasks.register("prepareCorePatch") {
	inputs.files(teaVMCoreSources).withPathSensitivity(PathSensitivity.NONE)
	outputs.cacheIf { true }
	val output = layout.buildDirectory.file("compiler-core-source/$fastAnalyzerPath.java")
	outputs.file(output)
	doLast {
		val source = ZipFile(teaVMCoreSources.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry("$fastAnalyzerPath.java")).bufferedReader().readText()
		}
		val before = "ValueType result = ValueType.parseIfPossible(itemName);"
		val after = "ValueType result = degree > 0 ? ValueType.parseIfPossible(itemName) : null;"
		require(source.contains(after) || source.split(before).size == 2) { "TeaVM fast analyzer changed; review the compiler patch" }
		output.get().asFile.apply {
			parentFile.mkdirs()
			writeText(if (source.contains(after)) source else source.replace(before, after))
		}
	}
}
val prepareInferencePatch = tasks.register("prepareInferencePatch") {
	inputs.files(teaVMCoreSources).withPathSensitivity(PathSensitivity.NONE)
	outputs.cacheIf { true }
	val output = layout.buildDirectory.file("compiler-inference-source/$inferencePath.java")
	outputs.file(output)
	doLast {
		var source = ZipFile(teaVMCoreSources.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry("$inferencePath.java")).bufferedReader().readText()
		}.replace("com.carrotsearch.hppc", "org.teavm.hppc")
		for ((variable, block) in listOf("thrownTypeName" to "program.basicBlockAt(callSite.block)", "type" to "currentBlock")) {
			val before = "for (String $variable : methodDep.getThrown().getTypes()) {"
			val after = "for (String $variable : $block.getTryCatchBlocks().isEmpty() ? new String[0] : methodDep.getThrown().getTypes()) {"
			if (source.contains(after)) continue
			require(source.split(before).size == 2) { "TeaVM exception inference changed; review the compiler patch" }
			source = source.replace(before, after)
		}
		output.get().asFile.apply {
			parentFile.mkdirs()
			writeText(source)
		}
	}
}
val prepareEscapePatch = tasks.register("prepareEscapePatch") {
	inputs.files(teaVMCoreSources).withPathSensitivity(PathSensitivity.NONE)
	outputs.cacheIf { true }
	val output = layout.buildDirectory.file("compiler-escape-source/$escapePath.java")
	outputs.file(output)
	doLast {
		val source = ZipFile(teaVMCoreSources.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry("$escapePath.java")).bufferedReader().readText()
		}.replace("com.carrotsearch.hppc", "org.teavm.hppc")
		val before = "for (int successor : graph.outgoingEdges(task.index)) {\n                queue.add(new Task(successor, task.field));\n            }"
		val after = before + "\n            for (int predecessor : graph.incomingEdges(task.index)) {\n                queue.add(new Task(predecessor, task.field));\n            }"
		require(source.contains(after) || source.split(before).size == 2) { "TeaVM escape analysis changed; review the compiler patch" }
		output.get().asFile.apply {
			parentFile.mkdirs()
			writeText(if (source.contains(after)) source else source.replace(before, after))
		}
	}
}
val prepareInliningPatch = tasks.register("prepareInliningPatch") {
	inputs.files(teaVMCoreSources).withPathSensitivity(PathSensitivity.NONE)
	outputs.cacheIf { true }
	val output = layout.buildDirectory.file("compiler-inlining-source/$inliningPath.java")
	outputs.file(output)
	doLast {
		var source = ZipFile(teaVMCoreSources.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry("$inliningPath.java")).bufferedReader().readText()
		}.replace("com.carrotsearch.hppc", "org.teavm.hppc")
		// An interface method with one implementation can still be answered by a JavaScript object (PeerMethods).
		for ((before, after) in listOf(
			"import org.teavm.model.MethodReference;" to "import org.teavm.model.MethodReference;\nimport org.teavm.model.PeerMethods;",
			"    private boolean devirtualization;" to "    private boolean devirtualization;\n    private PeerMethods peers;",
			"DependencyInfo dependencyInfo) {\n        if (classInference == null) {" to
				"DependencyInfo dependencyInfo) {\n        if (peers == null) {\n            peers = new PeerMethods(classes);\n        }\n        if (classInference == null) {",
			"if (implementations.size() == 1) {" to "if (implementations.size() == 1 && peers.call(invoke.getMethod()) == null) {"
		)) {
			require(source.split(before).size == 2) { "TeaVM inlining changed; review the compiler patch: $before" }
			source = source.replace(before, after)
		}
		val field = "private ClassInference classInference;"
		if (source.contains("overflowImplementations")) {
			output.get().asFile.apply { parentFile.mkdirs(); writeText(source) }
			return@doLast
		}
		require(source.split(field).size == 2) { "TeaVM inlining fields changed; review the compiler patch" }
		source = source.replace(field, field + "\n    private Map<MethodReference, Set<MethodReference>> overflowImplementations = new java.util.HashMap<>();")
		val start = source.indexOf("                Set<MethodReference> implementations = new HashSet<>();")
		val end = source.indexOf("                if (implementations.size() == 1 && ", start)
		require(start >= 0 && end > start) { "TeaVM inlining resolution changed; review the compiler patch" }
		val replacement = """|                Set<MethodReference> implementations;
|                if (classInference.isOverflow(invoke.getInstance().getIndex())) {
|                    implementations = overflowImplementations.computeIfAbsent(invoke.getMethod(), reference ->
|                            Devirtualization.implementations(hierarchy, dependencyInfo,
|                                    classes.getClassNames().toArray(new String[0]), reference));
|                } else {
|                    implementations = Devirtualization.implementations(hierarchy, dependencyInfo,
|                            classInference.classesOf(invoke.getInstance().getIndex()), invoke.getMethod());
|                }
|
|""".trimMargin()
		output.get().asFile.apply {
			parentFile.mkdirs()
			writeText(source.substring(0, start) + replacement + source.substring(end))
		}
	}
}
val prepareLoopAnalyzerPatch = tasks.register("prepareLoopAnalyzerPatch") {
	inputs.files(teaVMCoreSources).withPathSensitivity(PathSensitivity.NONE)
	outputs.cacheIf { true }
	val output = layout.buildDirectory.file("compiler-loop-source/$loopAnalyzerPath.java")
	outputs.file(output)
	doLast {
		val source = ZipFile(teaVMCoreSources.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry("$loopAnalyzerPath.java")).bufferedReader().readText()
		}
		val before = "public void visit(CastInstruction insn) {\n        canMove = true;"
		val after = before + "\n        sideEffect = !insn.isWeak();"
		require(source.contains(after) || source.split(before).size == 2) { "TeaVM cast motion changed; review the compiler patch" }
		output.get().asFile.apply {
			parentFile.mkdirs()
			writeText(if (source.contains(after)) source else source.replace(before, after))
		}
	}
}
// Conversions between primitive types in generated code (a method reference that returns a byte where a double or
// a short is wanted): the two directions were swapped, and narrowing worked on the value before it became an int.
val prepareEmitterPatch = tasks.register("prepareEmitterPatch") {
	inputs.files(teaVMCoreSources).withPathSensitivity(PathSensitivity.NONE)
	outputs.cacheIf { true }
	val output = layout.buildDirectory.file("compiler-emitter-source/$emitterPath.java")
	outputs.file(output)
	doLast {
		var source = ZipFile(teaVMCoreSources.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry("$emitterPath.java")).bufferedReader().readText()
		}
		val toInt = "new CastIntegerInstruction(subtype, CastIntegerDirection.TO_INTEGER)"
		val fromInt = "new CastIntegerInstruction(subtype, CastIntegerDirection.FROM_INTEGER)"
		val replacements = listOf(
			"value = value.castFromInteger(subtype);\n            kind = PrimitiveType.INTEGER;" to
				"value = value.castToInteger(subtype);\n            kind = PrimitiveType.INTEGER;",
			"value = pe.newVar(type);\n            insn.setReceiver(value.getVariable());\n            pe.addInstruction(insn);\n\n            IntegerSubtype targetSubtype = convertToIntegerSubtype(targetKind);" to
				"IntegerSubtype targetSubtype = convertToIntegerSubtype(targetKind);\n            value = pe.newVar(targetSubtype != null ? ValueType.INTEGER : type);\n            insn.setReceiver(value.getVariable());\n            pe.addInstruction(insn);\n",
			"value = castFromInteger(targetSubtype);" to "value = value.castFromInteger(targetSubtype);",
			toInt to "@swap@", fromInt to toInt, "@swap@" to fromInt
		)
		for ((before, after) in replacements) {
			require(source.split(before).size == 2) { "TeaVM value emitter changed; review the compiler patch: $before" }
			source = source.replace(before, after)
		}
		output.get().asFile.apply {
			parentFile.mkdirs()
			writeText(source)
		}
	}
}
// The modded engine keeps every method, also the ones whose libraries are not in a browser. Those throw the same
// linkage error as on a JVM when a mod calls them, and the link only lists them.
val prepareLinkagePatch = tasks.register("prepareLinkagePatch") {
	inputs.files(teaVMCoreSources).withPathSensitivity(PathSensitivity.NONE)
	outputs.cacheIf { true }
	val output = layout.buildDirectory.file("compiler-linkage-source/$linkagePath.java")
	outputs.file(output)
	doLast {
		val source = ZipFile(teaVMCoreSources.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry("$linkagePath.java")).bufferedReader().readText()
		}
		val before = "    public void linkageError(CallLocation location, String message, Object... params) {\n"
		val after = "    private boolean lazy;\n\n    public void setLazy(boolean lazy) {\n        this.lazy = lazy;\n    }\n\n" + before +
			"        if (lazy) {\n            warning(location, message, params);\n            return;\n        }\n"
		require(source.split(before).size == 2) { "TeaVM linkage diagnostics changed; review the compiler patch" }
		output.get().asFile.apply {
			parentFile.mkdirs()
			writeText(source.replace(before, after))
		}
	}
}
val prepareHeapPatch = tasks.register("prepareHeapPatch") {
	inputs.files(teaVMCoreSources).withPathSensitivity(PathSensitivity.NONE)
	outputs.cacheIf { true }
	val output = layout.buildDirectory.file("compiler-heap-source/$heapPath.java")
	outputs.file(output)
	doLast {
		var source = ZipFile(teaVMCoreSources.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry("$heapPath.java")).bufferedReader().readText()
		}
		val replacements = listOf(
			"var last = lastFreeRecord();" to "var last = lastRecord();",
			"var amountToGrow = bytes - (last != null ? HeapRecord.size(last) : 0);" to
				"var amountToGrow = bytes + (HeapRecord.isAllocated(last) ? Structure.sizeOf(HeapRecord.class) : -HeapRecord.size(last));",
			"private static boolean tryExtend(int bytes, HeapNode last)" to
				"private static boolean tryExtend(int bytes, HeapRecord last)",
			"if (last != null) {\n            delete(last);\n            last.size += grownBytes;\n            insert(last);" to
				"if (!HeapRecord.isAllocated(last)) {\n            delete((HeapNode) last);\n            last.size += grownBytes;\n            insert((HeapNode) last);",
			"newEmpty.size = grownBytes - Structure.sizeOf(HeapRecord.class);" to
				"newEmpty.size = grownBytes - Structure.sizeOf(HeapRecord.class);\n            newEmpty.previousSize = HeapRecord.size(last);",
			"private static HeapNode lastFreeRecord()" to "private static HeapRecord lastRecord()",
			"result = HeapRecord.isAllocated(record) ? Address.fromInt(0).toStructure() : record;" to "result = record;",
			"return (HeapNode) result;" to "return result;"
		)
		for ((before, after) in replacements) {
			if (source.contains(after)) continue
			require(source.split(before).size == 2) { "TeaVM heap changed; review growth patch: $before" }
			source = source.replace(before, after)
		}
		output.get().asFile.apply {
			parentFile.mkdirs()
			writeText(source)
		}
	}
}
val asyncFinderPath = "org/teavm/model/util/AsyncMethodFinder"
val prepareAsyncFinderPatch = tasks.register("prepareAsyncFinderPatch") {
	inputs.files(teaVMCoreSources).withPathSensitivity(PathSensitivity.NONE)
	outputs.doNotCacheIf("AsyncMethodFinder embeds absolute paths") { true }
	val cutFile = file("async-cut.txt")
	if (cutFile.exists()) inputs.file(cutFile)
	val reportFile = layout.buildDirectory.file("async-report.txt").get().asFile
	inputs.property("reportPath", reportFile.absolutePath)
	inputs.property("cutPath", cutFile.absolutePath)
	val output = layout.buildDirectory.file("compiler-async-source/$asyncFinderPath.java")
	outputs.file(output)
	doLast {
		var source = ZipFile(teaVMCoreSources.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry("$asyncFinderPath.java")).bufferedReader().readText()
		}
		fun swap(before: String, after: String) {
			require(source.split(before).size == 2) { "TeaVM AsyncMethodFinder changed; review the async patch: " + before.take(60) }
			source = source.replace(before, after)
		}
		val reportPath = reportFile.absolutePath.replace("\\", "/")
		val cutPath = cutFile.absolutePath.replace("\\", "/")
		swap("    private boolean hasAsyncMethods;\n", """|    private boolean hasAsyncMethods;
			|    private final Map<MethodReference, MethodReference> web263Parent = new HashMap<>();
			|    private final Map<MethodReference, Integer> web263Via = new HashMap<>();
			|    private final Set<String> web263Cut = web263LoadCut();
			|    private final Map<String, Integer> web263CutHits = new java.util.TreeMap<>();
			|    private final Set<MethodReference> web263CutRefs = new java.util.LinkedHashSet<>();
			|    private int web263ViaSize;
			|    private final Map<MethodReference, List<MethodReference>> web263GatedByCallee = new HashMap<>();
			|    private final Map<MethodReference, Integer> web263GatedTargets = new HashMap<>();
			|    private int web263GatedEdges;
			|
			|    // gate:N stops propagation across call sites with more than N possible targets, unless the
			|    // caller's class name starts with a gate-allow: prefix (thread entry machinery). Lines in async-cut.txt.
			|    private boolean web263Gated(MethodReference callee, MethodReference caller, int targets) {
			|        int limit = Integer.MAX_VALUE;
			|        List<String> allow = new ArrayList<>();
			|        for (String entry : web263Cut) {
			|            if (entry.startsWith("gate:")) {
			|                limit = Integer.parseInt(entry.substring(5).trim());
			|            } else if (entry.startsWith("gate-allow:")) {
			|                allow.add(entry.substring(11).trim());
			|            }
			|        }
			|        if (targets <= limit) {
			|            return false;
			|        }
			|        for (String allowed : allow) {
			|            String owner = caller.getClassName();
			|            if (owner.equals(allowed) || owner.startsWith(allowed + "$")) {
			|                return false;
			|            }
			|        }
			|        web263GatedEdges++;
			|        List<MethodReference> callers = web263GatedByCallee.computeIfAbsent(callee, k -> new ArrayList<>());
			|        if (callers.size() < 6) {
			|            callers.add(caller);
			|        }
			|        web263GatedTargets.merge(callee, targets, Math::max);
			|        return true;
			|    }
			|
			|    private static Set<String> web263LoadCut() {
			|        Set<String> cut = new HashSet<>();
			|        try {
			|            java.nio.file.Path path = java.nio.file.Paths.get("$cutPath");
			|            if (java.nio.file.Files.exists(path)) {
			|                for (String line : java.nio.file.Files.readAllLines(path)) {
			|                    line = line.trim();
			|                    if (!line.isEmpty() && !line.startsWith("#")) {
			|                        cut.add(line);
			|                    }
			|                }
			|            }
			|        } catch (java.io.IOException e) {
			|            throw new RuntimeException(e);
			|        }
			|        return cut;
			|    }
			|
			|    private String web263CutEntry(MethodReference ref) {
			|        if (web263Cut.isEmpty()) {
			|            return null;
			|        }
			|        String full = ref.toString();
			|        if (web263Cut.contains(full)) {
			|            return full;
			|        }
			|        String named = ref.getClassName() + "." + ref.getName();
			|        if (web263Cut.contains(named)) {
			|            return named;
			|        }
			|        String wholeClass = ref.getClassName() + ".*";
			|        return web263Cut.contains(wholeClass) ? wholeClass : null;
			|    }
			|
			|    private void web263Report() {
			|        Map<MethodReference, List<MethodReference>> children = new HashMap<>();
			|        List<MethodReference> seeds = new ArrayList<>();
			|        for (Map.Entry<MethodReference, MethodReference> e : web263Parent.entrySet()) {
			|            if (e.getValue() == null) {
			|                seeds.add(e.getKey());
			|            } else {
			|                children.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
			|            }
			|        }
			|        Map<MethodReference, Integer> size = new HashMap<>();
			|        java.util.ArrayDeque<MethodReference> order = new java.util.ArrayDeque<>();
			|        java.util.ArrayDeque<MethodReference> work = new java.util.ArrayDeque<>(seeds);
			|        while (!work.isEmpty()) {
			|            MethodReference m = work.pop();
			|            order.push(m);
			|            for (MethodReference c : children.getOrDefault(m, List.of())) {
			|                work.push(c);
			|            }
			|        }
			|        for (MethodReference m : order) {
			|            int s = 1;
			|            for (MethodReference c : children.getOrDefault(m, List.of())) {
			|                s += size.getOrDefault(c, 1);
			|            }
			|            size.put(m, s);
			|        }
			|        // Polymorphic entries: an async callee that reached callers through call sites with more than one target.
			|        Map<MethodReference, int[]> poly = new HashMap<>();
			|        int viaPolymorphic = 0;
			|        for (Map.Entry<MethodReference, MethodReference> e : web263Parent.entrySet()) {
			|            Integer via = web263Via.get(e.getKey());
			|            if (e.getValue() != null && via != null && via > 1) {
			|                viaPolymorphic++;
			|                int[] agg = poly.computeIfAbsent(e.getValue(), k -> new int[3]);
			|                agg[0]++;
			|                agg[1] += size.getOrDefault(e.getKey(), 1);
			|                agg[2] = Math.max(agg[2], via);
			|            }
			|        }
			|        StringBuilder out = new StringBuilder();
			|        out.append("async methods: ").append(asyncMethods.size()).append("\n");
			|        out.append("async family methods: ").append(asyncFamilyMethods.size()).append("\n");
			|        out.append("hasAsyncMethods (monitors seed): ").append(hasAsyncMethods).append("\n");
			|        out.append("first reached through a polymorphic call site: ").append(viaPolymorphic).append("\n");
			|        out.append("cut list: ").append(web263Cut).append("\n");
			|        out.append("cut hits: ").append(web263CutHits).append("\n");
			|        out.append("gated edges: ").append(web263GatedEdges).append(" (suspending callee -> caller, through a call site with many targets)\n");
			|        for (Map.Entry<MethodReference, List<MethodReference>> g : web263GatedByCallee.entrySet()) {
			|            out.append("  gated ").append(g.getKey()).append("   targets<=").append(web263GatedTargets.get(g.getKey()))
			|                    .append("   e.g. ").append(g.getValue()).append("\n");
			|        }
			|        // Every caller of a cut method, two levels up: these call sites can no longer suspend.
			|        for (MethodReference cut : web263CutRefs) {
			|            CallGraphNode node = callGraph.getNode(cut);
			|            out.append("\n== callers of cut method ").append(cut).append("\n");
			|            if (node == null) {
			|                continue;
			|            }
			|            for (CallSite site : node.getCallerCallSites()) {
			|                for (CallGraphNode caller : site.getCallers()) {
			|                    out.append("  ").append(caller.getMethod()).append("   targets=").append(site.getCalledMethods().size()).append("\n");
			|                    java.util.Set<String> up = new java.util.TreeSet<>();
			|                    for (CallSite upSite : caller.getCallerCallSites()) {
			|                        for (CallGraphNode upCaller : upSite.getCallers()) {
			|                            up.add(upCaller.getMethod().toString());
			|                        }
			|                    }
			|                    for (String u : up) {
			|                        out.append("      <- ").append(u).append("\n");
			|                    }
			|                }
			|            }
			|        }
			|        out.append("\n== seeds (subtree size)\n");
			|        seeds.sort((a, b) -> size.get(b) - size.get(a));
			|        for (MethodReference s : seeds) {
			|            out.append(size.get(s)).append("  ").append(s).append("\n");
			|        }
			|        out.append("\n== polymorphic entries: async callee, callers it tainted through multi-target sites, their subtree total, max targets\n");
			|        List<MethodReference> polyList = new ArrayList<>(poly.keySet());
			|        polyList.sort((a, b) -> poly.get(b)[1] - poly.get(a)[1]);
			|        for (MethodReference m : polyList.subList(0, Math.min(150, polyList.size()))) {
			|            int[] agg = poly.get(m);
			|            out.append(agg[1]).append("  callers ").append(agg[0]).append("  targets<=").append(agg[2]).append("  ").append(m)
			|                    .append("  <- ").append(web263Chain(m, 6)).append("\n");
			|        }
			|        out.append("\n== largest subtrees\n");
			|        List<MethodReference> all = new ArrayList<>(size.keySet());
			|        all.sort((a, b) -> size.get(b) - size.get(a));
			|        for (MethodReference m : all.subList(0, Math.min(200, all.size()))) {
			|            out.append(size.get(m)).append("  via ").append(web263Via.get(m)).append("  ").append(m)
			|                    .append("  <- ").append(web263Chain(m, 4)).append("\n");
			|        }
			|        try {
			|            java.nio.file.Files.writeString(java.nio.file.Paths.get("$reportPath"), out.toString());
			|        } catch (java.io.IOException e) {
			|            throw new RuntimeException(e);
			|        }
			|        // JavaScript calls these directly: a call with its frames on the stack cannot be suspended.
			|        StringBuilder entries = new StringBuilder();
			|        for (MethodReference m : asyncMethods) {
			|            if (m.getClassName().startsWith("net.minecraft.client.web.engine.") && !m.getClassName().contains(".peer.")) {
			|                entries.append("\n  ").append(m).append("  <- ").append(web263Chain(m, 8));
			|            }
			|        }
			|        if (entries.length() > 0) {
			|            throw new IllegalStateException("Entries of the engine for JavaScript that may wait:" + entries);
			|        }
			|    }
			|
			|    private String web263Chain(MethodReference m, int hops) {
			|        StringBuilder chain = new StringBuilder();
			|        MethodReference p = web263Parent.get(m);
			|        for (int i = 0; i < hops && p != null; i++) {
			|            chain.append(i == 0 ? "" : " <- ").append(p);
			|            p = web263Parent.get(p);
			|        }
			|        return chain.toString();
			|    }
			|""".trimMargin())
		swap("""        for (Map.Entry<MethodReference, Boolean> entry : new ArrayList<>(asyncFamilyMethods.entrySet())) {
            if (!entry.getValue()) {
                asyncFamilyMethods.remove(entry.getKey());
            }
        }
    }
""", """        for (Map.Entry<MethodReference, Boolean> entry : new ArrayList<>(asyncFamilyMethods.entrySet())) {
            if (!entry.getValue()) {
                asyncFamilyMethods.remove(entry.getKey());
            }
        }
        web263Report();
    }
""")
		swap("""        if (!asyncMethods.add(methodRef)) {
            return;
        }
        CallGraphNode node = callGraph.getNode(methodRef);""", """        String web263Hit = web263CutEntry(methodRef);
        if (web263Hit != null) {
            web263CutHits.merge(web263Hit, 1, Integer::sum);
            web263CutRefs.add(methodRef);
            return;
        }
        if (stack != null && stack.next != null && web263Gated(stack.next.method, methodRef, web263ViaSize)) {
            return;
        }
        if (!asyncMethods.add(methodRef)) {
            return;
        }
        web263Parent.put(methodRef, stack != null && stack.next != null ? stack.next.method : null);
        web263Via.put(methodRef, web263ViaSize);
        CallGraphNode node = callGraph.getNode(methodRef);""")
		swap("""        for (CallSite callSite : node.getCallerCallSites()) {
            for (CallGraphNode caller : callSite.getCallers()) {
                add(caller.getMethod(), new CallStack(caller.getMethod(), stack));""", """        for (CallSite callSite : node.getCallerCallSites()) {
            int web263Targets = callSite.getCalledMethods().size();
            for (CallGraphNode caller : callSite.getCallers()) {
                web263ViaSize = web263Targets;
                add(caller.getMethod(), new CallStack(caller.getMethod(), stack));""")
		output.get().asFile.apply {
			parentFile.mkdirs()
			writeText(source)
		}
	}
}
// compiler-core: interface calls through one array per class, with a way out to objects of JavaScript classes. An
// edits/CLASS.edit file lists pieces of the compiler's source and what replaces them, src/ has the new classes.
val compilerEdits = fileTree("compiler-core/edits") { include("**/*.edit") }
val compilerEditRoot = file("compiler-core/edits")
fun editedClass(edit: File) = edit.relativeTo(compilerEditRoot).invariantSeparatorsPath.removeSuffix(".edit")
val prepareDispatchPatch = tasks.register("prepareDispatchPatch") {
	inputs.files(teaVMCoreSources).withPathSensitivity(PathSensitivity.NONE)
	inputs.files(compilerEdits).withPathSensitivity(PathSensitivity.RELATIVE)
	outputs.cacheIf { true }
	val output = layout.buildDirectory.dir("compiler-dispatch-source")
	outputs.dir(output)
	doLast {
		val change = Regex("(?ms)^<<<<<<<\\n(.*?)^=======\\n(.*?)^>>>>>>>\\n")
		val target = output.get().asFile
		target.deleteRecursively()
		ZipFile(teaVMCoreSources.singleFile).use { zip ->
			for (edit in compilerEdits.files) {
				val path = editedClass(edit)
				var source = zip.getInputStream(zip.getEntry("$path.java")).bufferedReader().readText()
				for (match in change.findAll(edit.readText().replace("\r\n", "\n"))) {
					val (before, after) = match.destructured
					require(source.split(before).size == 2) { "TeaVM changed; review ${edit.name}: " + before.take(120) }
					source = source.replace(before, after)
				}
				target.resolve("$path.java").apply {
					parentFile.mkdirs()
					writeText(source.replace("import com.carrotsearch.hppc.", "import org.teavm.hppc."))
				}
			}
		}
	}
}
val compileCorePatch = tasks.register<JavaCompile>("compileCorePatch") {
	outputs.doNotCacheIf("AsyncMethodFinder embeds absolute paths") { true }
	source(prepareDispatchPatch, fileTree("compiler-core/src") { include("**/*.java") })
	source(prepareCorePatch, prepareInferencePatch, prepareEscapePatch, prepareInliningPatch, prepareLoopAnalyzerPatch, prepareEmitterPatch, prepareLinkagePatch, prepareHeapPatch, prepareAsyncFinderPatch)
	classpath = corePatchClasspath
	destinationDirectory.set(layout.buildDirectory.dir("compiler-core-classes"))
	options.release.set(17)
}

tasks.register("patchTeaVMCore") {
	val families = listOf(inferencePath, escapePath, inliningPath, emitterPath, linkagePath, asyncFinderPath) +
		compilerEdits.files.map(::editedClass).sorted()
	val excludes = listOf(longRuntimePath, "$fastAnalyzerPath.class", "$loopAnalyzerPath.class", "$heapPath.class") +
		families.flatMap { listOf("$it.class", "$it\$*.class") }
	val classes = files(compileCorePatch.flatMap { it.destinationDirectory }).asFileTree
	val runtime = fileTree("compiler-runtime") { include(longRuntimePath) }
	patchedJar(teaVMCoreSource, "patched-teavm-core/teavm-core-$teaVMVersion-patched.jar",
		excludes, classes + runtime)
	outputs.doNotCacheIf("AsyncMethodFinder embeds absolute paths") { true }
}

val teaVMToolingSource = configurations.detachedConfiguration(
	dependencies.create("org.teavm:teavm-tooling:$teaVMVersion")
).apply { isTransitive = false }
val teaVMToolingClasspath = configurations.detachedConfiguration(
	dependencies.create("org.teavm:teavm-tooling:$teaVMVersion")
)
val compileToolingPatch = tasks.register<Exec>("compileToolingPatch") {
	val out = layout.buildDirectory.dir("tooling-patch-classes")
	val toolSource = file("compiler-tooling/org/teavm/tooling/TeaVMTool.java")
	inputs.dir("compiler-tooling").withPathSensitivity(PathSensitivity.RELATIVE)
	inputs.files(teaVMToolingClasspath).withNormalizer(ClasspathNormalizer::class.java)
	inputs.files(teaVMToolingSource).withPathSensitivity(PathSensitivity.NONE)
	inputs.property("release", 17)
	inputs.property("compiler", hostJavac.map { it.metadata.javaRuntimeVersion })
	outputs.dir(out)
	doFirst {
		out.get().asFile.mkdirs()
		commandLine(listOf(
			hostJavac.get().executablePath.asFile.absolutePath,
			"--release", "17", "-nowarn", "-proc:none", "-cp", teaVMToolingClasspath.asPath,
			"-d", out.get().asFile.absolutePath, toolSource.absolutePath
		))
	}
	doLast {
		val daemonPath = "org/teavm/tooling/daemon/BuildDaemon.class"
		val bytes = ZipFile(teaVMToolingSource.singleFile).use { zip ->
			zip.getInputStream(zip.getEntry(daemonPath)).readBytes()
		}
		val from = "-XX:+HeapDumpOnOutOfMemoryError".encodeToByteArray()
		val to = "-XX:-HeapDumpOnOutOfMemoryError".encodeToByteArray()
		check(from.size == to.size)
		var hits = 0
		var i = 0
		while (i <= bytes.size - from.size) {
			var match = true
			var j = 0
			while (j < from.size) {
				if (bytes[i + j] != from[j]) {
					match = false
					break
				}
				j++
			}
			if (match) {
				from.indices.forEach { k -> bytes[i + k] = to[k] }
				hits++
				i += from.size
			} else {
				i++
			}
		}
		check(hits >= 1) { "TeaVM BuildDaemon heap-dump flag missing in $daemonPath" }
		out.get().file(daemonPath).asFile.apply {
			parentFile.mkdirs()
			writeBytes(bytes)
		}
	}
}
tasks.register("patchTeaVMTooling") {
	val excludes = listOf("org/teavm/tooling/TeaVMTool.class", "org/teavm/tooling/TeaVMTool$*.class",
		"org/teavm/tooling/daemon/BuildDaemon.class")
	patchedJar(teaVMToolingSource, "patched-teavm-tooling/teavm-tooling-$teaVMVersion-patched.jar",
		excludes, files(compileToolingPatch).asFileTree)
	outputs.cacheIf { true }
	doLast {
		ZipFile(outputs.files.singleFile).use { zip ->
			val entry = zip.getEntry("org/teavm/tooling/daemon/BuildDaemon.class")
			val bytes = zip.getInputStream(entry).readBytes()
			check(CRC32().apply { update(bytes) }.value == entry.crc) {
				"TeaVM BuildDaemon ZIP checksum mismatch"
			}
		}
	}
}
