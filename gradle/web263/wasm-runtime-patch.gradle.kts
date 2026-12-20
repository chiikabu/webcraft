// minecraft-web by chiikabu (https://github.com/chiikabu)

val wasmRuntimeFiles: List<String> by extra
val wasmGCTargetFile: String by extra

fun patchRuntimeFiles() {
		val runtimeDir = file(findProperty("web263.wasmRuntimeDir")?.toString() ?: "javascript-wasm-gc/wasm-gc")
		val runtimes = wasmRuntimeFiles
			.map { runtimeDir.resolve("$it-runtime.js") }
			.filter { it.isFile }
		val currentRuntime = runtimeDir.resolve("$wasmGCTargetFile-runtime.js")
		if (currentRuntime !in runtimes) {
			throw GradleException("WasmGC runtime is missing: ${currentRuntime.name}")
		}
		for (runtime in runtimes) {
			val original = """
        createWeakRef(value, ref, queue) {
            if (queue !== null) {
""".trimStart()
			val fixed = """
        createWeakRef(value, ref, queue) {
            if (value === null) {
                return null;
            }
            if (queue !== null) {
""".trimStart()
			val unpatched = runtime.readText()
			var source = unpatched
			val firstMatch = source.indexOf(original)
			when {
				source.contains(fixed) -> Unit
				firstMatch != source.lastIndexOf(original) ->
					throw GradleException("TeaVM runtime contains more than one createWeakRef factory")
				firstMatch >= 0 -> source = source.replace(original, fixed)
				else -> throw GradleException("TeaVM runtime createWeakRef factory changed; update its null patch")
			}
			val exportsLine = "            context.exports = exports;\n"
			val exportsPublished = exportsLine + "            globalThis.__teavmMemory = exports[\"teavm.memory\"];\n"
			if (!source.contains(exportsPublished)) {
				if (source.indexOf(exportsLine) < 0 || source.indexOf(exportsLine) != source.lastIndexOf(exportsLine)) {
					throw GradleException("TeaVM runtime exports assignment changed; update the linear-memory publish patch")
				}
				source = source.replace(exportsLine, exportsPublished)
			}
			if (!source.contains("function callInFiber(")) {
				val asyncStart = "function asyncImports(imports) {"
				val asyncIdx = source.indexOf(asyncStart)
				if (asyncIdx < 0) {
					throw GradleException("TeaVM runtime asyncImports changed; update the fiber trampoline patch")
				}
				val helper = """
function callInFiber(fn, args) {
    var enter = globalThis.__minecraftEnterFiber;
    if (typeof enter === "function") {
        globalThis.__minecraftFiberPending = {fn: fn, args: args};
        globalThis.__minecraftFiberPendingRet = undefined;
        enter();
        return globalThis.__minecraftFiberPendingRet;
    }
    return fn.apply(null, args);
}

"""
				source = source.substring(0, asyncIdx) + helper + source.substring(asyncIdx)
				source = source.replace(
					"            return setTimeout(() => {\n                fn(instance);\n            }, dt);",
					"            return setTimeout(() => {\n                callInFiber(fn, [instance]);\n            }, dt);"
				)
				val defineMethodOld = """            cls.prototype[name] = new Function("rethrowJavaAsJs", "fn",
                `return function(${'$'}{paramsAsString}) {\n` +
                `    try {\n` +
                `        return fn(${'$'}{['this', params].join(", ")});\n` +
                `    } catch (e) {\n` +
                `        rethrowJavaAsJs(e);\n` +
                `    }\n` +
                `};`
            )(rethrowJavaAsJs, fn);"""
				val defineMethodNew = """            cls.prototype[name] = new Function("rethrowJavaAsJs", "fn", "callInFiber",
                `return function(${'$'}{paramsAsString}) {\n` +
                `    try {\n` +
                `        return callInFiber(fn, [${'$'}{['this', params].join(", ")}]);\n` +
                `    } catch (e) {\n` +
                `        rethrowJavaAsJs(e);\n` +
                `    }\n` +
                `};`
            )(rethrowJavaAsJs, fn, callInFiber);"""
				if (!source.contains(defineMethodOld)) {
					throw GradleException("TeaVM runtime defineMethod changed; update the fiber trampoline patch")
				}
				source = source.replace(defineMethodOld, defineMethodNew)
				source = source.replace(
					"                result = function() {\n                    return instance[propertyName].apply(instance, arguments);\n                }",
					"                result = function() {\n                    return callInFiber(instance[propertyName].bind(instance), Array.from(arguments));\n                }"
				)
			}
			if (!source.contains("userExports.WasmGC.fiberCall")) {
				val hook = """    if (userExports.WasmGC && typeof userExports.WasmGC.fiberCall === "function") {
        globalThis.__minecraftEnterFiber = userExports.WasmGC.fiberCall;
    }
"""
				val marker = "    return teavm;\n}\n\nasync function compileModule"
				val hookAt = source.indexOf(marker)
				if (hookAt < 0) {
					throw GradleException("TeaVM runtime load() tail changed; update the fiberCall hook")
				}
				source = source.substring(0, hookAt) + hook + source.substring(hookAt)
			}
			if (source != unpatched) runtime.writeText(source)
		}
}

// Patch before Gradle snapshots the copy task's outputs. An external edit by
// the finalizer would otherwise invalidate the copy on every invocation.
tasks.named("copyWasmGCRuntime") {
	inputs.property("webRuntimeTarget", wasmGCTargetFile)
	inputs.property("webRuntimeDirectory", project.findProperty("web263.wasmRuntimeDir")?.toString() ?: "")
	doLast { patchRuntimeFiles() }
}

tasks.register("patchWasmGCRuntime") {
	// Also validate hits and direct buildWasmGC invocations.
	doLast { patchRuntimeFiles() }
}
