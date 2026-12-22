#!/usr/bin/env node
/**
 * EXP-08C: zero-dependency CI artifact manifest generator.
 *
 * Usage:
 *   node scripts/ci-artifact-manifest.mjs \
 *     --module <backend|etl-worker|frontend> \
 *     --output <path> \
 *     --artifact <file-or-dir> [<file-or-dir> ...] \
 *     [--surefire <dir>] \
 *     [--vitest <json-file>]
 *
 *   node scripts/ci-artifact-manifest.mjs --self-test
 *
 * Output: stable JSON `{schema,module,gitSha,generatedAt,files,tests}`.
 * - files: every regular file under each --artifact path, recursive for
 *   directories, sorted by normalized `/`-separated relative path, with
 *   SHA-256 and byte size.
 * - tests.surefire: sums `tests/failures/errors/skipped` from the surefire
 *   XML reports. Every `.txt` report must match its XML sibling on all four
 *   counts. Each suite must match its TEST-<name>.xml and occur only once.
 *   No text-only fallback; only XML contributes to totals. Per-method skip
 *   policy is enforced separately by scripts/ci-tests.py in CI.
 * - Match regular reports against the repository's *Test.java and *.spec.js
 *   files. Run at the repository root. A local dirty checkout has gitSha=null.
 *
 * A missing --artifact path or a missing --surefire directory exits 1 and
 * writes no manifest; nothing is synthesized.
 */
import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const MANIFEST_SCHEMA = 1;
const MODULES = new Set(['backend', 'etl-worker', 'frontend']);
const USAGE = `用法：
  node scripts/ci-artifact-manifest.mjs --module <backend|etl-worker|frontend> --output <path> --artifact <file...> [--surefire <dir>] [--vitest <file>]
  node scripts/ci-artifact-manifest.mjs --self-test`;

class ManifestError extends Error {}

function fail(message) {
  throw new ManifestError(message);
}

function toPosix(value) {
  return value.split(path.sep).join('/');
}

function parseArgs(argv) {
  const options = {
    module: null,
    output: null,
    artifacts: [],
    surefire: null,
    vitest: null,
    selfTest: false,
    help: false
  };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === '--self-test') {
      options.selfTest = true;
    } else if (arg === '--help' || arg === '-h') {
      options.help = true;
    } else if (arg === '--module' || arg === '--output' || arg === '--surefire' || arg === '--vitest') {
      const value = argv[index + 1];
      if (value === undefined || value.startsWith('--')) {
        fail(`参数 ${arg} 缺少值。`);
      }
      index += 1;
      const key = arg.slice(2);
      if (options[key] !== null) {
        fail(`参数 ${arg} 重复。`);
      }
      options[key] = value;
    } else if (arg === '--artifact') {
      let consumed = 0;
      while (index + 1 < argv.length && !argv[index + 1].startsWith('--')) {
        options.artifacts.push(argv[index + 1]);
        index += 1;
        consumed += 1;
      }
      if (consumed === 0) {
        fail('参数 --artifact 缺少值。');
      }
    } else {
      fail(`未知参数：${arg}`);
    }
  }
  return options;
}

function sha256OfFile(filePath) {
  return new Promise((resolve, reject) => {
    const hash = createHash('sha256');
    let bytes = 0;
    const stream = fs.createReadStream(filePath);
    stream.on('data', (chunk) => {
      hash.update(chunk);
      bytes += chunk.length;
    });
    stream.on('error', (error) => {
      if (error.code === 'ENOENT') {
        reject(new ManifestError(`制品文件在读取时消失：${filePath}`));
      } else {
        reject(error);
      }
    });
    stream.on('end', () => {
      resolve({ sha256: hash.digest('hex'), bytes });
    });
  });
}

function relativePath(root, filePath) {
  const relative = path.relative(root, filePath);
  if (relative === '') {
    return path.basename(filePath);
  }
  if (relative.startsWith('..')) {
    // 不在调用目录内（例如自检临时目录）：退化为相对文件系统根的路径，
    // 仍然保持 `/` 分隔的稳定形式。
    const absolute = path.resolve(filePath);
    const fromRoot = path.relative(path.parse(absolute).root, absolute);
    return toPosix(fromRoot);
  }
  return toPosix(relative);
}

function collectFiles(artifactPath, root, collected) {
  let stat;
  try {
    stat = fs.statSync(artifactPath);
  } catch (error) {
    if (error.code === 'ENOENT') {
      fail(`制品路径不存在：${artifactPath}`);
    }
    throw error;
  }
  if (stat.isFile()) {
    collected.push(artifactPath);
    return;
  }
  if (!stat.isDirectory()) {
    fail(`制品路径既不是文件也不是目录：${artifactPath}`);
  }
  const entries = fs.readdirSync(artifactPath, { withFileTypes: true });
  entries.sort((left, right) => (left.name < right.name ? -1 : left.name > right.name ? 1 : 0));
  for (const entry of entries) {
    const entryPath = path.join(artifactPath, entry.name);
    if (entry.isSymbolicLink()) {
      // 链接可指向目录树之外或形成环；不跟随、不计入清单。
      continue;
    }
    if (entry.isDirectory()) {
      collectFiles(entryPath, root, collected);
    } else if (entry.isFile()) {
      collected.push(entryPath);
    }
  }
}

async function buildFiles(artifacts, root) {
  const collected = [];
  for (const artifact of artifacts) {
    collectFiles(path.resolve(root, artifact), root, collected);
  }
  const seen = new Map();
  for (const filePath of collected) {
    const key = relativePath(root, filePath);
    if (seen.has(key)) {
      fail(`同一相对路径被多个制品重复引用：${key}`);
    }
    seen.set(key, filePath);
  }
  if (!seen.size) fail('没有可写入清单的制品文件。');
  const files = [];
  for (const [key, filePath] of [...seen.entries()].sort(([left], [right]) => (left < right ? -1 : left > right ? 1 : 0))) {
    const { sha256, bytes } = await sha256OfFile(filePath);
    files.push({ path: key, sha256, bytes });
  }
  return files;
}

function parseAttributes(tagText) {
  const attributes = Object.create(null);
  const pattern = /\s([\w:.-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g;
  for (const [, key, quoted, singleQuoted] of tagText.matchAll(pattern)) {
    if (key in attributes) fail(`surefire XML 属性重复：${key}`);
    attributes[key] = quoted ?? singleQuoted;
  }
  return attributes;
}

function toCount(attributes, name, filePath) {
  const raw = attributes[name];
  if (raw === undefined) {
    fail(`surefire 报告 ${filePath} 缺少 ${name}。`);
  }
  if (!/^\d+$/.test(raw)) {
    fail(`surefire 报告 ${filePath} 的 ${name} 不是整数：${raw}`);
  }
  return Number(raw);
}

function parseSurefireFile(filePath, seenSuites) {
  const text = fs.readFileSync(filePath, 'utf8');
  const extension = path.extname(filePath).toLowerCase();
  if (extension === '.xml') {
    // Do not mistake test output in CDATA/comments for Surefire elements.
    const xml = text.replace(/<!\[CDATA\[[\s\S]*?\]\]>|<!--[\s\S]*?-->/g, '');
    const match = /^\s*(?:<\?xml\s[^?]*\?>\s*)?(<testsuite(?=\s)(?:"[^"]*"|'[^']*'|[^"'<>])*>)/.exec(xml);
    if (!match) fail(`surefire XML 报告缺少 <testsuite>：${filePath}`);
    const attributes = parseAttributes(match[1]);
    const suite = attributes.name;
    if (!suite || path.basename(filePath) !== `TEST-${suite}.xml`) {
      fail(`surefire XML 文件名与套件名不符：${filePath}`);
    }
    if (seenSuites.has(suite)) fail(`surefire 跨文件重复的套件：${suite}`);
    seenSuites.add(suite);
    const tests = toCount(attributes, 'tests', filePath);
    let cases = 0;
    for (const [tag] of xml.matchAll(/<testcase(?=\s)(?:"[^"]*"|'[^']*'|[^"'<>])*>/g)) {
      const owner = parseAttributes(tag).classname;
      if (owner !== suite && !owner?.startsWith(`${suite}$`)) fail(`surefire 用例不属于当前套件：${filePath}`);
      cases += 1;
    }
    if (cases !== tests) fail(`surefire XML 用例数不一致：${filePath}`);
    if (!cases) fail(`surefire XML 存在空套件：${filePath}`);
    return {
      tests,
      failures: toCount(attributes, 'failures', filePath),
      errors: toCount(attributes, 'errors', filePath),
      skipped: toCount(attributes, 'skipped', filePath)
    };
  }
  const pattern = /^Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)(?=,|\s*$)/gm;
  const [match, duplicate] = text.matchAll(pattern);
  if (!match || duplicate) {
    fail(`surefire 文本报告需要且只允许一条汇总：${filePath}`);
  }
  return {
    tests: Number(match[1]),
    failures: Number(match[2]),
    errors: Number(match[3]),
    skipped: Number(match[4])
  };
}

function listReportFiles(directory) {
  const reports = [];
  const entries = fs.readdirSync(directory, { withFileTypes: true });
  entries.sort((left, right) => (left.name < right.name ? -1 : left.name > right.name ? 1 : 0));
  for (const entry of entries) {
    const entryPath = path.join(directory, entry.name);
    if (entry.isDirectory()) {
      reports.push(...listReportFiles(entryPath));
    } else if (entry.isFile()) {
      const extension = path.extname(entry.name).toLowerCase();
      if (extension === '.xml' || extension === '.txt') {
        reports.push(entryPath);
      }
    }
  }
  return reports;
}

// A Windows checkout may be entered via D: or d:. Keep the rest of the path case-sensitive.
function specIdentity(file) {
  const normalized = path.normalize(file);
  return process.platform === 'win32' ? normalized.replace(/^[a-z]:/, drive => drive.toUpperCase()) : normalized;
}

// Compare identities, not a hard-coded minimum count. Vitest counts describe blocks too.
function verifyCoverage(root, module, seen) {
  const frontend = module === 'frontend';
  const base = path.resolve(root, `sql-manager-${module}`, frontend ? 'src' : 'src/test/java');
  const suffix = frontend ? '.spec.js' : 'Test.java';
  const expected = new Set();
  if (!fs.existsSync(base)) fail(`${module} 覆盖检查缺少测试源码目录。`);
  for (const entry of fs.readdirSync(base, { recursive: true, withFileTypes: true })) {
    if (!entry.isFile() || !entry.name.endsWith(suffix)) continue;
    const file = path.join(entry.parentPath, entry.name);
    expected.add(frontend ? specIdentity(file) : path.relative(base, file).slice(0, -5).split(path.sep).join('.'));
  }
  const missing = [...expected].filter(key => !seen.has(key));
  const extra = [...seen].filter(key => !expected.has(key));
  if (!expected.size || missing.length || extra.length) {
    fail(`${module} 测试覆盖不符：期望 ${expected.size}，缺少 ${missing.slice(0, 5)}，多出 ${extra.slice(0, 5)}。`);
  }
}

function parseSurefire(directory, root, module) {
  let stat;
  try {
    stat = fs.statSync(directory);
  } catch (error) {
    if (error.code === 'ENOENT') {
      fail(`surefire 报告目录不存在：${directory}`);
    }
    throw error;
  }
  if (!stat.isDirectory()) {
    fail(`surefire 报告路径不是目录：${directory}`);
  }
  const reports = listReportFiles(directory);
  if (reports.length === 0) {
    fail(`surefire 报告目录中没有 *.txt/*.xml 报告：${directory}`);
  }
  const byBase = new Map();
  for (const report of reports) {
    // Maven writes TEST-com.example.Foo.xml alongside com.example.Foo.txt.
    const base = path.join(path.dirname(report), path.basename(report, path.extname(report)).replace(/^TEST-/, ''));
    const pair = byBase.get(base) ?? {};
    const kind = path.extname(report).toLowerCase().slice(1);
    if (pair[kind]) fail(`surefire 同一套件存在重复报告：${report}`);
    pair[kind] = report;
    byBase.set(base, pair);
  }
  const totals = { tests: 0, failures: 0, errors: 0, skipped: 0, files: 0 };
  const seenSuites = new Set();
  for (const fileName of [...byBase.keys()].sort()) {
    const { xml, txt } = byBase.get(fileName);
    if (!xml) fail(`surefire 文本报告缺少同名 XML：${txt}`);
    const parsed = parseSurefireFile(xml, seenSuites);
    if (txt) {
      const summary = parseSurefireFile(txt);
      if (Object.keys(parsed).some(key => parsed[key] !== summary[key])) {
        fail(`surefire 文本与 XML 计数不一致：${txt}`);
      }
    }
    totals.tests += parsed.tests;
    totals.failures += parsed.failures;
    totals.errors += parsed.errors;
    totals.skipped += parsed.skipped;
    totals.files += 1;
  }
  if (totals.tests <= totals.skipped || totals.failures || totals.errors) {
    fail('surefire 无实际执行或存在失败。');
  }
  if (root) verifyCoverage(root, module, seenSuites);
  return totals;
}

function readVitest(filePath, root) {
  if (!fs.existsSync(filePath)) {
    fail(`vitest JSON 报告不存在：${filePath}`);
  }
  let report;
  try {
    report = JSON.parse(fs.readFileSync(filePath, 'utf8'));
  } catch (error) {
    fail(`vitest JSON 报告无法解析：${filePath}（${error.message}）`);
  }
  if (!report || report.success !== true || !Array.isArray(report.testResults)) {
    fail('vitest 报告缺少成功标志或逐文件结果。');
  }
  const fields = ['numTotalTests', 'numPassedTests', 'numFailedTests'];
  const result = {};
  for (const field of fields) {
    if (typeof report[field] !== 'number' || !Number.isInteger(report[field]) || report[field] < 0) {
      fail(`vitest 报告 ${filePath} 缺少合法的 ${field}。`);
    }
    result[field] = report[field];
  }
  // Vitest counts nested describe blocks as suites, so files only set the lower bound.
  if (!Number.isSafeInteger(report.numTotalTestSuites) || report.numTotalTestSuites < report.testResults.length
      || report.numPassedTestSuites !== report.numTotalTestSuites || report.numFailedTestSuites !== 0
      || report.numPendingTestSuites !== 0) {
    fail('vitest 套件汇总缺失、计数矛盾或存在未通过的套件。');
  }
  let passed = 0;
  const files = new Set();
  for (const suite of report.testResults) {
    if (suite?.status !== 'passed' || !Array.isArray(suite.assertionResults) || !suite.assertionResults.length
        || suite.assertionResults.some(test => test?.status !== 'passed')) {
      fail('vitest 含未通过、跳过或缺失的用例结果。');
    }
    if (typeof suite.name !== 'string' || !path.isAbsolute(suite.name)) fail('vitest 覆盖检查缺少文件绝对路径。');
    const file = specIdentity(suite.name);
    if (files.has(file)) fail(`vitest 覆盖重复：${file}`);
    files.add(file);
    passed += suite.assertionResults.length;
  }
  if (!passed || result.numTotalTests !== passed || result.numPassedTests !== passed || result.numFailedTests !== 0
      || report.numPendingTests !== 0 || (report.numTodoTests ?? 0) !== 0) {
    fail('vitest 无执行、含未通过用例或汇总与逐项结果不一致。');
  }
  verifyCoverage(root, 'frontend', files);
  return result;
}

function readGitSha() {
  const git = args => execFileSync('git', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim();
  let sha = null;
  try {
    const head = git(['rev-parse', '--verify', 'HEAD']);
    if (/^[a-f0-9]{40}$/.test(head) && !git(['status', '--porcelain=v1', '--untracked-files=all'])) sha = head;
  } catch {
    // An environment variable alone is not evidence of the checked-out inputs.
  }
  if (process.env.GITHUB_ACTIONS === 'true' && (!sha || sha !== process.env.GITHUB_SHA)) {
    fail('Actions 工作区不干净或提交与 GITHUB_SHA 不符。');
  }
  return sha;
}

async function buildManifest({ module, artifacts, surefire, vitest, root, gitSha, generatedAt }) {
  if (!MODULES.has(module)) {
    fail(`--module 必须是 backend、etl-worker 或 frontend，实际为：${module}`);
  }
  if (!Array.isArray(artifacts) || artifacts.length === 0) {
    fail('至少需要一个 --artifact。');
  }
  const files = await buildFiles(artifacts, root);
  if (module === 'frontend' ? !vitest : !surefire) {
    fail(`${module} 缺少 ${module === 'frontend' ? '--vitest' : '--surefire'} 报告参数。`);
  }
  const tests = {
    surefire: surefire ? parseSurefire(path.resolve(root, surefire), root, module) : null,
    vitest: vitest ? readVitest(path.resolve(root, vitest), root) : null
  };
  return {
    schema: MANIFEST_SCHEMA,
    module,
    gitSha: gitSha || null,
    generatedAt: generatedAt || new Date().toISOString(),
    files,
    tests
  };
}

function writeManifest(outputPath, manifest) {
  const absolute = path.resolve(outputPath);
  fs.mkdirSync(path.dirname(absolute), { recursive: true });
  fs.writeFileSync(absolute, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  return absolute;
}

async function runCli(options) {
  if (options.help) {
    console.log(USAGE);
    return 0;
  }
  if (options.module === null) {
    fail('缺少 --module。');
  }
  if (options.output === null) {
    fail('缺少 --output。');
  }
  const manifest = await buildManifest({
    module: options.module,
    artifacts: options.artifacts,
    surefire: options.surefire,
    vitest: options.vitest,
    root: process.cwd(),
    gitSha: readGitSha()
  });
  const outputPath = writeManifest(options.output, manifest);
  console.log(`MANIFEST_WRITTEN ${outputPath}`);
  console.log(`files=${manifest.files.length} surefire=${manifest.tests.surefire ? manifest.tests.surefire.tests : 'null'} vitest=${manifest.tests.vitest ? manifest.tests.vitest.numTotalTests : 'null'}`);
  return 0;
}

function assert(condition, message) {
  if (!condition) {
    fail(`自检失败：${message}`);
  }
}

const ABC_SHA256 = 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad';

function runSelfTest() {
  const sandbox = fs.mkdtempSync(path.join(os.tmpdir(), 'ci-artifact-manifest-'));
  const results = [];
  const check = async (name, fn) => {
    await fn();
    results.push(name);
  };
  return (async () => {
    try {
      console.log(`SELF_TEST_SANDBOX ${sandbox}`);
      const fixtures = path.join(sandbox, 'fixtures');
      fs.mkdirSync(path.join(fixtures, 'nested'), { recursive: true });
      fs.writeFileSync(path.join(fixtures, 'abc.txt'), 'abc', 'utf8');
      fs.writeFileSync(path.join(fixtures, 'nested', 'beta.bin'), Buffer.from([0, 1, 2, 3]));
      fs.writeFileSync(path.join(fixtures, 'z-last.txt'), 'last\n', 'utf8');
      fs.writeFileSync(path.join(fixtures, 'a first.txt'), 'first\n', 'utf8');

      const surefire = path.join(sandbox, 'surefire');
      fs.mkdirSync(surefire);
      fs.writeFileSync(
        path.join(surefire, 'TEST-AlphaTest.xml'),
        '<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="AlphaTest" tests="3" skipped="1" failures="0" errors="0" time="0.1">\n'
          + '<testcase classname="AlphaTest" name="ok"/><testcase classname="AlphaTest" name="ignore"><skipped/></testcase>'
          + '<testcase classname="AlphaTest$Nested" name="example()[1]"/></testsuite>\n',
        'utf8'
      );
      fs.writeFileSync(path.join(surefire, 'AlphaTest.txt'), 'Tests run: 3, Failures: 0, Errors: 0, Skipped: 1, Time elapsed: 1 s\r\n');
      fs.writeFileSync(path.join(surefire, 'TEST-BetaTest.xml'), '<testsuite name="BetaTest" tests="2" failures="0" errors="0" skipped="0">'
        + '<testcase classname="BetaTest" name="value[1]"/><testcase classname="BetaTest" name="value[2]"/></testsuite>');

      const backend = path.join(sandbox, 'sql-manager-backend', 'src', 'test', 'java');
      fs.mkdirSync(backend, { recursive: true });
      for (const name of ['AlphaTest', 'BetaTest', 'OtherIT']) {
        fs.writeFileSync(path.join(backend, `${name}.java`), '');
      }
      const javaFiles = path.join(sandbox, 'java-reports');
      fs.mkdirSync(javaFiles);
      const writeSuite = name => fs.writeFileSync(path.join(javaFiles, `TEST-${name}.xml`),
        `<testsuite name="${name}" tests="1" failures="0" errors="0" skipped="0">`
        + `<testcase classname="${name}" name="ok"/></testsuite>`);
      const javaManifest = () => buildManifest({ module: 'backend', artifacts: [fixtures], surefire: javaFiles, root: sandbox });
      const rejectCoverage = async (name, fn, expected = '覆盖不符') => check(name, async () => {
        let rejected;
        try { await fn(); } catch (error) { rejected = error; }
        assert(rejected instanceof ManifestError && rejected.message.includes(expected), `未识别${name}`);
      });
      writeSuite('AlphaTest');
      await rejectCoverage('缺少整个 Java 套件', javaManifest);
      writeSuite('BetaTest');
      await check('完整 Java 文件集', async () => {
        assert((await javaManifest()).tests.surefire.files === 2, '不应要求专项 IT');
      });
      writeSuite('OtherIT');
      await rejectCoverage('混入额外 Java 套件', javaManifest);

      // A passing subset must not hide B's missing XML or inconsistent summary.
      const mixed = path.join(sandbox, 'mixed');
      fs.mkdirSync(mixed);
      fs.writeFileSync(path.join(mixed, 'TEST-A.xml'), '<testsuite name="A" tests="1" failures="0" errors="0" skipped="0">'
        + '<testcase classname="A" name="ok"/></testsuite>');
      const other = path.join(mixed, 'B.txt');
      const summary = 'Tests run: 1, Failures: 0, Errors: 0, Skipped: 1, Time elapsed: 0.1 s\n';
      const rejectMixed = (name, expected) => check(`surefire 拒绝${name}`, () => {
        let rejected;
        try { parseSurefire(mixed); } catch (error) { rejected = error; }
        assert(rejected instanceof ManifestError && rejected.message.includes(expected), `未正确拒绝${name}`);
      });
      fs.writeFileSync(other, summary);
      await rejectMixed('孤立文本套件', '缺少同名 XML');
      fs.writeFileSync(path.join(mixed, 'TEST-B.xml'), '<testsuite name="B" tests="1" failures="0" errors="0" skipped="0">'
        + '<testcase classname="B" name="ok"/></testsuite>');
      await rejectMixed('文本计数不符', '计数不一致');
      fs.writeFileSync(other, summary + summary);
      await rejectMixed('重复汇总', '只允许一条汇总');
      fs.writeFileSync(other, summary.replace('Skipped: 1', 'Skipped: 0'));
      await check('surefire 兼容仅 XML 与同名文本套件', () => {
        const totals = parseSurefire(mixed);
        assert(totals.tests === 2 && totals.files === 2 && totals.skipped === 0, '配对套件重复计数');
      });

      const a = path.join(mixed, 'TEST-A.xml');
      const b = path.join(mixed, 'TEST-B.xml');
      fs.copyFileSync(a, b);
      await rejectMixed('将同一 XML 改名充当另一套件', '文件名与套件名不符');
      fs.writeFileSync(b, fs.readFileSync(a, 'utf8').replace('name="A" tests=', 'name="B" tests='));
      await rejectMixed('冒用其他套件的用例', '用例不属于当前套件');
      fs.writeFileSync(b, '<testsuite name="B" tests="1" failures="0" errors="0" skipped="0"></testsuite>');
      await rejectMixed('用例丢失', 'XML 用例数不一致');
      fs.writeFileSync(b, '<testsuite name="B" tests="0" failures="0" errors="0" skipped="0"/>');
      await rejectMixed('部分套件零执行', '空套件');
      fs.writeFileSync(b, '<testsuite name="B" tests="1" failures="0" errors="0" skipped="0">'
        + '<testcase classname="B$Nested" name="example()[1]"/><system-out><![CDATA[<testcase classname="X"/>]]></system-out></testsuite>');
      await check('surefire 兼容嵌套类与参数化用例', () => {
        assert(parseSurefire(mixed).tests === 2, '参数化或嵌套用例计数错误');
      });
      fs.mkdirSync(path.join(mixed, 'duplicate'));
      fs.copyFileSync(b, path.join(mixed, 'duplicate', 'TEST-B.xml'));
      await rejectMixed('跨目录重复套件', '跨文件重复的套件');

      const vitest = path.join(sandbox, 'vitest-results.json');
      const frontend = path.join(sandbox, 'sql-manager-frontend', 'src');
      fs.mkdirSync(path.join(frontend, 'jobs'), { recursive: true });
      const spec = path.join(frontend, 'panel.spec.js');
      const second = path.join(frontend, 'jobs', 'panel.spec.js');
      fs.writeFileSync(spec, '');
      const report = {
        success: true, numTotalTests: 7, numPassedTests: 7, numFailedTests: 0, numPendingTests: 0,
        numTotalTestSuites: 2, numPassedTestSuites: 2, numFailedTestSuites: 0, numPendingTestSuites: 0,
        testResults: [{ name: spec, status: 'passed', assertionResults: Array.from({ length: 7 }, () => ({ status: 'passed' })) }]
      };
      fs.writeFileSync(vitest, JSON.stringify(report), 'utf8');
      const frontendManifest = () => buildManifest({ module: 'frontend', artifacts: [fixtures], vitest, root: sandbox });
      await check('嵌套 describe 不等于文件数', frontendManifest);
      fs.writeFileSync(second, '');
      await rejectCoverage('缺少整个 Vitest 文件', frontendManifest);
      const split = name => fs.writeFileSync(vitest, JSON.stringify({ ...report, testResults: [
        { ...report.testResults[0], assertionResults: report.testResults[0].assertionResults.slice(0, 5) },
        { ...report.testResults[0], name, assertionResults: report.testResults[0].assertionResults.slice(5) }
      ] }));
      // All expected files are present; only the repeated identity makes this invalid.
      const suite = report.testResults[0];
      fs.writeFileSync(vitest, JSON.stringify({ ...report, numTotalTestSuites: 3, numPassedTestSuites: 3,
        testResults: [
          { ...suite, assertionResults: suite.assertionResults.slice(0, 3) },
          { ...suite, name: second, assertionResults: suite.assertionResults.slice(3, 5) },
          { ...suite, assertionResults: suite.assertionResults.slice(5) }
        ]
      }));
      await rejectCoverage('重复 Vitest 文件', frontendManifest, '覆盖重复');
      split(path.join(sandbox, 'outside.spec.js'));
      await rejectCoverage('其他路径冒充测试文件', frontendManifest);
      split(second);
      await check('不同目录的同名文件', frontendManifest);
      if (process.platform === 'win32' && /^[a-z]:/i.test(second)) {
        split(second.replace(/^[a-z]:/i, drive => drive === drive.toUpperCase() ? drive.toLowerCase() : drive.toUpperCase()));
        await check('同一工作树的盘符大小写', frontendManifest);
      }
      // Keep file identities and totals valid. Reject only because the assertion details are wrong.
      const rejectDetails = (name, testResults) => check(`vitest 拒绝${name}`, async () => {
        fs.writeFileSync(vitest, JSON.stringify({ ...report, testResults }));
        let rejected;
        try { await frontendManifest(); } catch (error) { rejected = error; }
        assert(rejected instanceof ManifestError && rejected.message.includes('未通过、跳过或缺失的用例结果'),
          `未正确拒绝${name}`);
      });
      await rejectDetails('部分文件零执行', [suite, { ...suite, name: second, assertionResults: [] }]);
      fs.unlinkSync(second);
      await rejectDetails('明细跳过', [{
        ...suite, assertionResults: [{ status: 'pending' }, ...suite.assertionResults.slice(1)]
      }]);
      fs.writeFileSync(vitest, JSON.stringify(report));

      const manifest = await buildManifest({
        module: 'backend',
        artifacts: [fixtures],
        surefire,
        vitest,
        root: sandbox,
        gitSha: '0123456789abcdef0123456789abcdef01234567',
        generatedAt: '2026-12-10T00:00:00.000Z'
      });

      await check('schema/module/gitSha/generatedAt', () => {
        assert(manifest.schema === 1, 'schema 必须为 1');
        assert(manifest.module === 'backend', 'module 必须保留');
        assert(manifest.gitSha === '0123456789abcdef0123456789abcdef01234567', 'gitSha 必须保留');
        assert(manifest.generatedAt === '2026-12-10T00:00:00.000Z', 'generatedAt 必须保留');
      });

      await check('递归收集与稳定排序', () => {
        const paths = manifest.files.map((file) => file.path);
        const expected = ['fixtures/a first.txt', 'fixtures/abc.txt', 'fixtures/nested/beta.bin', 'fixtures/z-last.txt'];
        assert(JSON.stringify(paths) === JSON.stringify(expected), `排序错误：${paths.join(', ')}`);
        const resorted = [...paths].sort((left, right) => (left < right ? -1 : left > right ? 1 : 0));
        assert(JSON.stringify(paths) === JSON.stringify(resorted), 'files 不是字典序');
      });

      await check('SHA-256 与字节数', () => {
        const abc = manifest.files.find((file) => file.path === 'fixtures/abc.txt');
        assert(abc !== undefined, '缺少 abc.txt');
        assert(abc.bytes === 3, `abc.txt 字节数错误：${abc.bytes}`);
        assert(abc.sha256 === ABC_SHA256, `abc.txt SHA-256 错误：${abc.sha256}`);
        const beta = manifest.files.find((file) => file.path === 'fixtures/nested/beta.bin');
        const expectedBeta = createHash('sha256').update(Buffer.from([0, 1, 2, 3])).digest('hex');
        assert(beta !== undefined && beta.bytes === 4 && beta.sha256 === expectedBeta, '嵌套二进制文件哈希错误');
      });

      await check('surefire 核对文本副本且只按 XML 汇总', () => {
        assert(
          JSON.stringify(manifest.tests.surefire) === JSON.stringify({ tests: 5, failures: 0, errors: 0, skipped: 1, files: 2 }),
          `surefire 汇总错误：${JSON.stringify(manifest.tests.surefire)}`
        );
      });

      await check('vitest 汇总', () => {
        assert(
          JSON.stringify(manifest.tests.vitest) ===
            JSON.stringify({ numTotalTests: 7, numPassedTests: 7, numFailedTests: 0 }),
          `vitest 汇总错误：${JSON.stringify(manifest.tests.vitest)}`
        );
      });

      await check('写出后逐字节可重读', () => {
        const output = path.join(sandbox, 'out', 'manifest.json');
        writeManifest(output, manifest);
        const replayed = JSON.parse(fs.readFileSync(output, 'utf8'));
        assert(replayed.schema === 1 && replayed.files.length === 4, '重读的 manifest 不完整');
        assert(JSON.stringify(replayed.files) === JSON.stringify(manifest.files), '重读的 files 不一致');
      });

      await check('缺失制品明确报错', async () => {
        let rejected = null;
        try {
          await buildManifest({
            module: 'frontend',
            artifacts: [path.join(sandbox, 'missing-dist')],
            surefire: null,
            vitest: null,
            root: sandbox,
            gitSha: 'deadbeef',
            generatedAt: '2026-12-10T00:00:00.000Z'
          });
        } catch (error) {
          rejected = error;
        }
        assert(rejected instanceof ManifestError, '缺失制品必须抛出 ManifestError');
        assert(rejected.message.includes('制品路径不存在'), `错误信息不明确：${rejected && rejected.message}`);
      });

      const invalid = [
        ['缺参数', null], ['缺文件', 'missing'], ['汇总不符', { numTotalTests: 8 }],
        ['非成功', { success: false }], ['零执行', { numTotalTests: 0, numPassedTests: 0, testResults: [] }],
        ['失败', { numFailedTests: 1 }], ['跳过', { numPendingTests: 1 }], ['无明细', { testResults: [] }],
        ['失败套件', { numFailedTestSuites: 1, numPassedTestSuites: 1 }],
        ['待运行套件', { numPendingTestSuites: 1, numPassedTestSuites: 1 }],
        ['套件汇总矛盾', { numPassedTestSuites: 1 }]
      ];
      for (const [name, patch] of invalid) {
        await check(`vitest 拒绝${name}`, async () => {
          const file = patch === 'missing' ? path.join(sandbox, 'missing.json') : patch && vitest;
          if (typeof patch === 'object' && patch) fs.writeFileSync(file, JSON.stringify({ ...report, ...patch }));
          let rejected;
          try { await buildManifest({ module: 'frontend', artifacts: [fixtures], vitest: file, root: sandbox }); }
          catch (error) { rejected = error; }
          assert(rejected instanceof ManifestError, `未拒绝${name}`);
        });
      }

      console.log(`SELF_TEST_CASES ${results.length}`);
      console.log('SELF_TEST_OK');
      return 0;
    } finally {
      fs.rmSync(sandbox, { recursive: true, force: true });
    }
  })();
}

async function main() {
  const options = parseArgs(process.argv.slice(2));
  if (options.selfTest) {
    if (options.module !== null || options.output !== null || options.artifacts.length > 0 || options.surefire !== null || options.vitest !== null) {
      fail('--self-test 不能与生成参数同时使用。');
    }
    return runSelfTest();
  }
  return runCli(options);
}

main().then(
  (code) => {
    process.exitCode = code;
  },
  (error) => {
    if (error instanceof ManifestError) {
      console.error(`ERROR: ${error.message}`);
    } else {
      console.error(`ERROR: ${error && error.stack ? error.stack : error}`);
    }
    process.exitCode = 1;
  }
);