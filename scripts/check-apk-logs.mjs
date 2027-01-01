// Fails when a release APK can still call android.util.Log.v/d/i/w/e: the map library logs the tiles
// it loads, which is the area on screen (#7631). Usage: node scripts/check-apk-logs.mjs <apk>
import { readFileSync } from "node:fs";
import { inflateRawSync } from "node:zlib";

/** The classes*.dex files in an APK, read through the zip's central directory. */
function dexFiles(zip) {
  const end = zip.lastIndexOf(Buffer.from([0x50, 0x4b, 5, 6]));
  if (end < 0) throw new Error("not a zip file");
  const files = [];
  let at = zip.readUInt32LE(end + 16);
  for (let left = zip.readUInt16LE(end + 10); left > 0; left--) {
    const nameLength = zip.readUInt16LE(at + 28);
    const name = zip.toString("utf8", at + 46, at + 46 + nameLength);
    if (/^classes\d*\.dex$/.test(name)) {
      const local = zip.readUInt32LE(at + 42);
      const start = local + 30 + zip.readUInt16LE(local + 26) + zip.readUInt16LE(local + 28);
      const data = zip.subarray(start, start + zip.readUInt32LE(at + 20));
      files.push(zip.readUInt16LE(at + 10) === 0 ? data : inflateRawSync(data));
    }
    at += 46 + nameLength + zip.readUInt16LE(at + 30) + zip.readUInt16LE(at + 32);
  }
  return files;
}

/** The names of the android.util.Log methods a dex file refers to. */
function logMethods(dex) {
  const string = (index) => {
    let at = dex.readUInt32LE(dex.readUInt32LE(0x3c) + index * 4);
    while (dex[at++] & 0x80); // the length, which the closing zero makes unnecessary
    return dex.toString("latin1", at, dex.indexOf(0, at));
  };
  const typeIds = dex.readUInt32LE(0x44);
  const methodIds = dex.readUInt32LE(0x5c);
  const names = [];
  for (let i = 0; i < dex.readUInt32LE(0x58); i++) {
    const at = methodIds + i * 8;
    const type = string(dex.readUInt32LE(typeIds + dex.readUInt16LE(at) * 4));
    if (type === "Landroid/util/Log;") names.push(string(dex.readUInt32LE(at + 4)));
  }
  return names;
}

const dexes = dexFiles(readFileSync(process.argv[2]));
const names = new Set(dexes.flatMap(logMethods));
// Our own update problems. Finding it also shows that the check still reads the file correctly.
if (!names.has("println")) throw new Error("No Log.println in the APK: is this the right file?");
const left = ["v", "d", "i", "w", "e"].filter((name) => names.has(name));
if (left.length > 0) {
  console.error(`The APK still calls Log.${left.join(", Log.")}: see -assumenosideeffects in proguard-rules.pro`);
  process.exit(1);
}
console.log(`No log lines left in ${dexes.length} dex file(s), other than our own.`);
