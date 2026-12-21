// Live mod check: real engine + real jars in an isolated headless Chrome profile.
// node scripts/mod_engine/live_check.mjs --url http://localhost:8264/ --slugs a,b --out <dir> [--name run1]
import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, rmSync, existsSync, copyFileSync } from "node:fs";
import { basename, join, resolve } from "node:path";

import {eventEvidence, isDataOnly, loaderEvidence, logEvidence, stoppedSession, workerReady} from "./loader_evidence.mjs";
import {observeRuntime,runtimeMessage} from "./runtime_events.mjs";
import {testPlacement} from "./placement.mjs";
import {generatedWorld} from "./world_evidence.mjs";
import {sampleWorkerThreads} from "./worker_threads.mjs";
import {selectSuperflat,checkSuperflat} from "./superflat.mjs";
import {readTemplates} from "./template_evidence.mjs";
import {parseVisits, visitWorld} from "./visits.mjs";
import {checkGeneratedBlocks,readGeneratedBlocks} from "./generated_blocks.mjs";
import {craftRecipes,readRecipes} from "./crafting.mjs";
import {readScenario,runScenario} from "./scenario.mjs";
import {screenProbe,openingState,experimentalWorldButton,hoverSlot,tapSlot,pressButton,withModifiers} from "./screen_probe.mjs";
import {readMenus,runMenus} from "./menus.mjs";
import {canvasFrame,displayedFrame,frameCapture} from "./frame_capture.mjs";
import {recordCPU} from "./recording.mjs";
import {InspectorPipe,pipeStdio,attachPage} from "./inspector_pipe.mjs";
import {liveLog,liveBrief} from "./live_log.mjs";
import {checkFeatures,executeCondition,serverQueries,trackReplies} from "./feature_checks.mjs";
import {groupedChecks,saveMembers,saveCrop} from "./shared_save.mjs";
import {readTools,useTools} from "./area_tools.mjs";
import {collectOrbs} from "./orbs.mjs";
import {readCutting,runCutting} from "./stonecutting.mjs";
import {readShaping,runShaping} from "./shaping.mjs";
import {readStatue,runStatue} from "./statue.mjs";
import {readSmithing,runSmithing} from "./smithing.mjs";
import {readGallery,runGallery} from "./gallery.mjs";
import {readHabitat,runHabitat} from "./habitat.mjs";
import {readPasture,checkPasture} from "./pasture.mjs";
import {readWorkshop,runWorkshop} from "./workshop.mjs";
import {readRecovery,testRecovery} from "./recovery.mjs";
import {exerciseMotion,motionPlan} from "./movement.mjs";
import {mineVein,veinTrials} from "./vein.mjs";
import {readHarvest,harvest} from "./harvest.mjs";
import {readUses,useSequence} from "./uses.mjs";
import {readCrops,growCrops} from "./crops.mjs";
import {readEntities,animalCases} from "./animals.mjs";
import {readArmor,equipArmor} from "./armor.mjs";
import {checkDisplay} from "./display.mjs";
import {readStations,runStations} from "./stations.mjs";
import {readMarket,checkMarket} from "./market.mjs";
import {readLandscape,checkLandscape} from "./landscape.mjs";
import {readRoute,travelRoute} from "./routes.mjs";
import {registryExpression,compareRegistries} from "./registry_check.mjs";
import {placeTemplate} from "./attachments.mjs";
import {drawerItem,faceStorage} from "./face_storage.mjs";
import {readTerminal,terminalStorage} from "./terminal.mjs";
import {checkFactories} from "./probe/factories.mjs";
import {checkMigrations,readMigrations} from "./probe/migrations.mjs";
import {checkPairs,readPairs} from "./pairs.mjs";
import {checkSlabs,readSlabs} from "./slabs.mjs";
import {readPortal,testPortal} from "./portal.mjs";
import {readInputs,checkInputs} from "./key_trials.mjs";
import {checkSignals,readSignals} from "./signals.mjs";
import {checkCanopy} from "./canopy.mjs";
import {handlingCases,readHandling} from "./handling.mjs";

const args = process.argv.slice(2);
const opt = (n, d) => { const i = args.indexOf("--" + n); return i < 0 ? d : args[i + 1]; };
const url = opt("url", "http://localhost:8264/");
const repo = resolve(opt("repo", "."));
const outDir = resolve(opt("out", "live-out"));
const runName = opt("name", "run");
const slugs = String(opt("slugs", "")).split(",").map((s) => s.trim()).filter(Boolean);
const scratch = resolve(opt("scratch", outDir));
const settle = Number(opt("settle", "12")) * 1000;
const storage = args.includes("--storage");
const wheel = args.includes("--wheel");
if (wheel && !storage) throw Error("--wheel requires --storage");
const profileStartup = args.includes("--profile-startup");
const profileCreate = args.includes("--profile-create");
const profileJoin = args.includes("--profile-join");
const profileInteractions = args.includes("--profile-interactions");
const profileServer = args.includes("--profile-server");
const profileServerPlay = args.includes("--profile-server-play");
const splitServerProfile = args.includes("--split-server-profile");
const inspectorPipe = args.includes("--inspector-pipe");
if (splitServerProfile && !profileServer && !profileServerPlay) throw Error("No server profile to split");
const profileInterval = Number(opt("profile-us", 2000));
if (!Number.isInteger(profileInterval) || profileInterval < 1000 || profileInterval > 100000)
    throw Error("--profile-us requires a sampling interval from 1000 to 100000 microseconds");
const eventListeners = args.includes("--event-listeners");
const registryCheck = args.includes("--registry-check");
const factories = args.includes("--check-factories");
const migrationsFile = opt("migrations", "");
if (args.includes("--migrations") && !migrationsFile) throw Error("--migrations requires a case file");
const migrations = migrationsFile ? readMigrations(JSON.parse(readFileSync(migrationsFile,"utf8"))) : undefined;
const frames = args.includes("--frame-capture");
const readCanvas = args.includes("--canvas-capture");
const worldProbe = opt("world-probe", "");
const visits = parseVisits(opt("visit", ""));
const surveyDaylight=args.includes("--survey-daylight");
if (surveyDaylight && !visits.some(v=>v.kind==="structure"))
    throw Error("--survey-daylight needs a structure visit");
const superflat = args.includes("--superflat");
if (superflat && !worldProbe) throw Error("--superflat requires --world-probe for terrain checks");
if (superflat && visits.length) throw Error("Use regular terrain for generation visits");
const templateFile = opt("templates", "");
const templateJar = opt("template-jar","");
if (templateJar && !templateFile) throw Error("--template-jar requires --templates");
const placedTemplate = opt("place-template","");
const generatedFile = opt("generated-blocks","");
const generatedBlocks = generatedFile ? readGeneratedBlocks(JSON.parse(readFileSync(generatedFile,"utf8"))) : [];
const dismiss = opt("dismiss-screen", "");
const experimentalWorld = args.includes("--experimental-world");
if (dismiss && !/^[A-Za-z_$][A-Za-z0-9_$]*$/.test(dismiss)) throw Error("Use a simple GUI class name");
if (templateFile && !placedTemplate && !visits.some(v=>v.kind==="structure"))
    throw Error("--templates requires a structure visit or --place-template");
const recipesFile = opt("recipes", "");
const recipes = recipesFile ? readRecipes(JSON.parse(readFileSync(recipesFile,"utf8"))) : [];
const usesFile = opt("uses", "");
const canopy = args.includes("--canopy");
const pairsFile = opt("pairs","");
const pairs = pairsFile ? readPairs(JSON.parse(readFileSync(pairsFile,"utf8"))) : [];
const slabFile=opt("slabs","");
if (args.includes("--slabs") && !slabFile) throw Error("--slabs needs a case file");
const slabs=slabFile ? readSlabs(JSON.parse(readFileSync(slabFile,"utf8"))) : [];
const portalFile=opt("portal","");
if (args.includes("--portal") && (!portalFile || !worldProbe)) throw Error("--portal needs a case file and --world-probe");
const portal=portalFile ? readPortal(JSON.parse(readFileSync(portalFile,"utf8"))) : undefined;
const motionFile=opt("movement","");
if (args.includes("--movement") && !motionFile) throw Error("--movement needs a case file");
const movement=motionFile ? motionPlan(JSON.parse(readFileSync(motionFile,"utf8"))) : undefined;
const veinFile=opt("vein","");
if (args.includes("--vein") && !veinFile) throw Error("--vein needs a case file");
const vein=veinFile ? JSON.parse(readFileSync(veinFile,"utf8")) : undefined;
if (veinFile) veinTrials(vein);
const cuttingFile=opt("stonecutting","");
if (args.includes("--stonecutting") && (!cuttingFile || !superflat || !recipes.length))
    throw Error("--stonecutting needs a case file, --recipes and --superflat");
const stonecutting=cuttingFile ? readCutting(JSON.parse(readFileSync(cuttingFile,"utf8")),recipes) : undefined;
const shapingFile=opt("shaping","");
if (args.includes("--shaping") && (!shapingFile || !superflat || !recipes.length))
    throw Error("--shaping needs a case file, --recipes and --superflat");
const shaping=shapingFile ? readShaping(JSON.parse(readFileSync(shapingFile,"utf8"))) : undefined;
if (shaping && recipes.filter(r=>r.output===shaping.tool && r.count===1 && !r.place && !r.eat).length!==1)
    throw Error("Expected a single crafted shaping tool");
const statueFile=opt("statue","");
if (args.includes("--statue") && (!statueFile || !superflat || !worldProbe))
    throw Error("--statue needs a case file, --superflat and --world-probe");
const statue=statueFile ? readStatue(JSON.parse(readFileSync(statueFile,"utf8"))) : undefined;
const smithFile=opt("smithing","");
if (args.includes("--smithing") && (!smithFile || !superflat))
    throw Error("--smithing needs a case file and --superflat");
const smithing=smithFile ? readSmithing(JSON.parse(readFileSync(smithFile,"utf8"))) : undefined;
const galleryFile=opt("gallery","");
if (args.includes("--gallery") && (!galleryFile || !superflat))
    throw Error("--gallery needs a case file and --superflat");
const gallery=galleryFile ? readGallery(JSON.parse(readFileSync(galleryFile,"utf8"))) : undefined;
const habitatFile=opt("habitat","");
if (args.includes("--habitat") && (!habitatFile || !worldProbe || !superflat))
    throw Error("--habitat needs a case file, --world-probe and --superflat");
const habitat=habitatFile ? readHabitat(JSON.parse(readFileSync(habitatFile,"utf8"))) : undefined;
const pastureFile=opt("pasture","");
if (args.includes("--pasture") && (!pastureFile || !worldProbe || !superflat))
    throw Error("--pasture needs a case file, --world-probe and --superflat");
const pasture=pastureFile ? readPasture(JSON.parse(readFileSync(pastureFile,"utf8"))) : undefined;
const workshopFile=opt("workshop","");
if (args.includes("--workshop") && (!workshopFile || !superflat))
    throw Error("--workshop needs a case file and --superflat");
const workshop=workshopFile ? readWorkshop(JSON.parse(readFileSync(workshopFile,"utf8"))) : undefined;
const recoveryFile=opt("recovery","");
if (args.includes("--recovery") && (!recoveryFile || !worldProbe || !superflat))
    throw Error("--recovery needs a case file, --world-probe and --superflat");
const recovery=recoveryFile ? readRecovery(JSON.parse(readFileSync(recoveryFile,"utf8"))) : undefined;
const xpOrbs=args.includes("--xp-orbs");
const inputFile=opt("key-trials","");
if (args.includes("--key-trials") && !inputFile) throw Error("--key-trials needs a case file");
const keyTrials=inputFile ? readInputs(JSON.parse(readFileSync(inputFile,"utf8"))) : undefined;
const signalsFile = opt("signals","");
const signals = signalsFile ? readSignals(JSON.parse(readFileSync(signalsFile,"utf8"))) : undefined;
const handlingFile = opt("handling","");
const handling = handlingFile ? readHandling(JSON.parse(readFileSync(handlingFile,"utf8"))) : undefined;
const uses = usesFile ? readUses(JSON.parse(readFileSync(usesFile,"utf8"))) : [];
const cropsFile = opt("crops","");
const crops = cropsFile ? readCrops(JSON.parse(readFileSync(cropsFile,"utf8"))) : [];
const harvestFile = opt("harvest","");
if (args.includes("--harvest") && !harvestFile) throw Error("--harvest needs a case file");
const harvesting = harvestFile ? readHarvest(JSON.parse(readFileSync(harvestFile,"utf8"))) : null;
if ((harvesting?.tree || harvesting?.decay) && !worldProbe) throw Error("Tree harvesting requires --world-probe with pose observations");
const entitiesFile = opt("entities", "");
const entities = entitiesFile ? readEntities(JSON.parse(readFileSync(entitiesFile,"utf8"))) : [];
const armorFile = opt("armor","");
const toolsFile = opt("tools","");
if (args.includes("--tools") && !toolsFile) throw Error("--tools needs a case file");
const toolCases = toolsFile ? readTools(JSON.parse(readFileSync(toolsFile,"utf8"))) : [];
if (toolCases.some(c=>recipes.filter(r=>r.output===c.item && r.count===1 && !r.place && !r.eat).length!==1))
    throw Error("--tools requires a matching single-output craft for each tool");
const display = args.includes("--display");
const armor = armorFile ? readArmor(JSON.parse(readFileSync(armorFile,"utf8"))) : [];
const stationsFile = opt("stations","");
const stations = stationsFile ? readStations(JSON.parse(readFileSync(stationsFile,"utf8"))) : [];
const marketFile = opt("market","");
if (args.includes("--market") && !marketFile) throw Error("--market requires a case file");
const market = marketFile ? readMarket(JSON.parse(readFileSync(marketFile,"utf8"))) : undefined;
const landscapeFile = opt("landscape","");
if (args.includes("--landscape") && (!landscapeFile || !worldProbe || superflat))
    throw Error("--landscape needs a case file, --world-probe and regular terrain");
const landscape = landscapeFile ? readLandscape(JSON.parse(readFileSync(landscapeFile,"utf8"))) : undefined;
const routeFile = opt("route","");
const route = routeFile ? readRoute(JSON.parse(readFileSync(routeFile,"utf8"))) : undefined;
const scenarioFile = opt("scenario", "");
const scenario = scenarioFile ? readScenario(readFileSync(scenarioFile,"utf8")) : null;
const menusFile = opt("menus", "");
const menus = menusFile ? readMenus(readFileSync(menusFile,"utf8")) : null;
if (scenario?.clockRate !== undefined && !worldProbe) throw Error("clockRate requires --world-probe");
if (visits.length && !worldProbe) throw Error("--visit requires --world-probe for generation evidence");
if (generatedBlocks.length && (!worldProbe || superflat)) throw Error("--generated-blocks needs normal terrain and --world-probe");
const requestedItem = opt("item", "");
if (scenario?.starter && (!requestedItem ||
        [scenario.starter.food,...Object.values(scenario.starter.equipment)].includes(requestedItem)))
    throw Error("Starting inventory checks need an unrelated --item");
const workbenchConversion=opt("workbench-conversion","");
if (workbenchConversion && (!/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(workbenchConversion) ||
        ["minecraft:air","minecraft:crafting_table"].includes(workbenchConversion) || !recipes.some(r=>r.table)))
    throw Error("--workbench-conversion needs table recipes and a distinct converted block ID");
const faceBlock = opt("face-storage","");
const terminalFile = opt("terminal","");
const terminal = terminalFile ? readTerminal(JSON.parse(readFileSync(terminalFile,"utf8"))) : undefined;
if (args.includes("--face-storage") && !/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(faceBlock || ""))
    throw Error("Invalid --face-storage block");
if (requestedItem && !/^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(requestedItem))
    throw Error("Invalid --item identifier");
const play = storage || args.includes("--play");
const waitTicking = args.includes("--wait-ticking");
const sharedSave=args.includes("--share-save") ? saveMembers({faceStorage:faceBlock,terminal,
    armor:armor.length,crops:saveCrop(crops),
    market,stations:stations.length,entities:entities.length}) : undefined;
const faceItem=faceBlock ? drawerItem(sharedSave?.includes("market") ? market : null) : undefined;
if (waitTicking && (!worldProbe || (!play && !entities.length && !harvesting && !market)))
    throw Error("--wait-ticking needs --world-probe and --play, --entities, --market or --harvest");
const features = !!(play || visits.length || generatedBlocks.length || recipes.length || uses.length || crops.length || entities.length ||
    armor.length || toolCases.length || harvesting || display || pairs.length || slabs.length || signals || canopy || handling || stations.length || route || scenario || menus ||
    migrations || market || landscape || placedTemplate || faceBlock || terminal || portal || keyTrials || xpOrbs || vein || movement || pasture || statue || gallery || smithing || habitat || recovery || workshop);
const interact = features || args.includes("--interact");
if ((profileInteractions || profileServerPlay) && !interact) throw Error("Gameplay profiling requires an interaction mode");
if ((profileInteractions || profileServerPlay) && scenario?.worldToggle?.reload)
    throw Error("Interaction profiles need one page lifetime for method labels");
if (requestedItem && !interact) throw Error("--item requires an interaction mode");
if (!Number.isFinite(settle) || settle < 0) throw new Error("Invalid --settle time");
const chromePath = opt("chrome", process.env.CHROME_PATH || (process.platform === "win32"
    ? "C:/Program Files/Google/Chrome/Application/chrome.exe" : "chromium"));
if (!slugs.length || !/^[a-zA-Z0-9_.-]+$/.test(runName)) throw new Error("Supply --slugs and a simple run name");
if (!["localhost", "127.0.0.1", "[::1]"].includes(new URL(url).hostname)) throw new Error("Use a local test server");

mkdirSync(outDir, { recursive: true });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const corpus = slugs.every(s => s.endsWith(".jar")) ? { targets: {} }
	: JSON.parse(readFileSync(join(repo, "build/mod-corpus/corpus.json"), "utf8"));
const bySlug = new Map(Object.values(corpus.targets).filter((t) => t && t.items && t.items.length).map((t) => [t.slug, t]));
const jars = []; const archives = new Map();
function includeJar(path,sha256) {
    const name = basename(path);
    const digest = createHash("sha256").update(readFileSync(path)).digest("hex");
    if (sha256 && digest !== sha256) throw Error("Archive hash mismatch for " + name);
    if (archives.has(name)) {
        if (archives.get(name) !== digest) throw Error("Different archives share the filename " + name);
        return;
    }
    archives.set(name,digest);
    jars.push(resolve(path));
}
const jarDir = join(scratch, "named-jars", runName); mkdirSync(jarDir, { recursive: true });
for (const s of slugs) {
	if (s.endsWith(".jar")) { includeJar(s); continue; }
	const t = bySlug.get(s);
	if (!t) { console.error("no corpus entry: " + s); process.exit(2); }
	for (const it of t.items) {
		const src = join(repo, "build/mod-corpus/jars", it.sha1 + ".jar");
		if (!existsSync(src)) { console.error("missing jar " + src); process.exit(2); }
		if (!it.filename || /[\\/]/.test(it.filename)) throw new Error("Unexpected jar name");
		if (archives.has(it.filename)) {
			if (archives.get(it.filename) !== it.sha256) throw Error("Conflicting archive " + it.filename);
			continue;
		}
		const path = join(jarDir, it.filename);
		copyFileSync(src, path);
		includeJar(path,it.sha256);
	}
}

// A reference client archive is only a source of vanilla template samples.
// Never add that archive to the browser mod list.
const templates = templateFile ? readTemplates(templateFile,templateJar ? [...jars,templateJar] : jars) : null;
if (templateJar && !Object.hasOwn(templates.check.archives,basename(templateJar)))
    throw Error("Expected template archive is absent from the index");
if (placedTemplate && !templates?.index.get(placedTemplate)?.attachments?.length)
    throw Error("--place-template requires an indexed template with legacy attachments");
const {log,append,waitLog,close:closeLog}=liveLog();
const replies=trackReplies(log,waitLog);
const errors = []; const t0 = Date.now();
let probe;
if (worldProbe) {
	const path = resolve(worldProbe);
	if (!path.endsWith(".jar") || jars.some(file => basename(file) === basename(path)))
		throw Error("Use a separate observer JAR");
	probe = {file:basename(path),sha256:createHash("sha256").update(readFileSync(path)).digest("hex")};
	jars.push(path);
}
if (args.includes("--validate-inputs")) {
    writeFileSync(1,JSON.stringify({name:runName,archives:Object.fromEntries(archives),probe}));
    process.exit(0);
}
const profile = mkdtempSync(join(scratch, "chrome-live-"));
const chrome = spawn(chromePath, [`--user-data-dir=${profile}`, inspectorPipe?"--remote-debugging-pipe":"--remote-debugging-port=0", "--headless=new",
	"--no-first-run", "--no-default-browser-check", "--disable-extensions", "--mute-audio", "--window-size=1024,900",
	...(process.env.CHROME_FLAGS || "").split(" ").filter(Boolean), "--disable-background-timer-throttling", "--disable-renderer-backgrounding", "--disable-backgrounding-occluded-windows", "about:blank"], { stdio: inspectorPipe?pipeStdio:"ignore" });
const result = { name: runName, slugs, jars: jars.length, phases: {}, ok: false, finished: false };
result.archives = Object.fromEntries(archives);
result.check = {url, build:opt("build", ""), settle:settle / 1000, interact, play, storage, requestedItem, probe, visits, surveyDaylight:surveyDaylight||undefined, recipes,
    recipeProgress:recipes.length?true:undefined,
    wheel:wheel || undefined,faceBlock:faceBlock || undefined,faceItem,terminal,
    storageReplies:faceBlock || terminal ? true : undefined,
    tools:toolCases.length ? toolCases : undefined,
    toolPresses:toolCases.some(t=>t.cycle) || undefined,
    workbenchConversion:workbenchConversion || undefined,
    dismiss:dismiss || undefined,experimentalWorld:experimentalWorld || undefined,menus:menus?.sha256,
    profileStartup:profileStartup || undefined,profileJoin:profileJoin || undefined,
    profileCreate:profileCreate || undefined,
    inspectorPipe:inspectorPipe || undefined,
    profileInteractions:profileInteractions || undefined,
    profileServerPlay:profileServerPlay || undefined,splitServerProfile:splitServerProfile || undefined,
    factories:factories || undefined,migrations,
    profileServer:profileServer || undefined,registryCheck:registryCheck || undefined,
    eventListeners:eventListeners || undefined,
    frames:frames || undefined,canvas:readCanvas || undefined,uses:uses.length ? uses : undefined,
    crops:crops.length ? crops : undefined,
    harvest:harvesting || undefined,
    armor:armor.length ? armor : undefined,
    display:display || undefined,
    pairs:pairs.length ? pairs : undefined,
    pairReads:pairs.length ? true : undefined,
    slabs:slabs.length ? slabs : undefined,portal,keyTrials,vein,movement,pasture,statue,gallery,smithing,habitat,shaping,stonecutting,recovery,workshop,xpOrbs:xpOrbs || undefined,
    signals,handling,canopy:canopy || undefined,
    stations:stations.length ? stations : undefined,market,landscape,sharedSave,
    generatedBlocks:generatedBlocks.length ? generatedBlocks : undefined,
    superflat:superflat || undefined,
    entities:entities.length ? entities : undefined,cameraArrivals:entities.length?true:undefined,
    walkPortraits:entities.some(e=>e.walk) || undefined,
    route,waitTicking:waitTicking || undefined,
    scenario:scenario?.sha256,starter:scenario?.starter,templates:templates?.check,placedTemplate:placedTemplate || undefined};
// What there is so far goes to disk now and then: a run that is stopped from outside leaves its log.
const flush = setInterval(() => { try { writeFileSync(join(outDir, runName + ".log"), log.join("\n")); writeFileSync(join(outDir, runName + ".json"), JSON.stringify(result, null, 1)); } catch { /* next time */ } }, 15000);
let code = 1;
let closeBrowser;
let captureFailure,readFailureThreads;
const finishProfiles = [];
async function finishProfiling() {
	const active=finishProfiles.splice(0);
	await Promise.all(active.map(finish=>finish()));
}
let launchError;
chrome.once("error", err => { launchError = err; });
try {
	let ws;
	if (inspectorPipe) ws=new InspectorPipe(chrome);
	else {
		let version = null;
		const portFile = join(profile, "DevToolsActivePort");
		for (let i = 0; i < 100 && !version; i++) { await sleep(150); if (launchError) throw launchError; try {
			const port = Number(readFileSync(portFile, "utf8").split("\n")[0]);
			version = await (await fetch(`http://127.0.0.1:${port}/json/version`)).json(); } catch { /* starting */ } }
		if (!version) { throw new Error("Chrome did not open its debugging port"); }
		ws = new WebSocket(version.webSocketDebuggerUrl);
		await new Promise((ok, no) => { ws.addEventListener("open", ok); ws.addEventListener("error", no); });
	}
	let next = 1; const pending = new Map(); const workers = new Map();
	const monitoring=result.inspector={workers:[]};
	let capture;
	ws.addEventListener("message", (ev) => {
		const m = JSON.parse(ev.data);
		if (m.method === "Page.screencastFrame") { capture?.frame(m.params); return; }
		if (m.id && pending.has(m.id)) { const p = pending.get(m.id); pending.delete(m.id); if (m.error) { p.reject(new Error(m.error.message)); } else { p.resolve(m.result); } return; }
		if (m.method === "Target.attachedToTarget" && m.params.targetInfo.type === "worker") {
			// dedicated workers hold the integrated server: its log is where data pack and mod errors land
			const session=m.params.sessionId;
			workers.set(session, m.params.targetInfo.url.slice(-40));
			observeRuntime((method,params)=>raw(method,params,session)).then(size=>{
				monitoring.workers.push(size);
			},err=>{
				if (!workers.has(session) || ws.readyState!==WebSocket.OPEN) return;
				const text="Worker observation failed: "+err.message;
				append(((Date.now()-t0)/1000).toFixed(1)+" [error] "+text);
				errors.push(text);
			});
			return;
		}
		if (m.method === "Target.detachedFromTarget") workers.delete(m.params.sessionId);
		if (m.method === "Target.detachedFromTarget" || m.method === "Inspector.targetCrashed" || m.method === "Target.targetCrashed") { append(`${((Date.now() - t0) / 1000).toFixed(1)} [gone] ${m.method} ${workers.get(m.params.sessionId || m.sessionId) || ""}`); return; }
		// A dialog of the page (leave site?, alert) is noted and accepted, as a player would.
		if (m.method === "Page.javascriptDialogOpening") {
			append(`${((Date.now() - t0) / 1000).toFixed(1)} [dialog] ${m.params.type}: ${String(m.params.message).slice(0, 200)}`);
			const id = next++; pending.set(id, { resolve() {}, reject() {} }); ws.send(JSON.stringify({ id, method: "Page.handleJavaScriptDialog", params: { accept: true }, sessionId: m.sessionId }));
			return;
		}
		const event=runtimeMessage(m,workers.has(m.sessionId));
		if (event) {
			append(`${((Date.now() - t0) / 1000).toFixed(1)} [${event.type}] ${event.text}`);
			if (event.error) errors.push(event.text);
		}
	});
	ws.addEventListener("close", event => {
		const error=new Error(inspectorPipe?event.reason:"Chrome connection closed (WebSocket "+event.code+")");
		closeLog(error);
		for (const p of pending.values()) p.reject(error);
		pending.clear();
	});
	const raw = (method, params = {}, sessionId, timeout = 90000) => new Promise((ok, no) => {
		if (ws.readyState !== WebSocket.OPEN) return no(new Error("Chrome connection closed"));
		const id = next++;
		const timer = setTimeout(() => {
			pending.delete(id);
			no(new Error("Timeout in " + method));
		}, method === "Browser.close" ? 2000 : timeout);
		pending.set(id, {
			resolve(value) { clearTimeout(timer); ok(value); },
			reject(err) { clearTimeout(timer); no(err); }
		});
		ws.send(JSON.stringify({ id, method, params, sessionId }));
	});
	closeBrowser = () => raw("Browser.close");
	const { sessionId } = await attachPage(raw);
	const send = withModifiers((m, p) => raw(m, p, sessionId));
	await send("Target.setAutoAttach", { autoAttach: true, waitForDebuggerOnStart: false, flatten: true });
	monitoring.page=await observeRuntime(send);
	await send("Page.enable"); await send("DOM.enable");
	// The page handles a dying worker quietly; the test wants to know why.
	await send("Page.addScriptToEvaluateOnNewDocument", { source: "(function(){var W=window.Worker;window.Worker=function(u,o){var w=o===undefined?new W(u):new W(u,o);w.addEventListener('error',function(e){console.error('WORKER DIED '+String(u).slice(-40)+': '+e.message+' '+(e.filename||'')+':'+e.lineno+':'+e.colno);});return w;};window.Worker.prototype=W.prototype;})();" });
	await send("Emulation.setDeviceMetricsOverride", { width: 1024, height: 768, deviceScaleFactor: 1, mobile: false });
	await send("Emulation.setFocusEmulationEnabled", { enabled: true });
	const ev = async (expression, timeout) => {
		const r = await raw("Runtime.evaluate", { expression, returnByValue: true, awaitPromise: true }, sessionId, timeout);
		if (r.exceptionDetails) { throw new Error("eval: " + (r.exceptionDetails.exception && r.exceptionDetails.exception.description || r.exceptionDetails.text)); }
		return r.result.value;
	};
	const screenshot = () => send("Page.captureScreenshot",{format:"jpeg",quality:80});
	if (frames) capture = frameCapture(send,45000,1,async()=>{
		result.directCaptures = (result.directCaptures || 0) + 1;
		return screenshot();
	},async()=>{
		result.directTimeouts = (result.directTimeouts || 0) + 1;
		append(`${((Date.now()-t0)/1000).toFixed(1)} [driver] Direct screenshot timed out, waiting for repaint`);
		await ev("new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(()=>resolve(true))))",45000);
	});
	const readFrame = readCanvas && (() => ev("("+canvasFrame+")()"));
	const saveFrame = async (name,read) => {
		const r = await displayedFrame(read,capture,screenshot,()=>{
			(result.canvasTimeouts??=[]).push(name);
			append(`${((Date.now()-t0)/1000).toFixed(1)} [driver] Canvas timed out for ${name}, waiting for new compositor frames`);
		});
		if (r.canvas) (result.canvasCaptures??=[]).push(name);
		writeFileSync(join(outDir,`${runName}-${name}.jpg`),Buffer.from(r.data,"base64"));
		return r;
	};
	const shot = async name => (await saveFrame(name,readFrame)).data;
	const canvasShot=readCanvas ? saveFrame : undefined;
	captureFailure = () => shot("failure");
	const captureEvents = async session => {
		const expression = "("+eventEvidence+")(globalThis.__minecraftEngineSite.engine.runtime)";
		const client = await ev(expression);
		const server = await raw("Runtime.evaluate",{returnByValue:true,expression},session);
		if (server.exceptionDetails) throw Error("Server listener inspection failed: "+server.exceptionDetails.text);
		return {client,server:server.result.value};
	};
	const captureRegistry = async session => {
		const items = stations.map(s=>s.item ?? s.block);
		const expression = registryExpression(items);
		const start = Date.now();
		const client = await ev(expression);
		const middle = Date.now();
		const server = await raw("Runtime.evaluate",{returnByValue:true,expression},session);
		const end = Date.now();
		if (server.exceptionDetails) throw Error("Server registry inspection failed: "+
			(server.exceptionDetails.exception?.description || server.exceptionDetails.text));
		// Keep both the entry and final reads, even after a shared reload.
		(result.registryInspections ??= []).push({
			client:{startMs:start-t0,scanMs:client.scanMs,replyMs:middle-start},
			server:{startMs:middle-t0,scanMs:server.result.value.scanMs,replyMs:end-middle}
		});
		return compareRegistries(client.keys,server.result.value.keys);
	};
	const captureLoaders = async () => {
		result.clientLoader = await ev("(" + loaderEvidence + ")(EaglerJvmTranslator.getSharedRuntime())");
		for (const session of [...workers.keys()].reverse()) {
			let snapshot;
			try {
				snapshot = await raw("Runtime.evaluate", {returnByValue:true,
					expression:"globalThis.__minecraftEngineSite?.side === 'server' ? (" + loaderEvidence +
						")(globalThis.__minecraftEngineSite.engine?.runtime) : null"}, session);
			} catch (e) {
				if (!workers.has(session) || /Session with given id not found/.test(e.message)) continue;
				throw e;
			}
			if (snapshot.exceptionDetails) throw Error("Server evidence failed: " + snapshot.exceptionDetails.text);
			if (snapshot.result.value) {
				result.serverLoader = snapshot.result.value;
				if (eventListeners) result.joinListeners = await captureEvents(session);
				if (registryCheck) result.registryCheck = await captureRegistry(session);
				return;
			}
		}
	};
	const waitEv = async (expr, ms, what, from = log.length) => {
		const end = Date.now() + ms;
		let delay = ms <= 30000 ? 25 : 250;
		for (;;) {
			while (from < log.length) {
				const line = log[from++];
				if (stoppedSession(line))
					throw new Error(line.slice(0, 400));
			}
			let v;
			try { v = await ev(expr,Math.max(1000,end-Date.now())); } catch (e) {
				if (e.message === "Timeout in Runtime.evaluate")
					throw new Error("timeout waiting for " + what + " during a browser evaluation (" + ms + " ms)", {cause:e});
				if (!/Execution context was destroyed|Cannot find context with specified id/.test(e.message)) throw e;
			}
			if (v) return v;
			if (Date.now() > end) throw new Error("timeout waiting for " + what);
			await sleep(delay);
			delay = Math.min(250, delay * 2);
		}
	};
	const move = (x, y) => send("Input.dispatchMouseEvent", { type: "mouseMoved", x, y });
	const scroll = async (x,y,deltaY) => {
		await send("Input.dispatchMouseEvent", {type:"mouseWheel",x,y,deltaX:0,deltaY});
	};
	const chord = async (keys, action, settle = true) => {
		const held = [];
		try {
			for (const letter of keys) {
				const event = letter === "Space" ? {key:" ",code:"Space",windowsVirtualKeyCode:32} :
                    letter === "Shift" ? {key:"Shift",code:"ShiftLeft",windowsVirtualKeyCode:16} :
					{key:letter.toLowerCase(),code:"Key"+letter,windowsVirtualKeyCode:letter.charCodeAt(0)};
				await send("Input.dispatchKeyEvent", {type:"rawKeyDown",...event});
				held.push(event);
				if (settle) await sleep(120);
			}
			if (settle) await sleep(350);
			if (action) await action();
		} finally {
			for (const event of held.reverse()) await send("Input.dispatchKeyEvent", {type:"keyUp",...event});
		}
	};
	const key = async (key, code, windowsVirtualKeyCode) => {
		for (const type of ["rawKeyDown", "keyUp"]) {
			await send("Input.dispatchKeyEvent", { type, key, code, windowsVirtualKeyCode });
			await sleep(75);
		}
	};
	const typeText = async text => {
		for (const key of text) {
			const letter = key.toUpperCase();
			const code = key === " " ? "Space" : (/[0-9]/.test(key) ? "Digit" : "Key") + letter;
			const event = {key,code,windowsVirtualKeyCode:letter.charCodeAt(0)};
			await send("Input.dispatchKeyEvent",{...event,type:"keyDown",text:key});
			await sleep(60);
			await send("Input.dispatchKeyEvent",{...event,type:"keyUp"});
			await sleep(60);
		}
	};
	const click = async (x, y, slot, button, gate) => {
		if (slot===undefined) {
			await move(x, y);
			await sleep(250);
		}
		else {
			await hoverSlot({move,ev,sleep,waitEv},x,y,slot,gate);
			return tapSlot(send,x,y,button);
		}
		for (const type of ["mousePressed", "mouseReleased"]) {
			await send("Input.dispatchMouseEvent", { type, x, y, button: "left", clickCount: 1 });
			await sleep(60);
		}
	};
	const SCREEN = "(() => { const s = window.EaglerMods && EaglerMods.getState ? EaglerMods.getState() : null; return s ? String(s.screenName || s.screen || '') : null; })()";
	const phase = (n, t) => { result.phases[n] = Math.round(Date.now() - t); };

	// The jars go straight into the page's storage, where the game keeps them.
	let t = Date.now();
	await send("Page.navigate", { url: new URL("webcraft-version.json", url).href });
	await waitEv(`location.origin === ${JSON.stringify(new URL(url).origin)} && !!document.body`, 15000, "test origin");
	if (jars.length) {
		await ev(`(() => { const i = document.createElement("input"); i.type = "file"; i.multiple = true; i.id = "f"; document.body.appendChild(i); return 1; })()`);
		const doc = await send("DOM.getDocument", { depth: 0 });
		const node = await send("DOM.querySelector", { nodeId: doc.root.nodeId, selector: "#f" });
		await send("DOM.setFileInputFiles", { nodeId: node.nodeId, files: jars });
		const stored = await ev(`(async () => { const db = await new Promise((ok, bad) => { const r = indexedDB.open("minecraft_web263", 1); r.onupgradeneeded = () => r.result.createObjectStore("files"); r.onsuccess = () => ok(r.result); r.onerror = () => bad(r.error); });
			const files = []; for (const f of document.getElementById("f").files) files.push([f.name, await f.arrayBuffer()]);
			const tx = db.transaction("files", "readwrite"), os = tx.objectStore("files"); for (const [n, b] of files) os.put(b, "/config/mods/" + n);
			for (const [key,value] of ${JSON.stringify(Object.entries(scenario?.files || {}))})
				os.put(new TextEncoder().encode(value).buffer, "/config/" + key);
			await new Promise((ok, bad) => { tx.oncomplete = ok; tx.onerror = () => bad(tx.error); }); db.close(); return files.length; })()`);
		append("0.0 [driver] stored " + stored + " jars");
	}
	// What the game itself notes once Java mods are switched on: the real page starts the mod engine on it.
	await ev(`localStorage.setItem("minecraft.webmods.hasJavaMods", "1")`);
	async function startProfile(label,session=sessionId) {
		const base=join(outDir,runName+"-"+label);
		// Bound each server export to roughly 10,000 samples or one minute.
		const split=splitServerProfile && (label==="server" || label==="serverPlay");
		const finish=await recordCPU({
			intervalUs:profileInterval,
			withSources:true,
			partMs:split ? Math.min(60000,profileInterval*10) : 0,
			request:(method,params,ms)=>raw(method,params,session,ms),
			save:(suffix,data)=>writeFileSync(base+suffix,JSON.stringify(data))
		});
		finishProfiles.push(async()=>{
			result[label==="startup"?"profile":label+"Profile"]=await finish();
		});
	}
	async function serverForProfile() {
		for (const session of [...workers.keys()].reverse()) {
			try {
				const value=await raw("Runtime.evaluate",{returnByValue:true,
					expression:"globalThis.__minecraftEngineSite?.side === 'server' && !!globalThis.__minecraftEngineSite.engine?.runtime"},session);
				if (value.exceptionDetails) throw Error("Server lookup failed "+value.exceptionDetails.text);
				if (value.result.value===true) return session;
			} catch (e) {
				if (!workers.has(session) || /Session with given id not found/.test(e.message)) continue;
				throw e;
			}
		}
		throw Error("No live integrated server for profiling");
	}
	if (profileStartup) await startProfile("startup");
    t = Date.now();
    await send("Page.navigate", { url });
	const titleMs = Number(process.env.TITLE_MS || 240000);
	if (dismiss) {
		// The port can report a modded GUI as Screen. Check its actual Java
		// type before sending Escape. Never blindly accept a startup dialog.
		await waitLog(/ screen=\S+Screen overlay=- | screen=Screen overlay=- /,titleMs,"startup screen");
		await finishProfiling();
		const current = `(() => {
			const r = globalThis.__minecraftEngineSite?.engine?.runtime;
			if (!r) return null;
			const mc = "net/minecraft/client/Minecraft", gui = "net/minecraft/client/gui/Gui";
			const client = r.invokeStatic(mc, "getInstance", "()L"+mc+";", []);
			const view = client && r.getField(client,mc,"gui","L"+gui+";");
			const screen = view && r.invokeVirtual(view,"screen","()Lnet/minecraft/client/gui/screens/Screen;",[]);
			return screen && r._getClassName(screen).split("/").pop();
		})()`;
		result.startup = {screen:await ev(current),state:await ev(SCREEN)};
		await shot("startup");
		if (result.startup.screen !== dismiss || await ev(current) !== dismiss)
			throw Error("Expected " + dismiss + " before title, found " + result.startup.screen);
		await key("Escape","Escape",27);
	}
	await waitLog(/ screen=TitleScreen overlay=- /, titleMs, "title screen");
	phase("boot", t);
	await finishProfiling();
	// With mods the server's worker is ready a while after the title screen.
	await waitLog(workerReady, titleMs, "the server worker");
	phase("serverReady", t);
	if (eventListeners) result.bootListeners = await captureEvents(await serverForProfile());
	await sleep(3000);
	result.diagnostics = JSON.parse(await ev("JSON.stringify(EaglerMods.getDiagnostics ? EaglerMods.getDiagnostics() : null)") || "null");
	await shot("title");
	// 4. create a world (mods are on by default for a new world)
	t = Date.now();
	if (profileCreate) await startProfile("create");
	await click(512, 366);
	const picker = await waitEv(`(s => ["SelectWorldScreen", "CreateWorldScreen"].includes(s) && s)(${SCREEN})`,
		titleMs, "world selection or creation");
	if (picker === "SelectWorldScreen") {
		const point = await waitEv(`(b => b?.active && b.point)((${screenProbe})("createButton")?.createButton)`,
			titleMs, "enabled Create New World button");
		await click(...point);
	}
	await waitEv(`${SCREEN} === "CreateWorldScreen"`, titleMs, "Create World screen");
	if (profileCreate) await finishProfiling();
	await sleep(500);
	await click(512, 420); await sleep(600); // Allow Commands: ON
	await shot("create");
	if (superflat) await selectSuperflat({click,waitEv,shot},result.superflat={});
	const worldMark = log.length;
	if (profileJoin) await startProfile("join");
	if (profileServer) await startProfile("server",await serverForProfile());
	await click(275, 719);
	const inWorld = `(() => { const s = EaglerMods.getState(); return !!(s && s.inWorld && s.player && !(s.screenName || s.screen)); })()`;
	const worldTimeout = +(process.env.WORLD_MS || 240000);
	const opening=await waitEv(`(${openingState})(EaglerMods.getState())`,
		worldTimeout,"world entry or prompt",worldMark);
	if (opening!==true) {
		const view = `(${screenProbe})("buttons")`;
		await shot(opening==="ConfirmScreen" && experimentalWorld?"experimental":"opening");
		result.opening=await ev(view);
		if (opening!=="ConfirmScreen" || !experimentalWorld)
			throw Error("World entry stopped at "+opening+" "+(result.opening?.title||""));
		result.experimental=result.opening;
		experimentalWorldButton(result.experimental);
		if (await ev(SCREEN) !== "ConfirmScreen") throw Error("World prompt changed");
		await click(...experimentalWorldButton(await ev(view)));
	}
	await waitEv(inWorld,worldTimeout,"in-world",worldMark);
	phase("enterWorld", t);
	result.enteredWorld = true;
	await finishProfiling();
	await sleep(settle);
	if (superflat) result.superflat.terrain = checkSuperflat(log.slice(worldMark));
	await captureLoaders();
	if (registryCheck && !result.registryCheck) throw Error("Missing server registry inspection");
	if (!await ev(inWorld)) throw new Error("Left world during the settling period");
	// The parent may now start another browser. This is only a scheduling
	// signal. The current driver still has to complete all gameplay checks.
	if (process.connected) process.send("world:"+result.check.build);
	if (factories) result.factories = await ev("("+checkFactories+")()");
	if (migrations) result.migrations = await ev("("+checkMigrations+")("+JSON.stringify(migrations)+")",120000);
	await shot("world");

	// 5. what the game registered for the mods' namespaces
	if (interact) {
		if (profileInteractions) await startProfile("interactions");
		if (profileServerPlay) {
			const session=await serverForProfile();
			await startProfile("serverPlay",session);
			readFailureThreads=()=>sampleWorkerThreads(raw,session);
		}
		t = Date.now();
		const steps = result.interactions = {};
		const registry = kind => ev(`String(EaglerMods.getRegistryIds(${JSON.stringify(kind)}) || "").split(",").filter(
			x => !x.startsWith("minecraft:") && /^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(x)).sort()`);
		const ids = await registry("item");
		const blocks = new Set(await registry("block"));
		const biomes = await registry("biome");
		steps.biomes = {count:biomes.length, sample:biomes.slice(0,12)};
		steps.modBlocks = blocks.size;
		steps.modItems = ids.length;
		steps.item = requestedItem || ids.find(id => blocks.has(id)) || ids[0] || "minecraft:oak_planks";
		if (storage && !blocks.has(steps.item)) throw Error("Select a registered storage block with --item");
		const chat = cmd => ev("EaglerMods.sendChat(" + JSON.stringify(cmd) + ")");
		// Check the integrated server's inventory. A command submitted to chat is
		// not evidence that its item was registered or arrived on the server.
		await chat("/give @s " + steps.item + " 1");
		await sleep(350);
		const mark = log.length;
		await chat("/execute if items entity @s container.* " + steps.item);
		// During spawn the server can accept both commands while the client is
		// still busy with the first batch of chunks. Require its actual reply.
		const response = await replies.waitReply(/\[CHAT\] Test (passed|failed)/, worldTimeout, "inventory check", mark);
		steps.received = /Test passed/.test(log[response]);
		if (!steps.received) throw Error("Server did not find " + steps.item + " in inventory");
		// Building a large recipe book and rendering the first chunks can occupy
		// the same frame. Keep the normal CDP bound and send each key only once.
		const firstInventory = Math.min(worldTimeout, 90000);
		await key("e", "KeyE", 69);
		await waitEv(`/Inventory/i.test(${SCREEN} || "")`, firstInventory, "inventory screen");
		steps.screen = await ev(SCREEN);
		await sleep(650);
		await shot("inventory");
		await key("Escape", "Escape", 27);
		await waitEv(inWorld, firstInventory, "return from inventory");
		steps.returned = true;
		if (features) {
			const execute = (condition, timeout = worldTimeout) =>
				executeCondition({chat,log,waitLog:replies.waitReply},condition,timeout);
			const ask = async (condition, timeout) => (await execute(condition, timeout)).includes("Test passed");
			const sendCommands = commands => ev(JSON.stringify(commands)+".forEach(c=>EaglerMods.sendChat(c))");
			const {query,prepareRecipe} = serverQueries({send:sendCommands,log,waitLog:replies.waitReply},worldTimeout);
			const count = async condition => {
				const line = await execute("items " + condition);
				if (line.includes("Test failed")) return 0;
				const match = line.match(/Test passed\. Count: ([0-9]+)/);
				if (!match) throw Error("Expected server item count, got " + line);
				return Number(match[1]);
			};
			const press = (button,hold) => pressButton({send,sleep},button,hold);
			const reloadProfile = async () => {
				const mark = log.length;
				await send("Page.reload");
				const timeout = Number(process.env.TITLE_MS || 240000);
				await waitLog(/ screen=TitleScreen overlay=- /,timeout,"reloaded title screen",mark);
				await waitLog(workerReady,timeout,"reloaded worker",mark);
			};
			const driver = {ev,chat,ask,query,prepareRecipe,sendCommands,waitReply:replies.waitReply,count,key,chord,click,move,typeText,shot,canvasShot,waitEv,sleep,press,reloadProfile,screen:SCREEN,log,waitLog,phase,
				inWorld,worldMs:worldTimeout,scroll,wheel:wheel ? scroll : null,workbenchConversion};
			const checks={
				scenario:scenario && (()=>runScenario(driver,scenario,steps.scenario={})),
				menus:menus && (()=>runMenus(driver,menus,steps.menus={})),
				recipes:recipes.length && (()=>craftRecipes(driver,recipes,steps.recipes=[])),
				stonecutting:stonecutting && (()=>runCutting(driver,stonecutting,steps.recipes,steps.stonecutting={})),
				shaping:shaping && (()=>runShaping(driver,shaping,steps.recipes,steps.shaping={})),
				tools:toolCases.length && (()=>useTools(driver,toolCases,steps.recipes,steps.tools={})),
				armor:armor.length && ((d=driver)=>equipArmor(d,armor,steps.recipes || [],steps.armor={})),
				display:display && (()=>checkDisplay(driver,steps.display={})),
				pairs:pairs.length && (()=>checkPairs(driver,pairs,steps.pairs=[])),
				slabs:slabs.length && (()=>checkSlabs(driver,slabs,steps.slabs=[])),
				portal:portal && (()=>testPortal(driver,portal,steps.portal={})),
				signals:signals && (()=>checkSignals(driver,signals,steps.signals={})),
				handling:handling && (()=>handlingCases(driver,handling,steps.handling=[])),
				stations:stations.length && ((d=driver)=>runStations(d,stations,steps.stations={})),
				market:market && ((d=driver)=>checkMarket(d,market,steps.market={},waitTicking)),
				uses:uses.length && (()=>useSequence(driver,uses,steps.uses={})),
				canopy:canopy && (()=>checkCanopy(driver,steps.canopy={})),
				crops:crops.length && ((d=driver)=>growCrops(d,crops,steps.crops={})),
				// Keep crops and both tree canopies clear of prior pens, animals
				// and storage. Shared save platforms end at y=280.
				harvest:harvesting && (()=>harvest({...driver,saveFloor:300},harvesting,steps.harvest={},waitTicking)),
				statue:statue && (()=>runStatue(driver,statue,steps.statue={})),
				gallery:gallery && (()=>runGallery(driver,gallery,steps.gallery={})),
				smithing:smithing && (()=>runSmithing(driver,smithing,steps.smithing={})),
				habitat:habitat && (()=>runHabitat(driver,habitat,steps.habitat={})),
				pasture:pasture && (()=>checkPasture(driver,pasture,steps.pasture={})),
				workshop:workshop && (()=>runWorkshop(driver,workshop,steps.workshop={})),
				recovery:recovery && (()=>testRecovery(driver,recovery,steps.recovery={})),
				xpOrbs:xpOrbs && (()=>collectOrbs(driver,steps.xpOrbs={})),
				vein:vein && (()=>mineVein(driver,vein,steps.vein={})),
				movement:movement && (()=>exerciseMotion(driver,movement,steps.movement={})),
				keyTrials:keyTrials && (()=>checkInputs(driver,keyTrials,steps.keyTrials={})),
				faceStorage:faceBlock && ((d=driver)=>faceStorage(d,faceBlock,steps.faceStorage={},faceItem)),
				terminal:terminal && ((d=driver)=>terminalStorage(d,terminal,steps.terminal={})),
				entities:entities.length && ((d=driver)=>animalCases(d,entities,steps.entities={},waitTicking)),
				route:route && (()=>travelRoute(driver,route,steps.route={})),
				attachments:placedTemplate && (()=>placeTemplate(driver,placedTemplate,templates.index.get(placedTemplate),steps.attachments={})),
				landscape:landscape && (()=>checkLandscape(driver,landscape,steps.landscape={})),
				visits:visits.length && (()=>visitWorld(driver,visits,steps.visits=[],templates?.index,surveyDaylight)),
				generatedBlocks:generatedBlocks.length && (()=>checkGeneratedBlocks(driver,generatedBlocks,steps.generatedBlocks=[])),
				placement:play && (()=>testPlacement(driver,steps,blocks,biomes,storage,waitTicking))
			};
			await checkFeatures(driver,steps,sharedSave ? groupedChecks(driver,steps,checks,sharedSave,crops) : checks);
		}
		phase("interactions", t);
		readFailureThreads=undefined;
		if (profileInteractions || profileServerPlay) await finishProfiling();
	}
	result.state = JSON.parse(await ev("(() => { const s = EaglerMods.getState(); return JSON.stringify({ fps: s.fps, screen: s.screenName, user: s.username, dim: s.dimension, gm: s.player && s.player.gameMode }); })()"));
	// fps over a few seconds, in world with no screen open
	result.fps = JSON.parse(await ev(`(async () => { const t = performance.now(); let n = 0; await new Promise((r) => { const f = () => { n++; if (performance.now() - t < 4000) { requestAnimationFrame(f); } else { r(); } }; requestAnimationFrame(f); }); return JSON.stringify({ raf: Math.round(n / ((performance.now() - t) / 1000)), game: EaglerMods.getState().fps }); })()`));
	result.site = await ev("(() => { try { const s = window.__minecraftEngineSite; return s ? JSON.stringify({ mode: s.mode, detail: s.detail, files: s.files, fabric: s.fabric, serverMods: s.serverMods, tries: localStorage.getItem('minecraft.webmods.engineTries'), last: localStorage.getItem('minecraft.webmods.engineLast'), hint: localStorage.getItem('minecraft.webmods.hasJavaMods'), parts: !!window.__minecraftEngineParts, wanted: window.__minecraftEngineWanted, imports: window.__minecraftWebSharedModule ? WebAssembly.Module.imports(window.__minecraftWebSharedModule).some((i) => i.module === 'webeng') : null }) : 'no site state'; } catch (e) { return 'ERR ' + e.message; } })()");
	const installed = jars.map(p => basename(p));
	const snapshot = await ev("("+function(names,isPack) {
		const t = window.EaglerJvmTranslator, reports = {}, dataOnly = {};
		const runtime = t.getSharedRuntime();
		const mods = runtime._modLoader?.mods || [];
		for (const n of names) {
			const r = t.getModReport(n);
			const m = mods.find(mod => mod.file === n);
			if (isPack(m)) dataOnly[n] = m.id;
			reports[n] = r ? [r.ok && !r.skippedDuplicate, r.runtimeStatus, r.runtimeReason || ""] : null;
		}
		const mx = runtime._engine?.mixins;
		return {reports, dataOnly, unhooked: mx?.unhooked || [], bytecodeOnly: mx?.bytecodeOnly || {},
			dormant: mx?.dormant ? mx.dormant.length : 0, woken: mx?.woken ? mx.woken.length : 0,
			left: mx?.left || [], sitesWrong: mx?.sitesWrong || []};
	}+")("+JSON.stringify(installed)+",("+isDataOnly+"))");
	result.reports = snapshot.reports;
	result.clientLoader = await ev("(" + loaderEvidence + ")(EaglerJvmTranslator.getSharedRuntime())");
	result.dataOnly = snapshot.dataOnly;
	result.unhooked = snapshot.unhooked;
	result.bytecodeOnly = snapshot.bytecodeOnly;
	result.unverified = Object.keys(snapshot.bytecodeOnly).filter(k => !snapshot.bytecodeOnly[k]);
	result.dormant = snapshot.dormant;
	result.woken = snapshot.woken;
	result.left = snapshot.left;
	result.sitesWrong = snapshot.sitesWrong;
	const siteSnap = JSON.parse(result.site);
	if (siteSnap.serverMods === false) {
		let nativeServer = null;
		let genWorkerCount = 0;
		for (const session of [...workers.keys()].reverse()) {
			let probe;
			try {
				probe = await raw("Runtime.evaluate", {returnByValue:true, expression:"("+function() {
					const hasServerMod = !!globalThis.__minecraftServerModule;
					const site = globalThis.__minecraftEngineSite;
					const isEngine = !!(site && site.mode === "engine");
					const hasGen = typeof globalThis.__minecraftGenWorkers === "number" ? globalThis.__minecraftGenWorkers : null;
					const isGen = !hasServerMod && !!globalThis.TeaVM && !site;
					return {hasServerMod, isEngine, hasGen, isGen};
				}+")()"}, session);
			} catch (e) {
				if (!workers.has(session) || /Session with given id not found/.test(e.message)) continue;
				throw e;
			}
			const v = probe && probe.result && probe.result.value;
			if (!v) continue;
			if (v.hasServerMod && !nativeServer) nativeServer = v;
			else if (v.isGen) genWorkerCount++;
		}
		if (!nativeServer) throw Error("No live native integrated server worker found");
		if (nativeServer.isEngine) throw Error("Server worker booted mod engine despite site.serverMods === false");
		const genReadyIds = new Set();
		for (const l of log) {
			const m = l.match(/\[26\.3-server\] gen worker (\d+) ready/);
			if (m) genReadyIds.add(m[1]);
		}
		genWorkerCount = Math.max(genWorkerCount, genReadyIds.size);
		const serverOnlyOnClient = installed.filter(n => result.reports[n] && result.reports[n][1] === "elsewhere");
		if (serverOnlyOnClient.length) throw Error("Server-only mod(s) skipped by native fast path: " + serverOnlyOnClient.join(", "));
		result.server = {nativeFastPath:true, genWorkers:genWorkerCount, unhooked:[], left:[], sitesWrong:[], bytecodeOnly:{}, runs:[], failed:[]};
		result.serverLoader = [];
	} else {
	// Query the live integrated server too. Worker warnings alone do not include
	// failed hook lookups or a translated method that never got called.
	for (const session of [...workers.keys()].reverse()) {
		let worker;
		try {
			worker = await raw("Runtime.evaluate", {returnByValue:true, expression:"("+function() {
				const site = globalThis.__minecraftEngineSite;
				if (site?.side !== "server" || site.mode !== "engine") return null;
				const r = site.engine.runtime;
				const mx = r._engine?.mixins;
				if (!mx) return null;
				const mods = r._modLoader?.mods || [];
				return {unhooked:mx.unhooked, left:mx.left, sitesWrong:mx.sitesWrong,
					dormant:mx.dormant ? mx.dormant.length : 0, woken:mx.woken ? mx.woken.length : 0,
					bytecodeOnly:mx.bytecodeOnly || {}, packFailureCallbacks:mx.packFailures, runs:Object.keys(site.runs || {}),
					failed:mods.filter(m => m.errors.length).map(m => [m.id, String(m.errors[0])])};
			}+")()"}, session);
		} catch (e) {
			if (!workers.has(session) || /Session with given id not found/.test(e.message)) continue;
			throw e;
		}
		if (worker.exceptionDetails) throw Error("Server report failed: " + worker.exceptionDetails.text);
		if (worker.result.value) {
			result.server = worker.result.value;
			const evidence = await raw("Runtime.evaluate", {returnByValue:true,
				expression:"(" + loaderEvidence + ")(globalThis.__minecraftEngineSite.engine.runtime)"}, session);
			if (evidence.exceptionDetails) throw Error("Server evidence failed: " + evidence.exceptionDetails.text);
			result.serverLoader = evidence.result.value;
			if (registryCheck) result.finalRegistryCheck = await captureRegistry(session);
			break;
		}
	}
	if (!result.server) throw Error("No live integrated server report");
	}
	for (const k of Object.keys(result.server.bytecodeOnly)) {
		if (!result.server.bytecodeOnly[k]) result.unverified.push("server " + k);
	}
	result.serverPacks = log.flatMap(line => line.match(/creating with data packs \[([^\]]*)\]/)?.[1].split(/,\s*/) || []);
	result.worldErrors = log.slice(worldMark).filter((l) => /\[error\]|\[ERROR\]|\[uncaught\]/.test(l)).length;
	result.site = JSON.parse(result.site);
	result.inactive = installed.filter(name => {
		const report = result.reports[name];
		if (report && report[1] === "elsewhere") {
			return !(result.server && Array.isArray(result.server.runs) && result.server.runs.includes(name));
		}
		if (report && (!report[0] || report[1] !== "active")) return true;
		if (result.dataOnly[name]) return !result.serverPacks.includes(result.dataOnly[name]);
		return !report;
	});
	Object.assign(result,logEvidence(log));
	if (!result.clientLoader || !result.serverLoader) throw Error("Missing live mod loader");
	result.loaderFailures = ["client","server"].flatMap(side => result[side+"Loader"]
		.filter(m => m.errors.length || m.missing.length)
		.map(m => ({side, id:m.id, missing:m.missing, errors:m.errors})));
	if (registryCheck && !(result.registryCheck.matched && result.finalRegistryCheck?.matched))
		throw Error("Client and server numeric registries differ");
	result.ok = !result.loaderFailures.length && result.site.mode === "engine" && !result.inactive.length && !result.dropped.length &&
		!result.entityFailures.length && !result.serializationFailures.length && !result.hookFailures.length && !result.loopFailures.length &&
		!result.storageFailures.length && !result.workerBootFailures.length && !result.workerCrashes.length && !result.meshFailures.length && !result.packFailures.length && !result.shaderFailures.length &&
		!result.unhooked.length && !result.unverified.length && !result.left.length &&
		!result.sitesWrong.length && !result.server.unhooked.length && !result.server.left.length &&
		(result.server.packFailureCallbacks===undefined || result.server.packFailureCallbacks===0) &&
		!result.server.sitesWrong.length && !result.server.failed.length && !errors.length && await ev(inWorld);
	code = result.ok ? 0 : 1;
} catch (e) {
	result.error = String(e && e.message || e);
	if (readFailureThreads) {
		try { result.failureThreads=await readFailureThreads(); }
		catch { result.failureThreadsUnavailable=true; }
	}
	try { await finishProfiling(); } catch (err) { result.profileError = String(err); }
	if (captureFailure && !/Timeout in |Chrome connection closed/.test(result.error)) {
		try { await captureFailure(); } catch (err) { result.captureError = String(err); }
	}
	console.error("live_check " + runName + ": " + result.error);
} finally {
	try { await closeBrowser?.(); } catch { /* closing */ }
	Object.assign(result,logEvidence(log));
	try { result.conditionReplies = replies.verify(); }
	catch (error) {
		result.error ||= error.message;
		errors.push(error.message);
	}
	result.errors = errors.length;
	if (probe) {
		result.generated = generatedWorld(log);
		if (result.generated.invalid.length || !result.generated.chunks.length) {
			result.ok = false;
			result.error ||= "Missing or malformed server chunk generation events";
			code = 1;
		}
	}
	if (result.errors || result.storageFailures.length || result.workerBootFailures.length || result.workerCrashes.length || result.meshFailures.length || result.packFailures.length || result.dropped.length ||
			result.entityFailures.length || result.serializationFailures.length || result.hookFailures.length || result.loopFailures.length ||
			result.unresolvedMixins.length || result.shaderFailures.length) {
		result.ok = false;
		code = 1;
	}
	const norm = (x) => x.replace(/^[0-9.]+ /, "").replace(/\b\d{3,}\b/g, "#").slice(0, 400);
	const tally = (list) => { const c = new Map(); for (const x of list) { const k = norm(x); c.set(k, (c.get(k) || 0) + 1); } return [...c].sort((a, b) => b[1] - a[1]).slice(0, 60); };
	result.errorSamples = tally(errors.filter((x) => !/FakeClass\.fakeMethod|^\s+at /.test(x)));
	result.warnSamples = tally(log.filter((x) => /\[WARN\]|\[warning\]|\[warn\]/.test(x)));
	clearInterval(flush);
	result.finished = true;
	result.ms = Date.now() - t0;
	writeFileSync(join(outDir, runName + ".json"), JSON.stringify(result, null, 1));
	writeFileSync(join(outDir, runName + ".log"), log.join("\n"));
	await sleep(1200);
	try { chrome.kill(); } catch { /* gone */ }
	await sleep(500);
	try { rmSync(profile, { recursive: true, force: true }); } catch { /* Chrome may still hold it */ }
}
if (args.includes("--brief")) console.log(JSON.stringify(liveBrief(result)));
else console.log(JSON.stringify({ name: runName, ok: result.ok, error: result.error, phases: result.phases, fps: result.fps, errors: result.errors, inactive: result.inactive, dropped: result.dropped?.length, unhooked: result.unhooked?.length, unverified: result.unverified?.length, left: result.left?.length, interactions: result.interactions }));
process.exit(code);
