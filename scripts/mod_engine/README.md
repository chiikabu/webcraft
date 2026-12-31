# Java mod engine

Run commands from the repository root. The engine uses local game and library files. Keep generated archives, reconstructed sources and test profiles in the ignored build directory.

See the [26.3 gameplay handoff](GAMEPLAY.md) for the pinned corpus, pack commands and outstanding failures.

## Build a matching set of files

Use the repository's normal 26.3 build environment with the local TeaVM fork, game sources and dependency jars. Link the mod engine with `-Pweb263.modEngine=true :target_teavm_263:generateWasmGC`. This produces `classes263m.wasm` and the matching `engine-table.json`. Wait for the link to complete before preparing the packs.

The following example uses JDK 25. Point `GAME_LIBS` at the directory of game library jars including Commons Compress and JOpt Simple, and `MIXIN_LIBS` at the ASM, Sponge Mixin and MixinExtras jars. The optional Fabric API must match `fabric_api.json`.

```powershell
python -I scripts/mod_engine/prepare.py --jdk $env:JAVA_HOME --jar $env:CLIENT_JAR --libraries $env:GAME_LIBS --mixin-libs $env:MIXIN_LIBS --fabric-api $env:FABRIC_API --out build/mod-engine
node scripts/mod_engine/runtime_selfcheck.mjs --pack build/mod-engine/engine-classes.zip
```

Pass `--mod-engine build/mod-engine` to `scripts/stage_site.py` with the normal site inputs. Serve that directory locally. The plain game module is still required for a site that runs without mods. Rebuild the class packs after changing bridge signatures, patched Java sources, the Mixin runner or game library versions.

Staging converts the two generated ZIP archives to gzipped WCP2 class packs. Each pack shares identical class file UTF-8 constants and keeps a directory for on-demand reads. WCP2 also shares path and constant prefixes, groups tags and operands in separate streams and encodes nearby constant pool references as small offsets. The loader still accepts WCP1 and ZIP. Deploy the staged translator and packs together. User JARs and the inputs to the engine tools stay unchanged. To compare every path and byte with the build inputs and run the translated class checks against the staged download, use

```sh
node scripts/mod_engine/check_class_pack.mjs --engine build/mod-engine --site build/site
node scripts/mod_engine/runtime_selfcheck.mjs --pack build/site/engine/engine-classes.wcp.gz
```

The build reads the target JDK's public `java.compiler` APIs for Mixin and stores the referenced class files separately from the type checker signatures. It also generates a compact character name table from the same JDK. The translator decodes a page of explicit names on demand and creates the reverse index on the first lookup that needs it. The data travels in the game class pack. A legacy pack supports only synthesized block names.

With JDK 25 on PATH, check both executable API behavior and the full range of character names. Use the same engine pack for the direct and fiber comparisons. The strict flag makes the historical character name deviation fail the run.

```sh
node scripts/mod_engine/probe/check_compiler.mjs --pack build/site/engine/mixin-classes.wcp.gz
node scripts/mod_engine/probe/check_names.mjs --pack build/site/engine/engine-classes.wcp.gz
node scripts/mod_engine/probe/check_collections.mjs
node scripts/mod_engine/probe/check_options.mjs --site build/site --libraries "$GAME_LIBS"
node scripts/jdk_parity_selfcheck.mjs --strict --mc-pack build/site/engine/engine-classes.wcp.gz --both
```

`--both` compiles the suites and runs the JVM reference once. The direct and fiber executions use separate VM contexts with fresh copies of the class pack. Each occurrence of a repeated result label must match. A timeout or a missing fiber completion marker fails the command. Omit `--both` for a direct run or replace it with `--fiber` for the interpreter. Set `MOD_HARNESS_JS_DIR=build/site` to exercise the staged translator and bridge.

The probe scripts accept `--translator PATH` to test a specific unminified build. The compiler and character probes also read the ZIP files from `prepare.py`. The name reference is SHA-256 over the UTF-8 JDK name or an empty string for each code point from 0 to 0x10FFFF inclusive, with one LF after each entry.

### Check server startup callbacks

With the locked archives present, pass a target whose graph installs the world pack failure handler. This diagnostic boots the actual staged worker runtime and dispatches a Java exception and a second exception wrapping it through the linked callback. It requires the original objects and cause to survive, no failed mod entrypoints and no unplaced callbacks. It does not start a gameplay world.

```sh
node --stack-size=7500 scripts/mod_engine/probe/check_launcher.mjs --site build/site --target bclib
```

### Check public player identity

```sh
node --stack-size=7500 scripts/mod_engine/probe/check_player_identity.mjs --site build/site
```

This test allocates two players in each staged engine without opening a session. It supplies sample UUIDs and plain names, checks both method-first and field-first reads, and verifies that the bridge returns the same public profile per player with an empty property map. It also checks that the engine exports neither the raw player profile getter nor the user getter. Use a live survival save and reload to test persistence separately.

### Measure translation coverage

Run the compiler against the original Java method bodies in the locked archives. Use an unminified translator from the build you are measuring. Omitting `--translator` uses the working tree. The first run can take several minutes.

```sh
node scripts/mod_corpus.mjs --locked
node --stack-size=4000 scripts/mod_engine/translation_scan.mjs \
  --translator build/site/minecraft-web-jvm-translator.js --out build/translation-report.json
```

The scan verifies every top-level JAR against the lock with SHA-256. It parses all class entries including versioned classes and recursively scans `META-INF/jars/*.jar`. The production emitter must return a new compiled function for the exact method. A rejected class or body fails the command. Check the failure counts and the first examples in `warnings` before interpreting any percentage.

* `all` covers every physical archive in the lock and its bundled libraries. `direct` counts just the classes directly in the target JARs. `bundled` also counts their nested libraries. A library shipped by several mods contributes to each containing archive's totals.
* Divide `compiled` by `bodies` for method coverage. The byte totals measure input bytecode. Abstract and native declarations have no Java bodies. A resource-only archive contributes zero to both sides. `graphErrors` counts targets with at least one scan error anywhere in their dependency graph.
* Cache entries under `build/translation-cache` depend on the archive, translator, scan script and Node version. Repeated runs verify the JAR and cache digests. Use a new `--cache` directory for a fresh comparison.

For a cold scan on a machine with spare cores, add `--jobs 2` (default 1). The parent verifies every locked input, shares nested archive work by SHA-256 and writes complete records. Each worker has its own compiler. Reports preserve archive order and the first failures in ZIP order regardless of worker count. For a cold versus warm comparison use the same cache directory, write different `--out` files and compare them with `cmp`. The command uses no compiler workers when all records are cached. Leave CPU headroom for any simultaneous browser runs.

This measures bytecode compilation only. It does not apply Mixins, link references, check native bindings, initialize classes, execute methods or contribute to the gameplay verdicts.

### Compare translated position traversal with Java

With `MC_JAR` pointing to the 26.3 client and `GAME_LIBS` set as above, compile a small six-neighbor traversal once and run the same bytecode in JDK 25 and the staged server translator. It looks up a moving cursor among immutable positions, revisits offset map keys and checks the layer count, both collection sizes, visit count and position checksum at seven radii.

```sh
node --stack-size=6300 scripts/mod_engine/probe/check_traversal.mjs --site build/site
node --stack-size=6300 scripts/mod_engine/probe/check_traversal.mjs --site build/site --compare build/previous --repeat 12
```

The optional comparison alternates run order at radius 15 after checking both sites against Java. The log reports all samples and medians in milliseconds, using thread CPU time when available or process CPU time otherwise. Use the same Node version and flags for comparisons. This measures the traversal alone. World generation and rendering still need live tests.

### Include the Java mod engine in an offline build

After linking the plain client and preparing the matched mod engine, stage both together. The single-file packager reads the engine declaration from the staged page, checks the engine and pack digests and embeds the same set. It includes the optional pinned Fabric API if present. Install the player's own mods through the Mods screen. A reload selects the engine for both the client and the integrated server.

```sh
python3 build.py site --mod-engine build/mod-engine
python3 scripts/make_offline.py --web site --formats html --variants sound --profile fast --out build/webcraft.html
python3 scripts/mod_engine/test_offline.py
```

A site staged without `--mod-engine` keeps its plain module. A mod-enabled offline build also keeps that module for empty lists and safe mode. Use `?nomods=1` to request a start without mods. Build a fresh offline archive after staging. Reusing a different file's archive could pair outdated startup code and classes with the current engine.

To remove the first-launch Mixin apply from the critical path, run an unseeded offline page once in a headless browser, export its incremental Mixin cache and embed the seed into the final page. Pass the stored mod JARs in the order used by the test profile (the bundled Fabric API is added automatically if it is not passed):

```sh
node scripts/capture_mixin_cache.mjs --url build/webcraft.html --out build/mx-cache.json.gz \
  --jar /path/to/mod.jar --jar /path/to/another-mod.jar
python3 scripts/make_offline.py --web site --formats html --variants sound --profile fast \
  --out build/webcraft-seeded.html --mixin-cache build/mx-cache.json.gz
```

`--chrome` selects a browser binary when Chrome is not on `PATH`. The seed uses the `v16` incremental key and the embedded engine stamp. It is ignored when the engine bytes or mod set change. `capture_mixin_cache.mjs` uses a throwaway profile, so it does not keep installed mods or saves. Regenerate the seed after each engine rebuild or mod change.

### Check migration callbacks and stream collectors

```sh
node --stack-size=6000 scripts/mod_engine/probe/check_migrations.mjs --site build/site
```

The probe loads the staged client, assets, class pack and Wasm GC module. It redirects the original schema builder without changing its code to exercise the dispatch path. It checks that the builder runs once, both accessors work, an old schema is available and version boundaries affect the resulting NBT. It exercises both a translated item conversion and the native structure updater. It also collects a map and a FastUtil set through Java streams. This is a runtime regression check. It supplies no gameplay evidence for a mod.

For a class whose port moved its static setup out of the initializer, `init-reader CLASS NAME_AND_DESCRIPTOR` in `engine.txt` declares a static reader. PortPack checks the fields read by each original accessor against the removed initializer's writes. The original setup and its readers become active only if a Mixin changes the removed initializer or a direct private setup helper. Unmodified classes retain lazy initialization. Rebuild both the engine table and the merged class pack when adding a reader.

### Check native collection subclasses

```sh
node --stack-size=6000 scripts/mod_engine/probe/check_inherited_lists.mjs --site build/site
```

The probe builds a pair of offers in a fresh engine and mixes calls through the game class and the List interface. It verifies the native copy, entry order and identity, indexed insertion, removal and clearing. A successful Java return value alone cannot establish native mutation.

### Check long completion chains

```sh
node scripts/mod_engine/probe/check_futures.mjs
node scripts/mod_engine/probe/check_future_chain.mjs --site build/site
```

With JDK 25 on PATH the first command compares the port's class library with Java across 896 combinations of completion, cancellation, callback and executor outcomes. It also exercises 50,000 dependent stages with a 256 KiB thread stack. The second command loads the staged server in Node and sends success and failure through 4,096 dependent stages crossing the Wasm and JavaScript future adapters. Run it with Node's default stack so a deep recursive chain fails visibly.

### Check translated interface defaults

```sh
node scripts/mod_engine/probe/check_interface_defaults.mjs --site build/site
```

The probe defines small translated interfaces and subclasses with distinct method bodies. It compares direct Java interface calls with the native block state's ticker lookup. It checks the unmodified engine default, more specific defaults, inherited and explicit class overrides, and a conflicting pair that must raise a linkage error. The only state required by the engine getter is its owner block.

### Check factory callbacks and number formatting

```sh
node scripts/mod_engine/probe/check_factories.mjs --site build/site
```

This loads the staged class pack and call table, instantiates the real Wasm GC module and invokes both generic factory overloads before game startup. The callbacks must preserve object identity, run once and leave the formatter in the calling runtime. An explicit transfer then checks all 12 decimal symbol properties supported by TeaVM, changes the source separator and checks the independent copy in the formatter. The returned symbols must format the same grouped decimal in translated Java. Pass `--translator FILE` to compare another compatible translator. For the same check in the running client add `--check-factories` to `live_check.mjs`.

### Replay Mixin verification before creating a world

After preparing a trusted local scenario with the [pack runner](GAMEPLAY.md), replay one side of a pack. Each invocation reads the complete staged distribution and checks archive hashes against the lock and the local index. The optional World Probe is the locally built observer named in the plan. As with live runs, use only your own observer and trusted plans. Pre-launch code runs during loading.

```sh
node --stack-size=6200 scripts/mod_engine/probe/check_weave.mjs \
  --site build/site --plan scripts/mod_engine/cases/content.json --pack town --side server
```

Run again with `--side client` for the client targets. Keep the process stack limit above the V8 stack size. The final JSON includes the distribution digest, inputs, elapsed time, startup and deferred targets, applied count and diagnostics. The command fails if there are no targets, incomplete transformations, restricted targets, loader errors or unresolved verifier exceptions. It does not call main, test the affected methods in play or write a gameplay verdict.

The options probe above checks the argument parser's converter hierarchy, aliases, path conversion and error messages against the JDK running the game library. These classes are also needed to analyze local variables in the server launcher.

### Compare an ImageIO reader with JDK 25

Use the unminified staged engine and the locked corpus. Choose only trusted reader libraries for the JVM reference. Each `--library` names a nested file in the reader archive. The tool checks the archive digests, keeps the reference class path separate from the game and passes the original image bytes to both readers.

```sh
ulimit -s 18000
node --stack-size=7200 scripts/mod_engine/probe/check_images.mjs --site build/site \
    --reader yacl --provider com.twelvemonkeys.imageio.plugins.webp.WebPImageReaderSpi \
    --library common-image-3.12.0.jar --library common-io-3.12.0.jar --library common-lang-3.12.0.jar \
    --library imageio-core-3.12.0.jar --library imageio-metadata-3.12.0.jar --library imageio-webp-3.12.0.jar \
    --assets zoomify --suffix .webp
```

The comparison requires at least one file and one frame per file. It checks every frame's dimensions, image type and all ARGB values, including color channels under zero alpha. Check the actual preview controls separately in a live pack.

### Bake a locked mod's registered shader pipelines

Use the same local site, client JAR and libraries that you plan to stage. Only run captures for trusted mods. Reading a static field executes translated class initializers. From the repository root, select one or more locked targets and a declared static `RenderPipeline` field. This example includes its companion transparency passes.

```sh
node --stack-size=7200 scripts/mod_engine/probe/capture_pipelines.mjs \
  --site build/site --target elytra-trims \
  --field 'dev.kikugie.elytratrims.render.ElytraRenderPipelines#COSMIC' \
  --out build/mod-pipelines.json
python3 scripts/bake_shaders_263.py --jar "$MC_JAR" \
  --version-json "$MC_DIR/versions/26.3/26.3.json" --libraries "$MC_DIR/libraries" \
  --java "$JDK25_HOME/bin/java" --pipeline-data build/mod-pipelines.json \
  --output build/baked-with-mods.bin
```

The probe verifies the locked archive hashes, loads the staged translator and engine, and records each new registration. Repeat `--target` and `--field` for compatible sets. Each capture needs a fresh filename. Keep it private under `build/` because it contains shader sources. The JDK tool reads data from the JSON without loading mod classes into the desktop compiler. It checks all stages against the browser shader implementations, rejects changed source under the same ID and replaces the destination only on success. For independent captures, repeat `--pipeline-data` with disjoint registrations.

Pass `--shader-bake build/baked-with-mods.bin` to `scripts/stage_site.py` and use new gameplay labels for that distribution. The default bake still contains only base pipelines. Capture covers static vertex and fragment registrations using supported layouts, known color and depth states, and base includes. It cannot compile arbitrary changes in the browser. Resource replacements, conflicting source entries and missing stages require investigation. Verify live rendering and gameplay separately.

### Compare Fabric dependency metadata with the JVM

Set `FABRIC_LOADER_JAR` to the same Loader used by the build and use JDK 25 on PATH. Use the locked archives and an unminified staged site.

```sh
node scripts/mod_engine/probe/check_dependencies.mjs --site build/site --corpus
node --stack-size=7200 scripts/mod_engine/probe/check_dependencies.mjs --site build/site \
  --target moogs-structure-lib --target supermartijn642s-core-lib \
  --target leaves-be-gone --target fabric-api --target trade-cycling
```

The first command parses each primary archive independently, including different versions of the same mod. The second loads the specified targets together with their dependencies on the client. Both run a Java fixture against the original Fabric Loader and the translated metadata API. They compare declaration order across dependency kinds, raw ranges, distinct IDs, predicate counts and matches for versions 1.2.3 and 26.3. They also check repeated access and rejected writes to the dependency collection. Neither command grants gameplay credit.

### Verify Mixin callback optimization

Run the ASM fixture with the same Mixin libraries used by `prepare.py`. It checks the resulting Java class with the JVM verifier, keeps both branches of the original handler and rejects unsafe edits.

```bash
mkdir -p build/check-callback
javac --release 21 -proc:none -cp "$MIXIN_LIBS/*" -d build/check-callback \
  scripts/mod_engine/mixin/*.java scripts/mod_engine/probe/CallbackOptimizerCheck.java
java -Xverify:all -cp "build/check-callback:$MIXIN_LIBS/*" net.minecraft.client.web.mixin.CallbackOptimizerCheck
```

The optimizer runs after Sponge validates and applies the injections. For static methods returning references, it can remove the cost of constructing and invoking a private callback if the selected path only evaluates constant guards and returns. The host reads the current Fabric Loader development flag. Uncertain guards, effects on the selected path and other changes to the instruction sequence keep the injection. Every successful fold logs the handler and target. The engine's method access policy applies unchanged.

### Check mod worker startup

The integrated server can report two completed startup steps while the client waits. The first follows the download and decoding of the engine parts. The second follows class loading. Both include the worker's completion time so that a busy page can process queued messages without crediting the delivery delay as progress. Only the normal READY message connects the transport. An idle worker still gets 180 seconds. Replays, out-of-order messages and progress after the deadline earn no extra time.

Run the controller check on a simulated clock and the loader check with a local worker fixture.

```sh
javac --release 25 -proc:none -d build/test-worker-boot \
  target_teavm_263/src/main/java/net/minecraft/client/web/WebWorkerBoot.java \
  scripts/mod_engine/probe/WorkerBootCheck.java
java -cp build/test-worker-boot net.minecraft.client.web.WorkerBootCheck
node --test scripts/mod_engine/worker_boot.test.mjs
```

### Compare Netty channel attributes

After compiling the port, run the same bytecode first against the unmodified game libraries and then with the port classes first. The test uses disconnected local channels. It checks key identity, presence, atomic updates, removal, handler context delegation and isolation between channels.

```sh
classes="$PWD/target_teavm_263/build/classes/java/main"
classlib=$(find "$PWD/build/teavm/maven/org/teavm" -name 'teavm-*-0.12.1-browserport.1.jar' -print | paste -sd ':')
test -f "$classes/io/netty/util/DefaultAttributeMap.class"
javac --release 25 -proc:none -d build/check-channel -cp "$GAME_LIBS/*" scripts/mod_engine/probe/ChannelAttributeCheck.java
java -cp "build/check-channel:$GAME_LIBS/*" org.webcraft.probe.ChannelAttributeCheck
java -cp "build/check-channel:$classes:$classlib:$GAME_LIBS/*" org.webcraft.probe.ChannelAttributeCheck
```

### Check pause menu callbacks

Restored Java menu bodies can query the browser's draft state and dispatch the existing callback when the player leaves a world. Check the two method signatures, absence of field access, peer and class bytes, and the callback's behavior including when the handler throws. Use the matching engine table, class pack and port classes from the same build.

```sh
classes="$PWD/target_teavm_263/build/classes/java/main"
cp="build/check-pause:$classes:build/client-26.3-patched.jar:$GAME_LIBS/*"
javac --release 25 -proc:none -d build/check-pause -cp "$cp" scripts/mod_engine/probe/PauseCallbackCheck.java
java -cp "$cp" PauseCallbackCheck build/mod-engine/engine-table.json build/mod-engine/engine-classes.zip
```

### Compare directory data packs with the native game

After building and staging the mod engine, run this comparison with JDK 25 and the original client and libraries.

```sh
node scripts/mod_engine/probe/check_generated_pack.mjs --site build/site \
  --jdk "$JDK25_HOME" --jar "$MC_JAR" --libraries "$GAME_LIBS"
```

The check writes small synthetic files in a temporary directory and reads them through the game's directory pack implementation. It repeats the same calls against the staged engine on both sides. Direct reads, namespaces, metadata, missing files and listings of nested enchantments, recipes and client assets must agree exactly. The two folders with similar prefixes must stay separate. It does not load a third-party mod or grant gameplay credit.

To isolate depth, filtering, short-circuiting and errors in the virtual file system, run this smaller check after compiling the port.

```sh
set -eu
cp=target_teavm_263/build/classes/java/main
for lib in core interop classlib platform jso;do
  jar=$(find build/teavm/maven/org/teavm/teavm-$lib -name '*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' |head -1)
  cp="$cp:$jar"
done
mkdir -p build/traversal-check
javac -proc:none --release 25 -cp "$cp" -d build/traversal-check scripts/mod_engine/probe/FileTraversal.java
java -cp "build/traversal-check:$cp" FileTraversal
```

### Check a local method in the class pack

Both `local` and `local-port` in `engine.txt` keep a method out of the native call table. Use `local` to run its original bytecode. Use `local-port` for an implementation that must come from the browser build. PortPack rejects a missing browser body or an unmatched original overload for the latter. Test both the woven hook and the actual class pack after rebuilding.

```sh
mkdir -p build/session-hook-check
javac --release 21 -proc:none -cp "$MIXIN_LIBS/*" -d build/session-hook-check \
  scripts/mod_engine/EngineWeaver.java scripts/mod_engine/probe/SessionHookCheck.java
java -cp "build/session-hook-check:$MIXIN_LIBS/*" SessionHookCheck \
  build/mod-engine/engine-classes.zip target_teavm_263/build/mod-engine/engine.jar
```

### Refresh Mixin targets

After weaving once, scan a local corpus or pass additional JAR paths as positional arguments. The scan reads class annotations in nested archives without running mod code. It extends the shared method list, preserving earlier targets and manual rules. Reweave and relink after a change. The engine still enforces its own access rules.

```powershell
python -I scripts/mod_engine/index_hooks.py --jdk $env:JAVA_HOME --mixin-libs $env:MIXIN_LIBS --corpus build/mod-corpus
```

## Verify compatibility

- `node scripts/mod_engine/runtime_selfcheck.mjs` exercises class loader resources, service providers, scheduled tasks and JAR connections. Put the JDK's `jar` tool on PATH.
- `node scripts/mod_engine/check_corpus.mjs --out build/plans` checks selection, environment, game version and missing dependency IDs on both sides for every target in `build/mod-corpus/corpus.json`. The check reads local archives. It does not execute mod code, validate every dependency version range or measure gameplay.
- `node scripts/mod_engine/live_check.mjs --url "http://127.0.0.1:8264/?webgl" --slugs a,b --out build/live --name pair` runs two corpus targets and their dependencies together. Use actual corpus slugs or paths to local JARs. Supply dependencies explicitly for standalone paths. Set `CHROME_PATH` to override the browser executable. Use Node 22 or newer with built-in WebSocket support.
- `node scripts/mod_engine/check_corpus.mjs --live --interact --url "http://127.0.0.1:8264/?webgl" --out build/live-batch --build local-1 --jobs 2 --start 1 --limit 10` runs each selected target separately. Omit the range for a full run. Use `--resume` with the same build label, URL and checks to continue an interrupted run. Choose a new label and output directory whenever the staged files or corpus change.

Use `--interact` with either browser command to give the player a registered item, check the server inventory, open the inventory screen and return to play. The check prefers a modded block that also has an item, then another modded item, then oak planks. Reports record the item ID. A mod that adds no item needs separate testing of its own features. Methods restored from Java bytecode with no matching engine signature are reported under `bytecodeOnly`. A zero call count leaves the check unverified.

For gameplay runs, add `--gameplay-first` to the corpus command. It keeps every target, ordering world generation and content ahead of other mods. Targets tagged for optimization and sets containing them run last. The rank is retained in each report. `--stop-file build/pause` stops launching new profiles after that file appears. Remove the file and use `--resume` on the same build to continue.

Use `--play` to extend the inventory check. The player travels to new terrain, waits for the server to load the chunk, prepares a platform in the temporary world and uses mouse input to place, use and break a block. When the item has no matching block ID, the placement check uses oak planks. Inspect the screenshots and `blockScreen` for container behavior. For packs registering modded biomes, compare `checkedBiome` and `biomeMatches` with the registry samples. A vanilla biome at the sampled location leaves modded biome generation unverified.

The browser check uses a fresh temporary profile, installs the requested JARs in local browser storage, creates a world and checks that the player remains in it. The JSON report records active Java reports, server data packs, dropped mixins, console errors and timings. Inspect the log and screenshots for each failure. A clean start cannot establish that every recipe, input, shader, menu or interaction works.

## Check a block attachment after rotating a structure

An item frame stores both its entity position and its attachment block. When a generated structure produces a distance error, compare the same saved template and the observed placement transform with both data fixers. This probe reads one archive as data and uses the game codecs. No mod classes run in the JVM. The check assumes no mirror and a zero rotation pivot.

Run from the repository root with a JDK 25 toolchain, an absolute client JAR path in `MC_JAR`, the library directory in `GAME_LIBS`, the patched client and a populated corpus cache. This example reproduces the three frames from the beekeeper hut in the apiary run.

```bash
(
set -eu
p="$PWD/build/attachment-check"
mkdir -p "$p/port"
game="$MC_JAR:$GAME_LIBS/*"
src=target_teavm_263/src/main/java
javac -proc:none --release 25 -cp "$game" -d "$p" scripts/mod_engine/probe/AttachmentPositions.java
javac -proc:none --release 25 -cp "$game" -d "$p/port" "$src/net/minecraft/util/datafix/DataFixers.java" "$src/dev/browserport/datafix/LegacyItems.java"
client="$PWD/build/client-26.3-patched.jar"
archive="$PWD/build/mod-corpus/jars/3c6ba4ba36ad5c6e647a5c669c7f33a805831fcb.jar"
cd "$p"
for mode in vanilla port; do
  cp="$p:$game"
  if [ "$mode" = port ]; then cp="$p:$p/port:$client:$GAME_LIBS/*"; fi
  java -XX:ActiveProcessorCount=2 -Xmx1800m -cp "$cp" AttachmentPositions "$mode" "$archive" \
    data/friendsandfoes/structure/beekeeper_hut/hut/wall/wall2.nbt COUNTERCLOCKWISE_90 -120 120 767 >"$mode.log"
  sed -n 's/^.*POSITION /POSITION /p' "$mode.log" >"$mode.txt"
  test "$(wc -l < "$mode.txt")" = 3
done
cmp vanilla.txt port.txt
cat vanilla.txt
)
```

Each line shows the block containing the moved entity, whether its saved attachment would still be within 16 blocks, and the attachment after applying the same transform to the local block. Compare with both the server log and the code that placed the entities. This test cannot certify the mod in a native Fabric environment or earn a gameplay pass.

## Compare translator builds

With a locked `--slugs` list, add `--compile 8192` to compile an evenly spaced sample of methods with bytecode. The sample records the input digest, method count, bytes and exception handlers. It does not initialize the classes or execute the generated functions. The `compileCpuMs` and `compileMs` metrics cover process CPU and elapsed time for compilation only. On Node versions with `process.threadCpuUsage`, `compileThreadMs` isolates CPU time on the calling thread. The `compile_heapUsed` delta includes live wrappers and their captured state.

For a refactor that should leave code generation identical, add `--check-codegen --rounds 1` with `--against` and `--compile`. This replaces compilation timing with a comparison of the JavaScript factory counts and SHA-256 digests across builds. It includes function parameters and hoisted constant references. An input limit above the number of available methods selects them all. This comparison complements the live checks and JDK differential suite.

The field workload reads and writes an inherited field through eight concrete types that also hide it. The checksum includes both the base and hidden values. Run `node --test scripts/mod_engine/field_slots.test.mjs` for duplicate descriptors, Mixin targets, alias changes and cache limits.

The formatting workload combines member names and JVM descriptors with `String.format`. It also exercises argument reuse, padding, numbers, escapes and newlines. Run `node --test scripts/mod_engine/translator_text.test.mjs` for malformed formats, live array changes during conversion, sink ordering and batched name mappings.

Stage both sites with the same settings and keep the old site intact. With JDK 25 and Node 22 or newer, run

```sh
node scripts/mod_engine/bench_translator.mjs \
  --against build/old-site/minecraft-web-jvm-translator.js \
  --translator build/new-site/minecraft-web-jvm-translator.js \
  --against-host build/old-site/minecraft-web-auth-vault.js \
  --host build/new-site/minecraft-web-auth-vault.js \
  --bridge build/new-site/minecraft-web-jvm-bridge.js \
  --slugs natures-compass,waystones,biomes-o-plenty \
  --rounds 6 --out build/translator-comparison.json
```

The runner alternates the order of the two variants, starts a fresh Node process for each sample and checks every workload result against Java. It records wall and CPU times in milliseconds and post-GC memory deltas in bytes. The JSON includes raw samples, medians, archive checksums and translator digests. Omit both paths for a single measurement of the working tree. Omit `--slugs` to run without a corpus. The archive workloads check the lock, plan both sides and parse the primary JARs without running mod code.

Use the same JVM bridge for every sample. The production JDK collection implementation depends on it. The runner loads the working tree bridge by default, reports its installation time separately and checks its digest. Use `--bridge` to select a staged version. The two map workloads cover updating existing keys and inserting new keys through multiple resizes. The second checks iteration order after removals. The array workload allocates varying lengths and checks both initialized and untouched values.

Use the compressed files from staging for release sizes. Node's compressor versions can produce slightly different sizes. Measure real browser loads and gameplay separately. These measurements isolate runtime installation, virtual calls, lambdas, collections, arrays, buffers and class parsing. They cannot establish a change in frame rate or mod compatibility.

The optional host scripts run inside the isolated fixture with no browser storage. They exercise the same name checks used for Java field access in the browser. The atomic workload performs a compare and set and two exchanges on inherited fields for every 32 input elements. Supply only `--host` to use the same script on both sides.

For an access widener workload, add `--pack build/mod-engine/engine-classes.zip` and select mods that widen game classes. The runner reads the Fabric metadata from each primary archive, loads its declared rules and times one pass over the parsed declarations from those archives and the referenced game classes. It requires effective changes and compares a digest of every resulting class, field and method access flag for each sample. The game class pack digest is part of the reported inputs.

Use `--table build/mod-engine/engine-table.json` for client runtime installation with the full call table. The runner measures JSON decoding separately. Startup heap includes the decoded table. After the Java workloads it checks every method descriptor against independently expanded names, invalidating member caches every 2,500 methods, then repeats eight passes over distinct descriptors. The same Java workloads must pass with and without the table. No WebAssembly game or world is started in these measurements.

Run `node scripts/mod_engine/check_table.mjs --engine build/mod-engine` on the matching engine before accepting a translator change. It independently decodes the method descriptors and checks every method and field slot against the exported WebAssembly call tables. Use `--translator path/to/unminified.js` to check a different source. The check uses Node's WebAssembly GC and JS string support.
