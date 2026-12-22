# VS 2.3 Runtime Smoke Test — Isolated Procedure (EXECUTED 2026-11-30)

> Status: **Phase A PASS — §3.4 dedicated-server handle fix APPLIED PERMANENTLY and re-verified** (2026-11-30).
> Companion to `VS2_23_COMPAT.md` (§Gradle-нюансы) and `PHASE_STATE.md`.
> Goal: prove the reflection path (`VsCompat23` + `Vs23Handles`) works on a **real VS 2.3.0-beta.9
> runtime**, without touching any committed build file and without endangering the 2.4.11 baseline.
>
> **EXECUTION SUMMARY (2026-11-30, forge-mechanic-dev):**
> - The original `-Pvs2_version=2.3.0-beta.9` plan **fails at compileJava** (F1 was wrong — see §2).
> - Working approach: **runtime-only file swap** via init script (§3.1): `runtimeClasspath` excludes the
>   VS module and adds the already-deobfuscated 2.3 forge jar from FG's cache; compileClasspath untouched.
> - Phase A headless dedicated-server run: **all positive markers present, zero negative markers, exit 0**
>   — but ONLY with a fix to `Vs23Handles.getShipObjectWorld()` (§3.4). Without it, the
>   world-access handle fails on a dedicated server (`RuntimeDistCleaner`, client-only overload) and
>   `frontmine physics status` silently degrades to zeros. The fix was first verified temporarily (then reverted,
>   hashes verified), and on 2026-11-30 **applied PERMANENTLY** to `Vs23Handles.java` + `VsCompat23.java`
>   and re-verified end-to-end: `smoke23-permanent.log` → **PASS** (all positive markers, zero negative
>   markers, `BUILD SUCCESSFUL`/exit 0). The open item is CLOSED.
> - Baseline restoration: `gradlew build` green vs 2.4.11; baseline boot re-check prints
>   `VS 2.4 implementation` + status + clean stop (`baseline24-permanent-boot.log`); build-file hashes unchanged.
>
> **Guarantees of this procedure**
> - `build.gradle`, `gradle.properties`, `settings.gradle`, `mods.toml` stay **byte-identical** (hash-verified).
>   Sources stay byte-identical too, with two exceptions: the *optional, explicitly temporary* Phase B debug
>   command (reverted immediately after, hash-verified), and the **§3.4 handle fix, which is now a PERMANENT,
>   intentional source change** in `Vs23Handles.java` + `VsCompat23.java` (applied 2026-11-30, smoke re-verified).
> - The override lives in (a) a per-invocation `-P` property and (b) a Gradle **init script stored outside
>   the repo** (`%TEMP%\opencode`). Nothing is committed. Note: the repo currently has **no commits**
>   (all files untracked), so "unchanged" is verified by file hashes, not `git diff` (§5).
> - The jar produced is the **same artifact** as the baseline jar (compile classpath unchanged) — which is
>   exactly what we want: the shipping "one jar, two runtimes" design is what gets tested.

---

## 1. Verified facts this design rests on

All facts below were re-verified against the repo and the published artifacts on 2026-11-30.

| # | Fact | Evidence |
|---|------|----------|
| F1 | ~~`vs2_version` is consumed only by the runtime mod-jar dependency~~ **CORRECTED 2026-11-30 (execution):** `implementation(fg.deobf("org.valkyrienskies:valkyrienskies-120-forge:${vs2_version}")) { transitive = false }` feeds **BOTH `compileClasspath` AND `runtimeClasspath`** (Gradle `implementation` semantics). `-Pvs2_version=2.3.0-beta.9` therefore swaps the compile classpath too → `compileJava` FAILED: `VsCompat24` (`ShipAssembler`, `GameToPhysicsAdapter`) and `PhysObjectAttachment` (`ValkyrienSkies`, `VsApi`) lose their 2.4-only types (5 `cannot find symbol` errors). It is *not* used in `processResources` (only `vs2_version_range` is). | `build.gradle:110`, `build.gradle:133-146`; reproduced compile failure 2026-11-30 |
| F2 | `vs_core_version` feeds **only** the three `compileOnly` deps (`api`, `util`, `internal`). Core is *compile-time only*; nothing of it is on the runtime classpath via Gradle. | `build.gradle:115-123` |
| F3 | **Runtime core ships inside the VS2 forge jar itself**: `core.impl` + `core.apigame` (2.3) / `core.internal` (2.4) classes are *shadowed directly into the outer jar*; `core:api` and `core:util` are Jar-in-Jar embedded (`META-INF/jars/api-1.1.0+<hash>.jar`, `util-…`). The jarjar `metadata.json` lists only physically embedded jars (no maven-download entries). **Swapping the forge jar therefore swaps the entire runtime core atomically — no separate core artifact surgery is needed or possible.** | byte-scan + jarjar metadata of `valkyrienskies-120-forge-2.3.0-beta.9.jar` (13,825,286 B) and `…-2.4.11.jar` (27,752,937 B) from maven.valkyrienskies.org |
| F4 | 2.3.0-beta.9 POM hardcodes `org.valkyrienskies.core:impl:1.1.0+cf6990a85d` (runtime, joml excluded) and leaks the compat-mod matrix (create, flywheel, registrate, weather2, coroutil, cloth-config, cc-tweaked) → `transitive=false` stays mandatory. JiJ bundles `mixinextras-forge-0.2.0` (2.4.11 bundles **0.4.1**). | published POM + jar entries |
| F5 | **Detection markers verified in the actual artifacts**: 2.3.0-beta.9 runtime has `ShipForcesInducer` (nested api jar) but **no** `core.api.ships.ShipPhysicsListener` and **no** `mod.api.ValkyrienSkies` facade; it has `apigame.constraints.VS{Attachment,Rope,PosDamping,HingeOrientation,FixedOrientation}Constraint`, `apigame.world.ServerShipWorldCore`, `mod.common.assembly.ShipAssemblyKt`, `apigame.VSCoreCommands`, `impl.game.ShipTeleportDataImpl`, and **no** `internal.joints.*` / `ShipAssembler`. 2.4.11 is the mirror image (listener + facade present, apigame absent). ⇒ `VsCompatProvider.init()` **must** select `VsCompat23` on beta.9. | class-entry scans of both jars incl. extracted nested `api-1.1.0+cf6990a85d.jar` / `api-1.1.0+cf208d8b56.jar`; `VsCompatProvider.java:20-43` |
| F6 | **A compile-classpath swap to 2.3 core is impossible without source surgery**: `VsCompat24` imports `core.internal.joints.*`, `core.internal.ShipTeleportData`, `VsiServerShipWorld`, `ShipAssembler`, `GameToPhysicsAdapter`; `PhysObjectAttachment` imports `ShipPhysicsListener`, `PhysLevel`, `mod.api.ValkyrienSkies/VsApi`; `PhysBlockStateInfoProvider` imports `core.internal.world.chunks.VsiBlockType`. Also `core:internal:1.1.0+cf6990a85d` **404s** on the VS maven (verified), while `core:api-game:1.1.0+cf6990a85d` exists. | import scan of `src/main/java`; HTTP HEAD checks |
| F7 | ForgeGradle **6.0.54** `MinecraftRunTask` (extends `JavaExec`) **never sets `standardInput`** → by default `gradlew runServer` gives the server an EOF stdin: no console commands, server runs until killed. The init script below wires a command stream. | bytecode string dump of `ForgeGradle-6.0.54.jar` (`…/runs/MinecraftRunTask.class`) |
| F8 | Console-command timing is safe: `RegisterCommandsEvent` fires at the end of the `Commands` constructor (`ForgeEventFactory.onCommandRegister`, Commands.java.patch), i.e. during `MinecraftServer` construction **after** FML mod loading; the "Server console handler" thread only starts later in `DedicatedServer.initServer()` (DedicatedServer.java.patch). Commands piped at process start are buffered and executed after `frontmine` is registered. | forge-1.20.1-47.4.2-sources.jar patches |
| F9 | `mods.toml` dependency range is `[2.3.0-beta.5,)` → accepts plain `2.3.0-beta.9` with no metadata change. Forge 47.4.2 satisfies beta.9's `[40.2.4,)`. KFF 4.11.0 stays (2.3 core is Kotlin 1.8.22; KFF 4.11 stdlib is newer → compatible direction). | `gradle.properties:19`, `mods.toml:26-31`, `VS2_23_COMPAT.md` §1 |
| F10 | FrontMine has **no mixins and no MixinExtras usage** (`frontmine.mixins.json` lists are empty) → mixinextras concerns are purely VS2-internal. | `src/main/resources/frontmine.mixins.json` |
| F11 | `run-server/` does not exist yet and is gitignored; EULA must be pre-accepted. `org.gradle.daemon=false` already set. Gradle wrapper 8.8, Java 17 toolchain. | `.gitignore:10`, `gradle.properties:3`, `gradle-wrapper.properties` |
| F12 | Gameplay currently exercises **forces only**: `VsBridge.assemblePhysicalObject`, `PhysJointHelper.*` (constraints) and `VsBridge.teleportShip` have **no callers**. VS2 2.3's `/vs` command tree offers only `delete / set-static / teleport / get-ship / rename` — **no ship-creation command**. Phase B therefore needs a temporary assembly trigger (see §4.1). | grep of `src`; string dump of `VSCommands.class` in beta.9 jar |

---

## 2. Approach: runtime-only FILE swap (what actually worked)

> **History.** The original design recommended `-Pvs2_version=2.3.0-beta.9 runServer` on the (incorrect)
> assumption F1 that `vs2_version` feeds only the runtime classpath. Execution disproved F1: the
> `implementation` dependency feeds compileClasspath too, so `compileJava` broke (§1 F1). Two further
> approaches were investigated and rejected before the working one was found.

**WORKING APPROACH — runtime-only file swap via init script (no `-Pvs2_version`):**

Keep `vs2_version=2.4.11` (compile classpath untouched). In an external init script
(`%TEMP%\opencode\smoke23.init.gradle`, §3.1), at `afterEvaluate`:
1. `runtimeClasspath.exclude group: 'org.valkyrienskies', module: 'valkyrienskies-120-forge'` — drop the
   2.4.11 deobf module from the RUNTIME classpath only.
2. Create a `smoke23Runtime` configuration holding `files(<deobf 2.3 forge jar>)` and
   `runtimeClasspath.extendsFrom(smoke23Runtime)`. (Gradle forbids declaring deps directly on
   `runtimeClasspath`; a sibling configuration + `extendsFrom` is the sanctioned route.)
3. The deobf 2.3 jar is read from FG's cache:
   `~/.gradle/caches/forge_gradle/deobf_dependencies/org/valkyrienskies/valkyrienskies-120-forge/2.3.0-beta.9_mapped_official_1.20.1/valkyrienskies-120-forge-2.3.0-beta.9_mapped_official_1.20.1.jar`.
   It is generated once by `gradlew "-Pvs2_version=2.3.0-beta.9" compileJava` (that compile FAILS with the
   5 expected symbol errors, but the deobf happens during classpath resolution, before javac). The init
   script verifies the jar's epoch via marker entries (`ShipAssemblyKt` present / `ShipAssembler` absent).

Why this works: FG 6.0.54 `MinecraftRunTask.exec()` builds the run classpath at EXECUTION time from
`configurations.runtimeClasspath.copyRecursive()` (+ minecraft artifacts + mod classes) — bytecode-verified.
`compileJava` uses `compileClasspath`, which is never touched. By F2+F3 the runtime core follows the forge
jar atomically (impl+api-game shadowed, api+util JiJ, all `1.1.0+cf6990a85d`). KFF 4.11.0, Forge 47.4.2,
mappings, `mods.toml` ranges: untouched (F9).

**Rejected alternatives (all investigated 2026-11-30)**

| Alternative | Why rejected |
|---|---|
| `-Pvs2_version=2.3.0-beta.9` (original plan) | Swaps compileClasspath too (F1 corrected) → `compileJava` FAILED, 5 `cannot find symbol` errors. |
| `-Pvs_core_version=1.1.0+cf6990a85d` (naive core swap) | `core:internal:1.1.0+cf6990a85d` does not exist (404, F6) → resolution fails. |
| Init script swapping `compileOnly` `internal` → `api-game` + 2.3 core ("full 2.3 compile") | `VsCompat24`, `PhysObjectAttachment`, `PhysBlockStateInfoProvider` have hard compile deps on 2.4-only types (F6). Would need a separate sourceSet/flavor — a build-architecture project, and it would no longer test the shipping jar. |
| (a) `runtimeClasspath` version substitution / adding 2.3 to `__obfuscated` | FG deobf resolves the raw jar from the `__obfuscated` configuration; Gradle conflict-resolves ONE version per module, so with 2.4.11 AND 2.3.0-beta.9 declared there the repo mis-serves artifacts (verified: it wrote the deobfed **2.4.11** jar into the **2.3** cache slot and failed to serve `2.4.11_mapped` at all). **Never add a second VS version to `__obfuscated`.** |
| Editing `gradle.properties` temporarily | Violates the "no committed-build-file changes" rule; risk of accidental commit / daemon property leakage. |
| Production-style Forge server install with mods folder | Valid complement (tests reobf jar + real JiJ extraction), but heavier setup; the dev `runServer` path uses the same FML loading. Optional follow-up, not required. |

---

## 3. Phase A — headless dedicated-server smoke (zero source changes)

### 3.1 Init script (create OUTSIDE the repo)

Create `C:\Users\ilyan\AppData\Local\Temp\opencode\smoke23.init.gradle`:

```groovy
// smoke23.init.gradle — VS 2.3 runtime smoke overlay for FrontMine (Forge 1.20.1, FG 6.0.54).
// Apply with -I. NEVER commit. No committed build file or source is modified.
// Approach (b): runtime-only FILE swap. compileClasspath stays 2.4.11; runtimeClasspath excludes the
// VS module and adds the already-deobfuscated 2.3 forge jar from FG's cache. See §2 for why.
// PREREQUISITE: generate the deobf 2.3 jar once:
//   gradlew --no-daemon "-Pvs2_version=2.3.0-beta.9" compileJava   (FAILS with 5 expected symbol errors; deobf still happens)
// USAGE:
//   gradlew --no-daemon --console=plain -I <this file> runServer                            (2.3 smoke)
//   gradlew --no-daemon --console=plain -I <this file> "-PsmokeVsVersion=2.4.11" runServer  (baseline re-check, no swap)
gradle.beforeProject { p ->
    if (p != p.rootProject) return
    p.afterEvaluate {
        def baseline = '2.4.11'
        def target = (p.findProperty('smokeVsVersion') ?: '2.3.0-beta.9').toString()

        // Guard 1: compile baseline must NOT be overridden (no -Pvs2_version!).
        if (p.findProperty('vs2_version') != baseline) {
            throw new GradleException("smoke: vs2_version=${p.findProperty('vs2_version')} != ${baseline}. " +
                    "Do NOT pass -Pvs2_version: compileClasspath must stay at the baseline. " +
                    "Select the runtime target with -PsmokeVsVersion=<version>.")
        }
        // Guard 2: compile-time core stays baseline; runtime core ships inside the VS forge jar.
        if (p.findProperty('vs_core_version') != '1.1.0+cf208d8b56') {
            throw new GradleException('smoke: do NOT override vs_core_version — runtime core ships inside the VS2 jar')
        }

        if (target != baseline) {
            def mapped = "${target}_mapped_${p.findProperty('mapping_channel')}_${p.findProperty('mapping_version')}"
            def jar = new File(p.gradle.gradleUserHomeDir,
                    "caches/forge_gradle/deobf_dependencies/org/valkyrienskies/valkyrienskies-120-forge/${mapped}/valkyrienskies-120-forge-${mapped}.jar")
            if (!jar.isFile()) {
                throw new GradleException("smoke: deobf jar missing: ${jar}\nGenerate it once: gradlew --no-daemon \"-Pvs2_version=${target}\" compileJava (expect 5 javac symbol errors; deobf still happens).")
            }
            // Integrity guard: the cache slot must really contain the TARGET epoch (a previous
            // experiment polluted the 2.3 slot with 2.4 content once — never again).
            def zf = new java.util.zip.ZipFile(jar)
            try {
                def entries = zf.entries().collect { it.name } as Set
                def has23 = entries.contains('org/valkyrienskies/mod/common/assembly/ShipAssemblyKt.class')
                def has24 = entries.contains('org/valkyrienskies/mod/common/assembly/ShipAssembler.class')
                if (target.startsWith('2.3') && (!has23 || has24)) {
                    throw new GradleException("smoke: deobf cache slot ${mapped} not genuine 2.3 (has23=${has23}, has24=${has24}). Delete the slot dir and regenerate.")
                }
                if (target.startsWith('2.4') && (!has24 || has23)) {
                    throw new GradleException("smoke: deobf cache slot ${mapped} not genuine 2.4 (has23=${has23}, has24=${has24}).")
                }
            } finally {
                zf.close()
            }

            // Runtime-only swap: drop the 2.4 module from runtimeClasspath, add the target jar file
            // via a dedicated configuration (Gradle forbids declaring deps on runtimeClasspath itself).
            def rc = p.configurations.getByName('runtimeClasspath')
            rc.exclude group: 'org.valkyrienskies', module: 'valkyrienskies-120-forge'
            def smokeCfg = p.configurations.create('smoke23Runtime')
            p.dependencies.add('smoke23Runtime', p.files(jar))
            rc.extendsFrom(smokeCfg)
            p.logger.lifecycle("smoke23: runtimeClasspath VS module excluded; runtime jar = ${jar.name} (${jar.length()} B); compile stays ${baseline}")
        } else {
            p.logger.lifecycle("smoke23: baseline re-check mode (runtime VS ${target}); no classpath swap")
        }

        // FG 6.0.54 never sets standardInput on run tasks. Feed console commands — but DELAYED.
        // CRITICAL timing gotcha (verified 2026-11-30): Forge's DedicatedServer.handleConsoleInput
        // captures createCommandSourceStack() AT ENQUEUE TIME. The console handler thread starts in
        // initServer() BEFORE levels exist, so commands piped at process start capture a source with
        // level=null (overworld() is null then) -> /frontmine physics status NPEs in VSGameUtilsKt.getDimensionId
        // (Kotlin non-null receiver) on BOTH epochs. Pipe via PipedInputStream and write the commands
        // only AFTER "Done (" appears in run-server/logs/latest.log (source then has a level).
        def cmds = (p.findProperty('smokeCommands') ?: 'frontmine physics status\nstop\n').toString()
        def pipedOut = new java.io.PipedOutputStream()
        def pipedIn = new java.io.PipedInputStream(pipedOut)
        def serverLog = p.file('run-server/logs/latest.log')
        p.tasks.matching { it.name == 'runServer' }.configureEach { t ->
            t.standardInput = pipedIn
            t.doFirst {
                // Remove stale latest.log so the feeder cannot match a previous run's "Done (".
                if (serverLog.exists()) { serverLog.delete() }
                Thread.startDaemon('smoke23-stdin-feeder') {
                    def deadline = System.currentTimeMillis() + 240000
                    boolean ready = false
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            if (serverLog.exists() && serverLog.getText('UTF-8').contains('Done (')) { ready = true; break }
                        } catch (IOException ignored) { }
                        Thread.sleep(500)
                    }
                    if (!ready) { p.logger.warn('smoke23: "Done (" not seen within 240s; feeding commands anyway (best effort)') }
                    pipedOut.write(cmds.getBytes('UTF-8'))
                    pipedOut.flush()
                    p.logger.lifecycle("smoke23: console commands fed after boot (ready=${ready})")
                }
            }
        }
        p.logger.lifecycle("smoke23: runServer stdin='${cmds.replace('\n', '\\n')}' (delayed until 'Done (')")
    }
}
```

> **Note on the delayed stdin.** The original design's `ByteArrayInputStream` piped at process start is
> **broken**: Forge captures the command source at enqueue time (before levels exist), so `getLevel()` is
> null and `frontmine physics status` NPEs on both epochs. The working script waits for `Done (` in `latest.log`
> before writing commands. This is a harness fix, not a mod change.

### 3.2 One-time setup + run (PowerShell)

```powershell
Set-Location G:\PhysMod
# run-server/ is gitignored; pre-accept the EULA so the headless run doesn't stall
New-Item -ItemType Directory -Force -Path run-server | Out-Null
Set-Content -Path run-server\eula.txt -Value "eula=true" -Encoding ascii

# ONE-TIME: generate the deobf 2.3 jar in FG's cache. This compile FAILS (5 expected symbol
# errors) but the deobf happens during classpath resolution, before javac. Verify the jar exists:
#   ~/.gradle/caches/forge_gradle/deobf_dependencies/org/valkyrienskies/valkyrienskies-120-forge/
#     2.3.0-beta.9_mapped_official_1.20.1/valkyrienskies-120-forge-2.3.0-beta.9_mapped_official_1.20.1.jar
.\gradlew.bat --no-daemon "-Pvs2_version=2.3.0-beta.9" compileJava   # expected exit 1

# Fresh world per epoch (2.3 ship serialization != 2.4). Remove any prior world + logs.
Remove-Item -Recurse -Force run-server\world,run-server\logs -ErrorAction SilentlyContinue

$log = "C:\Users\ilyan\AppData\Local\Temp\opencode\smoke23.log"
# NOTE: NO -Pvs2_version here (compile stays 2.4.11). Quote -I and any -P token (PowerShell gotcha).
$p = Start-Process -FilePath ".\gradlew.bat" `
    -ArgumentList "--no-daemon","--console=plain",
                  "-I","C:\Users\ilyan\AppData\Local\Temp\opencode\smoke23.init.gradle",
                  "runServer" `
    -WorkingDirectory "G:\PhysMod" `
    -RedirectStandardOutput $log -RedirectStandardError "$log.err" `
    -PassThru -NoNewWindow

# Watchdog: 7 min cap. Boot ~20-30 s; commands fed after "Done (".
if (-not $p.WaitForExit(420000)) { taskkill /T /F /PID $p.Id; throw "smoke23: TIMEOUT — inspect $log" }
$p.WaitForExit(); "exit=$($p.ExitCode)"   # call parameterless WaitForExit() before reading ExitCode

Select-String -Path $log -Encoding UTF8 -Pattern `
  "compat layer active|re-attach hook|common setup complete|FrontMine active|Done \(|Stopping server|API handle unavailable|invocation failed|lazy init|NoClassDefFoundError|Unknown command|physics tick failed|Command exception|BUILD "
```

Notes:
- `forge.logging.console.level=debug` is already configured (`build.gradle:32`) → all markers are visible.
- **Command exception stacktraces are hidden by default.** FML's `log4j2.xml` sets
  `<Logger name="net.minecraft" level="${sys:forge.logging.mojang.level:-info}"/>`, so
  `Commands.LOGGER.isDebugEnabled()` is false and the `Command exception: /frontmine physics status` ERROR (with the
  stacktrace) is suppressed; the failure only surfaces as the generic `command.failed` hover-text. To see
  the real stacktrace, add a second init script that does
  `t.systemProperty 'forge.logging.mojang.level', 'debug'` on `runServer` (see `smoke23-debuglog.init.gradle`).
- The `ClassNotFoundException` WARN spam from `mixin` at boot (create/computercraft/ftbchunks/…) is VS2's
  **optional-compat mixin probing** for absent mods — expected noise, NOT a failure. Only CNFE/NCDFE
  referencing `org.valkyrienskies.*` or `com.physmod.*` classes is a real negative marker.
- `Too many physics frames in the physics frame queue` (VS `core.impl.shadow`) during spawn-area prep is a
  VS-internal warning while the game thread is busy world-genning; observed on 2.3, not a smoke failure.
- If the stdin wiring ever fails (FG upgrade, terminal handler quirks), fallback: run in background, poll
  `$log` for the markers, then `taskkill /T /F /PID`; use RCON for `/frontmine physics status` or accept boot-only coverage.

### 3.3 Expected log markers (pass criteria)

Positive, in roughly this order:

| Marker (substring) | Source | Proves |
|---|---|---|
| FML mod list contains `valkyrienskies` **2.3.0-beta.9** and `kotlinforforge` 4.11.0 | Forge mod discovery | the swap actually took effect (not a cached 2.4 run) |
| `FrontMine VS compat layer active: VS 2.3 implementation.` | `VsCompatProvider.java:41` | **detection picked VsCompat23** (F5) |
| `[VS2.3 compat] ShipForcesInducer re-attach hook registered (20 tick period).` | `VsCompat23.java:201` | `registerAttachments()` ran on the 2.3 path |
| `FrontMine common setup complete (Valkyrien Skies 2 integration ready).` | `PhysMod.java:60` | setup finished on the main thread via `enqueueWork` |
| `FrontMine active \| Dimension: minecraft:dimension:minecraft:overworld \| Ships in dim: 0 loaded / 0 total (global: 0)` | `/frontmine physics status` → `en_us.json` | **reflection world-access handles resolve and work**: `IShipObjectWorldServerProvider.getShipObjectWorld` (§3.4), `ServerShipWorldCore.getLoadedShips/getAllShips`, `QueryableShipData` iteration (`PhysModCommands.java:39-65`). **Dimension string format:** `VSGameUtilsKt.getDimensionId` returns `registryName + ":" + location` = `minecraft:dimension:minecraft:overworld` — **bytecode-identical in 2.3 AND 2.4** (the earlier `minecraft:overworld` expectation was wrong). |
| `Done (` … `)! For help, type "help"` | vanilla dedicated server | full boot, **no ClassNotFound/LinkageError crash on dedicated server** |
| `Stopping server` + `exit=0` | `stop` command | clean shutdown, self-terminating run |

Negative — **none of these may appear** (each is a failure signal, not noise):

| Forbidden substring | Meaning |
|---|---|
| `[VS2.3 compat] API handle unavailable:` | a `Vs23Handles` resolution hit the **FAILED sentinel** (`Vs23Handles.java:74`). Logged at most once per key — even a single line fails the smoke. |
| `[VS2.3 compat] invocation failed:` | a resolved handle threw at call time (`VsCompat23.java:771`) |
| `[VS compat] lazy init` | SPI touched before common setup / off-thread (`VsCompatProvider.java:72-77`) |
| `NoClassDefFoundError`, `ClassNotFoundException` | 2.4-only class accidentally loaded on 2.3 (e.g. `VsCompat24`, `PhysObjectAttachment`, `core.internal.*`) |
| `Unknown command` | command queued before registration (should be impossible per F8 — investigate if seen) |
| `physics tick failed for ship` | inducer proxy threw on the physics thread (only possible with ships present) |

**Phase A coverage:** detection, attachment-hook registration, world-access reflection, status command,
dedicated-server class loading, graceful shutdown. *Not* covered: force queue / inducer proxy (needs a
ship) → Phase B.

### 3.4 DISCOVERED BUG (2026-11-30): `Vs23Handles.getShipObjectWorld` fails on a DEDICATED server

**Symptom (without fix):** `frontmine physics status` prints `0 loaded / 0 total (global: 0)` but the log carries the
negative marker
`[VS2.3 compat] API handle unavailable: VSGameUtilsKt.getShipObjectWorld (java.lang.RuntimeException:
Attempted to load class net/minecraft/client/multiplayer/ClientLevel for invalid dist DEDICATED_SERVER)`.
The world-access handle degrades to the FAILED sentinel, so the reflection path is **not** actually
exercised (zeros come from the `Collections.emptyList()` fallback). This is a **FAIL** per §3.3.

**Root cause:** `Vs23Handles.getShipObjectWorld()` did
`VSGameUtilsKt.class.getMethod("getShipObjectWorld", ServerLevel.class)`. `Class.getMethod` eagerly resolves
the parameter types of **all** same-named overloads. `VSGameUtilsKt.getShipObjectWorld` is overloaded on
`Level`, `MinecraftServer`, `ServerLevel`, **`Minecraft` and `ClientLevel`** (client-only). On a dedicated
server Forge's `RuntimeDistCleaner` rejects loading `ClientLevel` → `RuntimeException` → handle FAILED.
This is **dedicated-server-only**; on the integrated client all overloads load fine, which is why static
descriptor audits and any client run missed it. Audit of every other `Vs23Handles` target
(`ServerShipWorldCore`/`ShipWorldCore`/`ServerShipWorld`/`ShipWorld`, `ShipAssemblyKt`, `VSCoreCommands`,
`ServerShip`/`LoadedServerShip`/`Ship`/`LoadedShip`, all 5 constraint classes, `ShipTeleportDataImpl`,
`ValkyrienSkiesMod`, `ShipForcesInducer`) found **no other client-only parameter types** — this is the sole
affected handle.

**VERIFIED FIX (first applied temporarily → smoke PASS → reverted; then APPLIED PERMANENTLY 2026-11-30 → smoke re-run PASS, see §3.5):**
Reflect instead on the no-arg interface method that the `ServerLevel` overload delegates to. Bytecode of
2.3 `getShipObjectWorld(ServerLevel)` → `getShipObjectWorld(level.getServer())` →
`((IShipObjectWorldServerProvider) server).getShipObjectWorld()`. `MinecraftServer` implements
`IShipObjectWorldServerProvider` via VS mixin; the interface exists in **both** epochs (2.3 returns
`apigame.ServerShipWorldCore`, 2.4 returns `internal.VsiServerShipWorld`) and has **no client overloads**.

```java
// Vs23Handles.getShipObjectWorld()
return get("IShipObjectWorldServerProvider.getShipObjectWorld", () ->
        cls("org.valkyrienskies.mod.common.IShipObjectWorldServerProvider")
                .getMethod("getShipObjectWorld"));

// VsCompat23.world(ServerLevel level) — receiver is MinecraftServer, not null:
return invokeQuiet(method, level.getServer());
```

**Status: APPLIED PERMANENTLY (2026-11-30) — open item CLOSED.** The fix now lives in the sources:
- `Vs23Handles.java` — `getShipObjectWorld()` (lines 92-109) resolves
  `cls("org.valkyrienskies.mod.common.IShipObjectWorldServerProvider").getMethod("getShipObjectWorld")`
  under cache key `IShipObjectWorldServerProvider.getShipObjectWorld`; the FAILED-sentinel + cache
  machinery is unchanged. The class-javadoc descriptor bullet (lines 30-35) documents the new target and
  the dedicated-server hazard; the now-unused `VSGameUtilsKt` import was removed.
- `VsCompat23.java` — `world(ServerLevel)` (lines 644-653) invokes the handle with receiver
  `level.getServer()` (the `MinecraftServer`, which implements the interface via VS mixin
  `org.valkyrienskies.mod.mixin.server.MixinMinecraftServer` — bytecode-verified in the beta.9 jar).

Re-verification with the permanent fix: `gradlew build` vs 2.4.11 **BUILD SUCCESSFUL**; Phase A smoke
re-run (`smoke23-permanent.log`) **PASS** — all §3.3 positive markers, zero negative markers (in particular
no `API handle unavailable`), `Done (23.624s)`, `Stopping server`, `BUILD SUCCESSFUL` (exit 0). Re-audit of
every other `Vs23Handles` `getMethod`/`getConstructor` target against the deobf beta.9 jar bytecode
(javap, incl. inherited `ShipWorld`/`ServerShipWorld` declarations): **no client-only parameter types
anywhere** — `VSGameUtilsKt.getShipObjectWorld` was the sole affected handle. Baseline: build without `-P`
green, 2.4.11 boot re-check PASS (`baseline24-permanent-boot.log`), build-file hashes unchanged. Not
committed (repo has no commits yet); PUNCH/HANDLE/ROPE/PUSHING untouched.

### 3.5 Execution result (2026-11-30)

| Run | Config | Outcome |
|---|---|---|
| `smoke23-final.log` | approach (b), **unfixed** handles | boot/detection/setup PASS; status printed zeros BUT `API handle unavailable` negative marker → **FAIL** (§3.4 bug) |
| `smoke23-fixed2.log` | approach (b) + **temporary §3.4 fix** | **ALL positive markers, ZERO negative markers, exit 0 → PASS** |
| `baseline24-boot.log` | `-PsmokeVsVersion=2.4.11` (no swap), restored sources | `VS 2.4 implementation` + status + clean stop, zero negative markers → **PASS** |
| `smoke23-permanent.log` | approach (b) + **PERMANENT §3.4 fix** (2026-11-30) | **ALL positive markers, ZERO negative markers, `Done (23.624s)`, `Stopping server`, BUILD SUCCESSFUL (exit 0) → PASS** |
| `baseline24-permanent-boot.log` | `-PsmokeVsVersion=2.4.11` (no swap), permanent fix in sources | `VS 2.4 implementation` + status + clean stop, zero negative markers → **PASS** |

Positive markers captured (fixed run): FML `valkyrienskies … versions {2.3.0-beta.9}` + `kotlinforforge …
{4.11.0}`; `FrontMine VS compat layer active: VS 2.3 implementation.`; `[VS2.3 compat] ShipForcesInducer
re-attach hook registered (20 tick period).`; `FrontMine common setup complete (…)`; `FrontMine active |
Dimension: minecraft:dimension:minecraft:overworld | Ships in dim: 0 loaded / 0 total (global: 0)`;
`Done (20.766s)!`; `Stopping server`; `BUILD SUCCESSFUL`.

Baseline restoration (§5): `gradlew build` (no `-P`) **BUILD SUCCESSFUL** vs 2.4.11; `build.gradle`,
`gradle.properties`, `settings.gradle`, `mods.toml` SHA256 **unchanged** vs `baseline-hashes.txt`;
`Vs23Handles.java`/`VsCompat23.java` restored from `.bak`, SHA256 **identical** to pre-smoke.

Permanent-fix run (2026-11-30): positive markers captured in `smoke23-permanent.log` — FML
`valkyrienskies … versions {2.3.0-beta.9}` + `kotlinforforge … {4.11.0}`; `FrontMine VS compat layer active:
VS 2.3 implementation.`; `[VS2.3 compat] ShipForcesInducer re-attach hook registered (20 tick period).`;
`FrontMine common setup complete (…)`; `FrontMine active | Dimension: minecraft:dimension:minecraft:overworld |
Ships in dim: 0 loaded / 0 total (global: 0)`; `Done (23.624s)!`; `Stopping server`; `BUILD SUCCESSFUL in
1m 5s`. All nine exact §3.3 forbidden substrings: **0 hits** (the 66 `ClassNotFoundException` lines are the
documented optional-compat mixin probing noise; none reference `org.valkyrienskies.*`/`com.physmod.*`).
The `.err` "Pipe broken" is Gradle's `DisconnectableInputStream` reader noticing pipe teardown at JVM exit
— harness noise, identical to the earlier PASS runs. Baseline: `gradlew build` (no `-P`) **BUILD
SUCCESSFUL** again post-smoke; build-file SHA256 **unchanged**; source hashes intentionally changed (only
the two compat files — recorded in `permanent-fix-src-hashes.txt`).

---

## 4. Phase B — physics gameplay on 2.3 (PUNCH torque W1, HANDLE hold)

Run the dev client against the same override (no init script needed):

```powershell
Set-Location G:\PhysMod
.\gradlew.bat --no-daemon -Pvs2_version=2.3.0-beta.9 runClient
```

Create a singleplayer world **with cheats enabled**. The integrated server runs the identical
`VsCompatProvider`/`VsCompat23` code path as the dedicated server.

### 4.1 Getting a non-static ship (prerequisite)

There is no in-game assembly trigger today (F12): `VsBridge.assemblePhysicalObject` has no callers and
VS2 2.3 has no creation command. Options, in order of preference:

- **B1 — temporary debug command (recommended for the smoke; REVERT afterwards).** At smoke-execution
  time only, add to `PhysModCommands.register` (on the `frontmine` root builder, next to the `physics` subtree):

  Before editing, snapshot the file (the repo has no commits, so `git checkout` cannot revert it):
  `Copy-Item src\main\java\com\physmod\command\PhysModCommands.java $env:TEMP\opencode\PhysModCommands.java.bak`
  — restore from that backup after Phase B.

  ```java
  // TEMPORARY smoke-only — DO NOT COMMIT. Revert: restore the .bak snapshot (see above).
  .then(Commands.literal("smoke-assemble")
      .executes(ctx -> {
          net.minecraft.server.level.ServerLevel level = ctx.getSource().getLevel();
          BlockPos origin = BlockPos.containing(ctx.getSource().getPosition());
          java.util.Set<BlockPos> blocks = new java.util.HashSet<>();
          for (int x = -1; x <= 1; x++)
              for (int z = -1; z <= 1; z++)
                  blocks.add(origin.offset(x, -1, z));   // 3x3 platform at foot level
          return VsBridge.assemblePhysicalObject(level, blocks, 1.0).isPresent() ? 1 : 0;
      }))
  ```

  Place a 3×3 oak-plank platform where you stand, run `/frontmine smoke-assemble`, **step off** (you must
  not stand on the target ship — punch gate). This also exercises the 2.3 assembly reflection handle
  `ShipAssemblyKt.createNewShipWithBlocks` at scale 1.0. After Phase B: restore the `.bak` snapshot and
  verify the file hash matches the pre-smoke value (§5). (Long-term: replace with a proper GameTest under
  the existing `gameTestServer` run — out of scope here.)
- **B2 — no source change at all:** skip ship-dependent checks and record Phase B as *blocked on an
  assembly trigger*. Phase A alone still validates detection + world access. Do **not** load a
  2.4-created world into 2.3 to obtain a ship (ship serialization differs across epochs — corruption risk).

### 4.2 Checks

| # | Step | Expected on 2.3 |
|---|------|-----------------|
| B-1 | `/frontmine physics status`, then look at the ship and `/frontmine physics inspect` | status shows `1 loaded / 1 total (global: 1)`; inspect prints id/slug/mass/position — proves `getShipObjectManagingPos` (direct common) + `getById` via reflected world |
| B-2 | **PUNCH torque, unrotated:** empty hand, standing on ground beside the ship, aim horizontally at an **edge** block (offset from COM), single left-click | strong-attack sound; ship **translates and rotates** (impulse at offset → torque via `applyInvariantForceToPos`). Punch through the COM → mostly translation. No `invocation failed` / `physics tick failed` in the log. Proves: `saveAttachment`/`getAttachment`/`setAttachment` handles, `ShipForcesInducer` proxy registered in the live inducer list, force queue drained on the 60 Hz physics thread |
| B-3 | **PUNCH W1 fix (rotated ship):** rotate the ship to a known yaw (e.g. 45°) with VS2's own command — `/vs teleport <slug-or-id> ~ ~ ~ <euler-angles>` (confirm exact argument order via tab-completion; `VSCommands` supports `position / euler-angles / velocity / angular-velocity`). Repeat the edge punch from the same world direction | **world-space rotation response matches the unrotated case** (same spin sense about the same world axis). The axis fix (2026-12-02) passes a BODY-axes offset `modelPos − transform.getPositionInShip()` to `applyInvariantForceToPos` (`PhysObjectCore.applyCommand`, WORLD_FORCE branch); the native solver rotates the body offset itself (`torque = rot(pos) × force`, force WORLD). The earlier W1 world-offset conversion (`shipToWorld·modelPos − positionInWorld`) was double-rotated by the native — wrong torque on a rotated ship. A broken frame conversion would flip/skew the torque axis when the ship is rotated. Repeat at ~90° yaw for confidence; optionally repeat with the ship flipped (roll ~180°) — the spin sense must still match the world-space expectation |
| B-4 | **HANDLE hold:** place a handle block on a support block on the ship; empty-hand grab (attack input while looking at the handle); hold, scroll to change rest length, release | ship is pulled toward the grab goal / held against gravity (Mode-1 spring, rest 2.2, clamp 120 N); release transfers grab-point velocity (clamped 2 bl/tick). Forces flow through the same queue → inducer proxy; angular damping (Mode 2) uses `enqueueWorldTorque` → `applyInvariantTorque`. Log stays free of the negative markers |
| B-5 | **Persistence + re-attach:** save & quit, rejoin the same world, wait ≥1 s, punch again | persisted `PhysObjectCore` deserializes (Jackson), the 1 Hz `ReattachTicker` re-attaches the non-persistent inducer proxy (`VsCompat23.java:338-380`); punch still moves the ship. No duplicate-attachment side effects |
| B-6 | *(optional, phase-0 W1)* open a **different** world afterwards | no stale constraint-companion leakage (`WorldChangeListener` clears on `ServerAboutToStartEvent`); only meaningful if constraints were created — see coverage gap below |
| B-7 | *(optional, dedicated parity)* repeat B-2/B-4 on a real dedicated server: run Phase A's command with `-PsmokeCommands="frontmine physics status\n"` (no `stop`), set `online-mode=false` in `run-server/server.properties`, join `localhost` with a second dev client | identical behavior; proves the force path on a true dedicated server, not only the integrated one |

**Known coverage gap (record, don't block):** constraint handles (`VSAttachmentConstraint`/`VSRopeConstraint`/
orientation composites, `createNewConstraint`, `removeConstraint`, `getDimensionToGroundBodyIdImmutable`)
and `teleportShip`/`scaleShip` handles have **no gameplay callers yet** (F12), so Phase B cannot exercise
them. They remain statically verified only (`VS2_23_COMPAT.md` addendum). If desired, extend the temporary
debug command with a `smoke-constrain` literal calling `PhysJointHelper.createDistanceConstraint` between
the ship and the world anchor (null side → ground body id) — same revert discipline.

---

## 5. Baseline restoration & verification (mandatory after the smoke)

```powershell
Set-Location G:\PhysMod
# The repo has NO commits yet (everything untracked) -> verify by hash, not git diff.
# BEFORE the smoke, record baseline hashes:
#   Get-FileHash build.gradle, gradle.properties, settings.gradle, src\main\resources\META-INF\mods.toml |
#     Format-List | Out-File $env:TEMP\opencode\baseline-hashes.txt
# AFTER the smoke, re-run Get-FileHash on the same files and compare; also confirm no new files
# outside docs/ and the gitignored run dirs (git status --porcelain shows only pre-existing untracked entries).
git status --porcelain

# 1) Baseline build must still be green against 2.4.11 (no -P overrides!)
.\gradlew.bat --no-daemon build

# 2) Baseline runtime re-check with the SAME init script (guard accepts 2.4.11 target):
#    fresh world recommended: delete run-server\world first (2.3 world data is not 2.4-compatible)
.\gradlew.bat --no-daemon --console=plain `
  -I C:\Users\ilyan\AppData\Local\Temp\opencode\smoke23.init.gradle `
  -PsmokeVsVersion=2.4.11 runServer
# expect: "FrontMine VS compat layer active: VS 2.4 implementation." + status line + clean stop
```

The `-P` override never persists: it is not written to any file, and `org.gradle.daemon=false` prevents a
warm daemon from carrying project properties between invocations. FG's deobf cache keeps both VS versions
side by side keyed by coordinates — no cross-contamination.

---

## 6. Risks & mitigations

| Risk | Mitigation |
|---|---|
| **`+hash` CI builds drift deps** (beta.5/6: mixinextras 0.3.5 vs 0.2.0, floating core hashes) | Use **plain `2.3.0-beta.9` only** (verified published jar + POM, F4). Never target `2.3.0-beta.5+…`/`beta.6+…` for the smoke. |
| **MixinExtras version clash** (2.3 JiJ 0.2.0 vs 2.4 JiJ 0.4.1) | Exactly one VS2 jar on the classpath per run — the `-P` swap replaces, never adds. FrontMine itself has no mixins/MixinExtras usage (F10). Don't drop a second VS jar into any mods folder. |
| **Core artifact swap conflicts** (`internal` 404 at cf6990a85d; `api-game` absent in 2.4; mixed epochs on one classpath) | Don't swap core at all: runtime core is inside the forge jar (F3); init-script Guard 2 rejects any `vs_core_version` override. Compile classpath stays 2.4.11 (F6). |
| **Accidental permanent baseline change** | No file edits; `-P` per invocation; init script outside the repo; §5 hash comparison + baseline build/boot re-check. Never put the override into `GRADLE_USER_HOME/gradle.properties` or `ORG_GRADLE_PROJECT_*` env vars. |
| **World-data incompatibility between epochs** (2.3 ship serialization ≠ 2.4) | Fresh world per epoch: delete `run-server\world` (gitignored) before switching, or use distinct `level-name`s. Never load a 2.4-created world on 2.3. |
| **Server never stops / hangs** (FG stdin not wired by default, F7; or crash before reading `stop`) | Init script wires `standardInput`; 7-minute watchdog + `taskkill /T /F /PID` kills the whole process tree; crash itself is a smoke failure — inspect `run-server/crash-reports/` and `$log.err`. |
| **EULA stall on first headless run** | Pre-create `run-server/eula.txt` (§3.2). |
| **First-run cost** (download 13.8 MB + deobf of the 2.3 jar) | Expected; watchdog budget 7 min. Subsequent runs use FG's cache. |
| **Detection false-positive** (broken/partial VS install degrades to 2.3 via `LinkageError` catch) | Verify the FML mod list actually shows 2.3.0-beta.9 *and* the marker says `VS 2.3 implementation` — both, not just one. |
| **2.3 `PhysShip` is "thin"** (no velocity/mass/inertia; damping reads ≤50 ms-stale game-stage snapshot) | Expect slightly different damping *feel* vs 2.4 — that is documented behavior (`VsCompat23` javadoc), not a failure. Judge B-2/B-3 by direction/sense of motion, not exact velocities. |
| **scale ≠ 1 MODEL_FORCE divergence** (2.4 scales force by scale³, 2.3 doesn't — audit S2) | Smoke at **scale 1.0 only**. |
| **KFF/Kotlin mismatch** | Keep KFF 4.11.0 (2.3 core Kotlin 1.8.22 runs on newer stdlib; F9). Do not "fix" 2.3 by changing KFF. |
| **Commands queued before registration** | Verified impossible ordering (F8); `Unknown command` is a negative marker anyway. |

---

## 7. Pass/fail summary

**PASS** iff all of:
1. Phase A: exit 0; all positive markers of §3.3 present (incl. `VS 2.3 implementation` and the status
   line); zero negative markers; FML mod list shows beta.9.
2. Phase B (if B1 trigger used): B-1…B-5 behave as tabulated; rotated-ship punch torque is
   world-consistent (W1); log free of negative markers throughout.
3. §5: build-file/source hashes identical to pre-smoke values (and the B1 debug command reverted from
   its `.bak`); baseline `build` green; baseline boot prints `VS 2.4 implementation`.

Any FAILED-sentinel line, `invocation failed`, ClassNotFound/LinkageError, or a 2.4 selection on the
beta.9 runtime = **FAIL** → capture `smoke23.log`, `run-server/logs/latest.log`, crash reports; the
reflection descriptors in `Vs23Handles` are the first suspects (they are the only 2.3-specific surface).

**VERDICT (2026-11-30 execution, updated after permanent fix):**
- **Phase A: PASS** *with the §3.4 handle fix* — exit 0, all §3.3 positive markers, zero negative
  markers, FML shows beta.9. First proven with the temporary fix (`smoke23-fixed2.log`), then re-proven
  with the fix **applied permanently** (`smoke23-permanent.log`). **Without** the fix it is **FAIL** (the
  `API handle unavailable` sentinel fires on the dedicated server — §3.4). The permanent application is
  **DONE** (sources updated, build + smoke + baseline re-verified); the open item is closed.
- **Phase B: NOT RUN** (needs an assembly trigger / interactive client; out of scope for this headless run).
- **§5 baseline restoration: PASS** — build-file hashes identical, baseline `build` green,
  baseline boot prints `VS 2.4 implementation` (`baseline24-boot.log`, re-confirmed with the permanent fix
  in sources: `baseline24-permanent-boot.log`). Source hashes: identical after the temporary-fix revert;
  intentionally changed (two compat files only) after the permanent application.

---

## 8. Sources

- Repo: `build.gradle` (deps 103-130, runs 28-61, processResources 132-152), `gradle.properties`,
  `src/main/resources/META-INF/mods.toml`, `src/main/resources/frontmine.mixins.json`,
  `com.physmod.physics.compat.{VsCompatProvider,VsCompat23,Vs23Handles,VsCompat24}`,
  `com.physmod.physics.{PhysObjectCore,VsBridge}`, `com.physmod.command.PhysModCommands`,
  `docs/VS2_23_COMPAT.md`, `docs/PHASE_STATE.md`.
- Maven (verified live 2026-11-30):
  <https://maven.valkyrienskies.org/org/valkyrienskies/valkyrienskies-120-forge/2.3.0-beta.9/valkyrienskies-120-forge-2.3.0-beta.9.pom>
  (jar + `.module` exist; `core:api-game:1.1.0+cf6990a85d` exists; `core:internal:1.1.0+cf6990a85d` → 404).
- Jar internals: jarjar `metadata.json` + entry scans of beta.9 / 2.4.11 forge jars and their nested
  `core:api` jars (detection markers, shadowed impl/api-game/internal, mixinextras 0.2.0 vs 0.4.1).
- ForgeGradle 6.0.54 `MinecraftRunTask` bytecode (no `standardInput` wiring);
  forge-1.20.1-47.4.2 sources patches (`Commands.java.patch` → `onCommandRegister`;
  `DedicatedServer.java.patch` → console thread in `initServer`).
- Lemma memory: `mf8625431e76b` (baseline dependency setup), `mb3b5a158e83d` (2.4 API gotchas).
