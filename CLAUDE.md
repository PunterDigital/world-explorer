# World Explorer — notes for Claude

Android app (Kotlin, Views + ViewBinding, no Compose) that fogs an OSM map and
clears circles where you've been. Single `:app` module, package
`co.shaypunter.worldexplorer`.

## Stack

- AGP 9.4 (built-in Kotlin: no `kotlin-android` plugin; KGP 2.4 pinned on the
  buildscript classpath), Gradle 9.8, KSP 2.3, Java 17 target; minSdk 24 /
  targetSdk 37 / compileSdk 37
- osmdroid (OSM raster tiles), Play Services fused location, Room (KSP)
- Foreground service `location/LocationTrackingService` does all recording;
  `MainActivity` toggles it between foreground (1 s) and background (30 s) cadence;
  in the background it drops to balanced every 3 min while stationary (`TrackingCadence`)

## Commands

Gradle 9.8 runs on JDK 17–25 (JDK 21 and the Android Studio JBR 25 both work):

```sh
export JAVA_HOME="/c/Program Files/Java/jdk-21.0.11"
./gradlew lintDebug testDebugUnitTest assembleDebug assembleRelease
./gradlew pixel6Api37DebugAndroidTest -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect
```

## Testing

- JVM unit tests in `app/src/test` (pure logic such as `TrailSmoother`,
  `GapFiller`, `nearbyBoxes`; no Android APIs there, they're stubs on the
  JVM). Keep maths out of Android classes so it stays testable; distances use
  `data/Geo.kt`'s `haversineMeters`, not `Location.distanceBetween`.
  `TestGeo.destination()` places a point N metres along a bearing.
- Instrumented tests in `app/src/androidTest` (Espresso + in-memory Room).
  `MainActivityE2ETest` grants location, launches, feeds a mock fused-location
  fix and checks it lands in the DB, then toggles tracking.
- Tests call `assumeEmulator()` and wipe the DB/prefs. **Never run
  `connectedAndroidTest` against Shay's phone**: AGP uninstalls the app after
  the run, deleting his explored area. Locally use the Gradle managed device
  (`pixel6Api37…`); CI uses `reactivecircus/android-emulator-runner`.
- `scripts/smoke-apk.sh <apk>` installs and launches a packaged APK on a
  running emulator and fails on crash or if the tracking service didn't start.
  CI runs it against the minified release APK, so R8 breakage is caught.
- Mock locations need `appops set <pkg> android:mock_location allow` and a
  `google_apis` image (fused location needs Play services).

## Releasing

- Bump `versionCode` (+1) and `versionName` in `app/build.gradle.kts`; the
  release workflow fails if the tag doesn't match `versionName`.
- Release APKs are signed with the committed debug keystore on purpose, so they
  update over Shay's existing install. Changing the signing key forces an
  uninstall (data loss): needs Shay's OK. Shay confirmed on 2026-10-14 (card
  #2429) that the public debug key is fine for this personal app: don't raise it again.
- Asset name: `WorldExplorer-vX.Y.Z.apk` (registry pattern `\.apk$`).

- Release bumps skip the heavy CI (Shay, Nov 14). The `Detect release bump` job runs
  `scripts/is-version-bump.mjs <base> <head>` (merge-base diff): when only the version lines in `app/build.gradle.kts` (`versionCode` / `versionName`)
  and `CHANGELOG.md` change, the `E2E (emulator)` job is skipped by `if:` (a skipped job still satisfies its required check). The tag's release workflow still builds and checks everything.
  Keep a release commit to exactly those edits, or it gets the full run. New version files go in the script's `RULES`.

## In-app updates (`update/`)

- On launch (at most once a day, `UpdatePolicy.shouldCheckForUpdate`) the app
  reads GitHub's `releases/latest`, caches the release in the `updates` prefs
  and shows the "Update to vX.Y.Z" chip under the % chip. Tapping it explains
  and opens "Install unknown apps" if needed, downloads the APK with
  DownloadManager into `getExternalFilesDir("updates")`, copies it straight
  into app-private `filesDir/updates` (`takeDownload`; other apps with storage
  permission can write the external folder on Android 7-10) and only then checks
  it (`rejectDownloadedApk`: our package, the advertised versionName, a higher
  versionCode, and GitHub's `sha256:` asset digest, which is required: a
  release without one is refused, #5617; and our own signature, below). The APK link must be https on
  `github.com` / `objects.githubusercontent.com` /
  `release-assets.githubusercontent.com` (`isAllowedApkUrl`; debug builds also
  allow loopback for the fake feed). A verified copy survives
  a relaunch (`downloadedApk` → Ready). The `${applicationId}.updates`
  FileProvider (ACTION_VIEW fallback) exposes only the private folder. The gear button's
  dialog has the "Check for updates" toggle and "Check now".
- "Download updates automatically" (settings, off by default, greyed out while
  checks are off, #4684): a found release downloads Wi-Fi only
  (`setAllowedOverMetered(false)`) with no tap. The chip keeps saying "Update
  to vX" while it downloads and "Install vX" once it's verified. A tap during
  a download still queued for Wi-Fi restarts it on any network; a tap during a
  running one follows it and opens the installer at the end
  (`tapDuringBackgroundDownload`). An automatic download that fails, is
  rejected or is cancelled records `autoDownloadSkippedVersion`, so that
  version is only retried by a tap (no loop over a bad release).
- An answer without a usable release (404, bad JSON, no APK, a refused link) throws `UnusableReleaseException` (#7627): the
  settings say the check failed, a release found earlier stays offered, and the next launch asks again. Only a readable
  release that isn't newer is "up to date".
- Installs go through a `PackageInstaller` session (`installWithSession`), not
  `ACTION_VIEW`, so World Explorer becomes the installer of record. On Android
  12+ the session asks for `USER_ACTION_NOT_REQUIRED`: the first update still
  shows Android's confirmation (installer of record was the browser/adb), later
  ones install silently after the tap. The session hashes the bytes it writes
  and refuses to commit unless they match the checked digest
  (`ApkChangedException`, treated as a rejection, never the fallback). The
  answer comes back as a broadcast PendingIntent to the **non-exported**
  `InstallStatusReceiver` (`ACTION_INSTALL_STATUS`). It passes a confirmation
  on only if it's the installer's (`isInstallerConfirmation`: CONFIRM_INSTALL
  action, resolves to the system app it names; `<queries>` makes that visible),
  pinned to that component with every `FLAG_GRANT_*`, selector and clip data
  stripped, through `InstallConfirmations` to MainActivity, which shows it when
  started. MainActivity is exported (launcher): never act on extras of intents
  it receives (#5616: any app could make it start an intent of its choice). If
  the session can't be created, it falls back to the old `ACTION_VIEW` installer.
  Test hooks (debug only): `forceUserActionTestOverride` (always ask, so a test
  can never replace the app under test) and `confirmIntentTestSink`.
- Signed updates (#7606): the release has `WorldExplorer-vX.Y.Z.apk.sig`, fetched with the release and kept in the
  prefs. `isValidUpdateSignature` checks it against `app/update-key.pub` (`BuildConfig.UPDATE_PUBLIC_KEY`), over name,
  version and SHA-256: ECDSA P-256, because Android has no Ed25519 before 13. The private key is in Shay's Infisical (KMS)
  and never leaves it; `scripts/sign-update.mjs` signs in the `release` environment with GitHub's identity token (`v*`
  tags only, which only admins can create). Never replace the key without shipping the new public key first, signed with
  the old one: installed apps would need a manual download. This is not the APK's own key (still the public debug one, #7610).
  `node --test scripts/sign-update.test.mjs` tests the script.
- The update relies on the release workflow's asset name
  (`WorldExplorer-vX.Y.Z.apk`), the tag matching `versionName`, a bumped
  `versionCode`, and the same signing key. Break any of these and the app
  refuses the download (or Android refuses the install).
- Pure logic (version compare, asset pick, digest, policy) is JVM-tested.
  `org.json` is a stub in android.jar, so `testImplementation("org.json:json")`
  provides the real one for `ReleaseFeedTest`.
- Test hooks, honoured only when `BuildConfig.DEBUG`: `UpdateFeed.testOverrideUrl`
  (fake feed) and `AppUpdater.installPermissionTestOverride`. `UpdateE2ETest`
  runs `FakeReleaseServer`, a raw socket on 127.0.0.1 (DownloadManager fetches
  from its own process); `src/debug` allows cleartext to localhost only.
- Don't toggle `REQUEST_INSTALL_PACKAGES` with `appops` in a test: revoking it
  (allow → default/deny) kills the app's process, instrumentation included
  ("Test failed with status -1", and the rest of the class never runs).
  Granting it from Settings does not restart the app (checked on API 37).
- DownloadManager's job waits for a *validated* network, even for a loopback
  URL. This PC's emulators get no working DNS by default (the Gradle managed
  device too: OSM tiles fail with UnknownHostException), so the network never
  validates and downloads sit pending: the download test skips itself there.
  Boot a scratch emulator with `-dns-server 8.8.8.8` to run it locally.
  (Nov 16 the managed device's network did validate, and both download tests
  ran: check the report for skips before assuming either way.)
- `ActivityScenario` matches lifecycle events by `activity.intent`: never
  `setIntent()` in `MainActivity` (the old install-status handler did once, and
  `close()` then hung waiting for DESTROYED).
- Manual end-to-end check (card #3355): build a release with
  `versionCode`/`versionName` lowered (e.g. 5 / 0.3.9), install it on a
  scratch emulator, record some fixes, tap the chip: it fetches the real latest
  release and installs it over itself. With `adb root` (google_apis images)
  `sqlite3 /data/data/co.shaypunter.worldexplorer/databases/world-explorer.db`
  shows the points before and after, and `dumpsys package` keeps the same
  `firstInstallTime`.

## Quirks

- Release builds have no log lines (#7631): R8 removes every `Log.v/d/i/w/e`, osmdroid's included (it logs the tiles it
  loads, which is where the phone is). Update problems go through
  `logUpdateProblem` (`Log.println`), which stays. `node scripts/check-apk-logs.mjs <apk>` checks an APK; CI runs it.
- Edge-to-edge (enforced from targetSdk 35): the map draws under the system
  bars and `MainActivity.keepControlsClearOfSystemBars()` adds the bar and
  cutout insets to each chip/FAB's layout margins. A new control anchored to a
  screen edge must be added there, or it ends up under the status or
  navigation bar. Bar colours come from `enableEdgeToEdge()`, not the theme.
- `stats_initial` must stay `formatted="false"` (literal `%` trips lint).
- Tracking auto-starts on launch unless the user stopped it (`pausedByUser`).
  Stop paths: `LocationTrackingService.stop()` (in-app, writes prefs
  synchronously) and `ACTION_STOP_FROM_NOTIFICATION` (the service writes them).
  Don't make the service write prefs on plain `ACTION_STOP`: a quick
  stop-then-start would undo the start.
- Battery (#5672): no session-long wake lock (it used to hold
  `WorldExplorer:LocationTracking` with no timeout, all day). Each fix takes
  `WorldExplorer:RecordFix` with a 10 s timeout while it's written; the
  location foreground service plus the battery-optimisation exemption keep
  fixes coming through Doze. `StationaryDetector` (pure, JVM-tested): 5 min
  within 50 m (plus the fix's accuracy, capped at 200 m) → `STATIONARY_CADENCE`
  (balanced, 3 min); the first fix further away → back to GPS every 30 s. It
  goes by the fixes' own times, so `backgroundTrackingSlowsDownWhileStationary`
  feeds a mock fix "6 minutes later" instead of waiting. The background GPS
  request has no minimum distance, or the detector would never see fixes while
  the phone sits still. A locked-screen drive is the real check for gaps (the
  original Doze bug only showed on a device).
- Boot resume (`BootReceiver`) needs background location ("Allow all the
  time") on Android 10+: Android 14 throws a SecurityException for a location
  foreground service started from the background without it (reproduced on
  API 34, card #2424). Without it the receiver skips and the app resumes
  tracking when opened. Service starts go through `startSafely` and
  `startInForeground` returns false instead of throwing; keep it that way.
  When reproducing reboot behaviour on an emulator, wait ~30 s and `adb shell
  sync` after `pm grant` before `adb reboot`, or the grants are lost.
- Trail smoothing (`data/TrailSmoother`) runs on every app open but only
  touches points after the `smoothedUpToId` watermark in prefs, and never
  across trip boundaries (`startsTrail`). Projection isn't idempotent on curves,
  so never re-smooth old points. It reads only the points after the watermark
  plus the `WINDOW_RADIUS` before it (`getSmoothingWindow`, which gives the
  same result as the whole history: `TrailSmootherTest` checks every watermark).
- The UI's point list (`data/PointsFeed`, #5676) reads the table once per app
  open, then only the rows after the last id it has (`observeMaxId` +
  `getFrom`), and appends them. Smoothing and dropping old times, the only
  in-place updates, run in `MainViewModel` before that first read. Anything new that changes existing
  rows while the app is open won't reach the map unless the feed re-reads.
  The service writes a fix and its gap fill in one transaction
  (`recordAllIfNew`): one table invalidation per fix, not one per point.
- The fog (`ui/FogOverlay`, #5674) draws from a `FogIndex`: every point's
  Web-Mercator position sorted along a Z-order curve, built off the main
  thread in `MainViewModel.fogScene` (`FogIndexBuilder`: new points go into a
  small "recent" index, everything is re-sorted once it passes 256). A frame
  looks up the few quadtree cells around the view with binary searches and
  allocates nothing: round-ended strokes between neighbouring points go out in
  one `drawLines`. Below `DOT_RADIUS_PX` (32 px) it draws one round
  dot per pixel-sized cell in a single `drawPoints`.
  Trails are joined for drawing only (`ui/TrailJoiner`, #6140): consecutive
  points up to 5 min (`startsTrail`) and 500 m apart. Filler points every 100 m close up the dots;
  the strokes skip them. A longer step isn't joined, because it
  means the points between were deduped on an already explored road, and a
  straight line would cut the corner.
  Metres per pixel come from `projection.worldMapSize`, never from the zoom
  level: `isTilesScaledToDpi` makes tiles 256 dp, so the textbook 256 px formula drew
  every circle 2-3 times too small, a string of beads (until #6140). Screen positions copy
  osmdroid's own rounding (`floor(x * worldMapSize)` + the projection's offset),
  so the fog matches what `Projection.toPixels` gave; no map rotation.
  `FogOverlayTest` compares it with `LegacyFogOverlay` (the pre-#5674 code with
  the scale corrected, in androidTest) pixel by pixel at zoom 16 / 12 / 5, times both and counts
  allocations with `Debug.getThreadAllocCount` (still works on ART). Its PNGs
  come back in `app/build/outputs/managed_device_android_test_additional_output/`
  (written to the `additionalTestOutputDir` instrumentation argument), and in
  CI's `e2e-reports` artifact.
  Don't pass a fine cell level to `FogIndex.forEachIn` for a big box: it walks
  every cell in it (a JVM test at level 21 ran for half an hour).
- `ExploredRepositoryTest` counts statements with a Room `QueryCallback`.
  Room's own insert transactions nest inside an outer one, and the
  invalidation tracker's refresh (`room_table_modification_log`) runs a
  transaction of its own: count outermost transactions that touch
  `explored_points`. Seed big tables with `insertAll`: 10,000 separate
  suspend inserts took over a minute on the managed device.
- First-launch prompts run one at a time (location → notifications →
  background location → battery) through `MainActivity.nextPrompt` /
  `continuePrompts()`. Android drops a permission request launched while
  another is showing, so never launch two together.
- Workflow rules (#7602), checked by `node --test scripts/workflows.test.mjs`: every action
  pinned to a full commit with its version behind it (Dependabot updates both), checkout never
  keeps its token, a release tag must sit on a commit of `main`, and only `publish` can write;
  it runs no Gradle and adds the build proof (`gh attestation verify`).
- The Gradle download is checked against `distributionSha256Sum` in `gradle-wrapper.properties` (#8330). A new Gradle
  version needs the new hash from `https://services.gradle.org/distributions/gradle-<version>-bin.zip.sha256`; with the old
  one every build stops at "Verification of Gradle distribution failed". A Dependabot wrapper update must change both lines.
- Every library and plugin download is checked against `gradle/verification-metadata.xml`, and `app/gradle.lockfile` fixes the
  versions (#7636). After any version change, a Dependabot pull request too: check the age of the new versions, run
  `node scripts/update-checksums.mjs` (about as long as a full build), read the diff of both files and commit them. Until then the build stops at
  "Dependency verification failed". It also stops when a known version has other contents: find out why, don't accept it.
- Backups (`data_extraction_rules`, `backup_rules`) hold only the location DB,
  with its `-wal`/`-shm` files: Room uses WAL, so the newest points can sit in
  the `-wal` file (#5617). Prefs and update APKs aren't backed up.
  The cloud copy must be end-to-end encrypted, a device transfer always works (#7615):
  `data_extraction_rules` on Android 12+, `xml-v28/backup_rules` on 9 to 11, and nothing
  at all on 7 and 8, which can't ask for encryption. `BackupRulesTest` checks all three.
- Room schemas are exported to `app/schemas` (committed). Any entity change
  bumps the `AppDatabase` version, commits the new `schemas/<n>.json`, adds a
  migration to `data/Migrations.kt` and a case in `MigrationTest`, or the app
  crashes on upgrade. Never `fallbackToDestructiveMigration` (wipes the
  explored area). Room rewrites an existing `schemas/<n>.json` when the
  entity changes without a version bump, so a diff to an old schema file
  means a missing bump.
- Anything that adds or compares longitudes must handle ±180°: `GapFiller`
  goes the short way round (`shortestLonDelta`), and the dedup query uses
  `nearbyBoxes`, which returns two boxes across the antimeridian and a full
  longitude band when the circle reaches a pole.
- Minor-versioned platforms (Android 17 is `android-37.0`, 16 QPR is `36.1`): the
  managed device's `apiLevel = 37` resolves to the `android-37.0` google_apis
  image by itself, but `reactivecircus/android-emulator-runner` interpolates
  `api-level` as-is into `platforms;android-X` / `system-images;android-X;…`,
  so CI has to say `api-level: '37.0'`, quoted: a bare `37.0` is YAML's number 37,
  and `platforms;android-37` doesn't exist (the first CI run failed on that). The CI E2E job is
  named without the API level because it's a required check (#2711).
- On a cold or overloaded emulator Play services hangs and sometimes all of Android
  restarts, taking the tests with it (#8901: "ANR in com.google.android.gms.persistent",
  "DeadSystemException", "Test failed with status -1"). So CI runs `scripts/phone-tests.sh`:
  it waits until the emulator is calm and repeats the run only when Android itself
  crashed (a warning on the run says so); a failed test is never repeated. In tests, send
  fixes with `startMockLocations()` / `pushFix()`, which survive a restart of Play services.
- Times (#7621): on each app open, points older than 30 days keep only their day (midnight UTC), for good. So nothing may
  work out trails from `timestamp`: each point has `startsTrail`, set when it's recorded (and by the 1 → 2 migration, from
  the times that were still exact). Nothing is ever deleted by itself (Shay, Dec 28). "Delete my explored map" in the
  settings dialog deletes every point and the last fix; settings, tracking and the map images on the phone stay. Ids aren't
  used twice, which is how `PointsFeed`, `FogIndexBuilder` and `ExploredArea` notice that the map was deleted.
- "% explored" is the area of the *union* of the circles (`data/ExploredArea`):
  each circle is rasterised onto ~50 m equal-area cells, kept as bits in blocks of
  32 x 32 (`CellSet`, #8892: one entry per cell ran out of memory on a very large map),
  and new points are added incrementally. Don't go back to
  summing π·r² per point (points sit 20–150 m apart, so that overcounted
  several-fold). The display has only 5 decimals, so E2E checks need a big
  seeded area to see a difference.
