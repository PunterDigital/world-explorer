// Writes gradle/verification-metadata.xml and app/gradle.lockfile again after a version change (#7636):
//   node scripts/update-checksums.mjs
// Needs JAVA_HOME, as every Gradle command does. Stops when a file we already knew has other contents now.
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { fileURLToPath, pathToFileURL } from 'node:url';

const ROOT = fileURLToPath(new URL('..', import.meta.url));
const METADATA = fileURLToPath(new URL('../gradle/verification-metadata.xml', import.meta.url));

// Android Studio also asks for sources and docs, which never end up in a build.
const EMPTY = `<?xml version="1.0" encoding="UTF-8"?>
<verification-metadata xmlns="https://schema.gradle.org/dependency-verification" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="https://schema.gradle.org/dependency-verification https://schema.gradle.org/dependency-verification/dependency-verification-1.3.xsd">
   <configuration>
      <verify-metadata>true</verify-metadata>
      <verify-signatures>false</verify-signatures>
      <trusted-artifacts>
         <trust file=".*-(sources|javadoc)[.]jar" regex="true"/>
      </trusted-artifacts>
   </configuration>
   <components/>
</verification-metadata>
`;

/** Every file in the metadata with its hash: `group:name:version/file` to SHA-256. */
export function checksums(xml) {
  const found = new Map();
  for (const [, group, name, version, body] of xml.matchAll(
    /<component group="([^"]+)" name="([^"]+)" version="([^"]+)">([\s\S]*?)<\/component>/g,
  )) {
    for (const [, file, hashes] of body.matchAll(/<artifact name="([^"]+)">([\s\S]*?)<\/artifact>/g)) {
      found.set(`${group}:${name}:${version}/${file}`, hashes.match(/<sha256 value="([0-9a-f]{64})"/)?.[1]);
    }
  }
  return found;
}

/** Files that are in both, with another hash. */
export function changedFiles(before, after) {
  const now = checksums(after);
  return [...checksums(before)].filter(([file, hash]) => now.has(file) && now.get(file) !== hash).map(([file]) => file);
}

/** Gradle only downloads the aapt2 for the system it runs on; CI and the release run on Linux. */
export async function addOtherSystems(xml, download) {
  const component = xml.match(
    /<component group="com\.android\.tools\.build" name="aapt2" version="([^"]+)">\r?\n([\s\S]*?)( *)<\/component>/,
  );
  if (!component) throw new Error('No aapt2 in the metadata');
  const [whole, version, body] = component;
  let added = '';
  for (const system of ['linux', 'osx', 'windows']) {
    const file = `aapt2-${version}-${system}.jar`;
    if (body.includes(`"${file}"`)) continue;
    const hash = createHash('sha256')
      .update(await download(`https://dl.google.com/dl/android/maven2/com/android/tools/build/aapt2/${version}/${file}`))
      .digest('hex');
    added +=
      `         <artifact name="${file}">\n` +
      `            <sha256 value="${hash}" origin="scripts/update-checksums.mjs"/>\n         </artifact>\n`;
  }
  return xml.replace(whole, () => whole.replace(body, () => added + body));
}

async function download(url) {
  const response = await fetch(url);
  if (!response.ok) throw new Error(`${url}: ${response.status}`);
  return Buffer.from(await response.arrayBuffer());
}

async function main() {
  let before = EMPTY;
  try {
    before = readFileSync(METADATA, 'utf8');
  } catch (e) {
    if (e.code !== 'ENOENT') throw e;
  }
  try {
    writeFileSync(METADATA, EMPTY);
    const tasks = 'lintDebug testDebugUnitTest assembleDebug assembleRelease assembleDebugAndroidTest';
    const gradle = process.platform === 'win32' ? '.\\gradlew.bat' : './gradlew';
    const { status } = spawnSync(
      `${gradle} --write-verification-metadata sha256 --write-locks --refresh-dependencies ${tasks}`,
      { cwd: ROOT, shell: true, stdio: 'inherit' },
    );
    if (status !== 0) throw new Error(`Gradle stopped with ${status}`);
    const after = (await addOtherSystems(readFileSync(METADATA, 'utf8'), download)).replaceAll('\r\n', '\n');
    const changed = changedFiles(before, after);
    if (changed.length) throw new Error(`Same version, other contents. Find out why first:\n${changed.join('\n')}`);
    writeFileSync(METADATA, after);
    console.log(`${checksums(after).size} files have a checksum`);
  } catch (e) {
    writeFileSync(METADATA, before);
    throw e;
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main();
