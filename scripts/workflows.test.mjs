// Rules for the workflows in .github/workflows. Run with: node --test scripts/workflows.test.mjs
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { test } from 'node:test';

const dir = new URL('../.github/workflows/', import.meta.url);
const workflows = readdirSync(dir)
  .filter((name) => /\.ya?ml$/.test(name))
  .map((name) => ({ name, text: readFileSync(new URL(name, dir), 'utf8').replaceAll('\r\n', '\n') }));
const release = workflows.find((w) => w.name === 'release.yml').text;
const [build, publish] = release.split(/^ {2}publish:\n/m);

const steps = (text) => text.split(/^ {6}- /m).slice(1);

test('every action is pinned to a full commit, with its version in a comment', () => {
  let count = 0;
  for (const { name, text } of workflows) {
    for (const line of text.split('\n').filter((l) => /^\s*(- )?["']?uses["']?\s*:/.test(l))) {
      assert.match(line, /uses: [\w./-]+@[0-9a-f]{40} # v\d/, `${name}: ${line.trim()}`);
      count++;
    }
  }
  assert.ok(count > 0);
});

test('no checkout leaves its token behind', () => {
  for (const { name, text } of workflows) {
    const checkouts = steps(text).filter((step) => step.includes('uses: actions/checkout@'));
    assert.ok(checkouts.length > 0, name);
    for (const step of checkouts) assert.match(step, /^ {10}persist-credentials: false$/m, name);
  }
});

test('only the publish job can write, and it runs no Gradle', () => {
  assert.match(release, /^permissions:\n {2}contents: read\n\n/m);
  assert.doesNotMatch(build, /: write|write-all/);
  assert.match(publish, /^ {4}environment: release$/m);
  assert.doesNotMatch(publish, /gradle/i);
});

test('a release starts by checking that the tagged commit is on main', () => {
  const [checkout, check] = steps(build);
  assert.match(checkout, /^ {10}fetch-depth: 0$/m);
  assert.match(check, /git merge-base --is-ancestor HEAD origin\/main/);
});

test('the APK gets a build proof before it is published', () => {
  const names = steps(publish);
  const proof = names.findIndex((step) => step.includes('uses: actions/attest@') && step.includes('out/*.apk'));
  assert.ok(proof >= 0);
  assert.ok(proof < names.findIndex((step) => step.includes('gh release create')));
});

test('the Gradle download is an exact version, checked by its hash', () => {
  const wrapper = readFileSync(new URL('../gradle/wrapper/gradle-wrapper.properties', import.meta.url), 'utf8');
  assert.match(wrapper, /^distributionUrl=https.+gradle-\d+\.\d+(\.\d+)?-bin\.zip\r?$/m);
  assert.match(wrapper, /^distributionSha256Sum=[0-9a-f]{64}\r?$/m);
});
