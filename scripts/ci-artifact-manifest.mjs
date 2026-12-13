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
 *   reports. For each report base name the XML report wins and the matching
 *   `.txt` file is ignored, so both reporters are never double counted.
 *   Missing directory, or a directory with no report files, is an error.
 * - tests.vitest: `numTotalTests/numPassedTests/numFailedTests` when the JSON
 *   report exists; null (with a stderr warning) when the file is absent.
 *   Passing a malformed report is an error.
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
  const files = [];
  for (const [key, filePath] of [...seen.entries()].sort(([left], [right]) => (left < right ? -1 : left > right ? 1 : 0))) {
    const { sha256, bytes } = await sha256OfFile(filePath);
    files.push({ path: key, sha256, bytes });
  }
  return files;
}

function parseAttributes(tagText) {
  const attributes = {};
  const pattern = /([A-Za-z][A-Za-z0-9_-]*)\s*=\s*"([^"]*)"/g;
  let match = pattern.exec(tagText);
  while (match !== null) {
    attributes[match[1]] = match[2];
    match = pattern.exec(tagText);
  }
  return attributes;
}

function toCount(attributes, name, filePath) {
  const raw = attributes[name];
  if (raw === undefined) {
    return 0;
  }
  if (!/^\d+$/.test(raw)) {
    fail(`surefire 报告 ${filePath} 的 ${name} 不是整数：${raw}`);
  }
  return Number(raw);
}

function parseSurefireFile(filePath) {
  const text = fs.readFileSync(filePath, 'utf8');
  const extension = path.extname(filePath).toLowerCase();
  if (extension === '.xml') {
    const match = /<testsuite\b[^>]*>/.exec(text);
    if (!match) {
      fail(`surefire XML 报告缺少 <testsuite>：${filePath}`);
    }
    const attributes = parseAttributes(match[0]);
    return {
      tests: toCount(attributes, 'tests', filePath),
      failures: toCount(attributes, 'failures', filePath),
      errors: toCount(attributes, 'errors', filePath),
      skipped: toCount(attributes, 'skipped', filePath)
    };
  }
  const match = /Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)/.exec(text);
  if (!match) {
    fail(`surefire 文本报告格式无法识别：${filePath}`);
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

function parseSurefire(directory) {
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
    const base = path.basename(report, path.extname(report));
    const chosen = byBase.get(base);
    if (!chosen || path.extname(report).toLowerCase() === '.xml') {
      byBase.set(base, report);
    }
  }
  const totals = { tests: 0, failures: 0, errors: 0, skipped: 0, files: 0 };
  for (const fileName of [...byBase.keys()].sort()) {
    const parsed = parseSurefireFile(byBase.get(fileName));
    totals.tests += parsed.tests;
    totals.failures += parsed.failures;
    totals.errors += parsed.errors;
    totals.skipped += parsed.skipped;
    totals.files += 1;
  }
  return totals;
}

function readVitest(filePath, warn) {
  if (!fs.existsSync(filePath)) {
    warn(`vitest JSON 报告不存在，tests.vitest 记为 null：${filePath}`);
    return null;
  }
  let report;
  try {
    report = JSON.parse(fs.readFileSync(filePath, 'utf8'));
  } catch (error) {
    fail(`vitest JSON 报告无法解析：${filePath}（${error.message}）`);
  }
  const fields = ['numTotalTests', 'numPassedTests', 'numFailedTests'];
  const result = {};
  for (const field of fields) {
    if (typeof report[field] !== 'number' || !Number.isInteger(report[field]) || report[field] < 0) {
      fail(`vitest 报告 ${filePath} 缺少合法的 ${field}。`);
    }
    result[field] = report[field];
  }
  return result;
}

function readGitSha() {
  try {
    return execFileSync('git', ['rev-parse', 'HEAD'], {
      cwd: process.cwd(),
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore']
    }).trim();
  } catch (error) {
    const fromEnv = process.env.GITHUB_SHA || process.env.GIT_SHA || '';
    return fromEnv.trim() || null;
  }
}

async function buildManifest({ module, artifacts, surefire, vitest, root, gitSha, generatedAt, warn }) {
  if (!MODULES.has(module)) {
    fail(`--module 必须是 backend、etl-worker 或 frontend，实际为：${module}`);
  }
  if (!Array.isArray(artifacts) || artifacts.length === 0) {
    fail('至少需要一个 --artifact。');
  }
  const files = await buildFiles(artifacts, root);
  const tests = {
    surefire: surefire ? parseSurefire(path.resolve(root, surefire)) : null,
    vitest: vitest ? readVitest(path.resolve(root, vitest), warn) : null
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
    gitSha: readGitSha(),
    warn: (message) => console.error(`WARN: ${message}`)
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
        path.join(surefire, 'TEST-Alpha.xml'),
        '<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="Alpha" tests="3" skipped="1" failures="1" errors="0" time="0.1">\n</testsuite>\n',
        'utf8'
      );
      // 同名 txt 故意写入不同数字，必须被 XML 取代而不是重复累加。
      fs.writeFileSync(path.join(surefire, 'TEST-Alpha.txt'), 'Tests run: 99, Failures: 9, Errors: 9, Skipped: 9, Time elapsed: 1 s\n', 'utf8');
      fs.writeFileSync(path.join(surefire, 'TEST-Beta.txt'), 'Tests run: 2, Failures: 0, Errors: 1, Skipped: 0, Time elapsed: 0.1 s\n', 'utf8');

      const vitest = path.join(sandbox, 'vitest-results.json');
      fs.writeFileSync(
        vitest,
        JSON.stringify({ numTotalTests: 7, numPassedTests: 6, numFailedTests: 1, numPendingTests: 0 }),
        'utf8'
      );

      const manifest = await buildManifest({
        module: 'backend',
        artifacts: [fixtures],
        surefire,
        vitest,
        root: sandbox,
        gitSha: '0123456789abcdef0123456789abcdef01234567',
        generatedAt: '2026-12-10T00:00:00.000Z',
        warn: (message) => fail(`自检不应产生警告：${message}`)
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

      await check('surefire 汇总且 XML 优先去重', () => {
        assert(
          JSON.stringify(manifest.tests.surefire) === JSON.stringify({ tests: 5, failures: 1, errors: 1, skipped: 1, files: 2 }),
          `surefire 汇总错误：${JSON.stringify(manifest.tests.surefire)}`
        );
      });

      await check('vitest 汇总', () => {
        assert(
          JSON.stringify(manifest.tests.vitest) ===
            JSON.stringify({ numTotalTests: 7, numPassedTests: 6, numFailedTests: 1 }),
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
            generatedAt: '2026-12-10T00:00:00.000Z',
            warn: () => {}
          });
        } catch (error) {
          rejected = error;
        }
        assert(rejected instanceof ManifestError, '缺失制品必须抛出 ManifestError');
        assert(rejected.message.includes('制品路径不存在'), `错误信息不明确：${rejected && rejected.message}`);
      });

      await check('缺失 vitest 报告降级为 null', async () => {
        const degraded = await buildManifest({
          module: 'frontend',
          artifacts: [fixtures],
          surefire: null,
          vitest: path.join(sandbox, 'no-such-vitest.json'),
          root: sandbox,
          gitSha: 'deadbeef',
          generatedAt: '2026-12-10T00:00:00.000Z',
          warn: (message) => assert(message.includes('vitest JSON 报告不存在'), `警告文案异常：${message}`)
        });
        assert(degraded.tests.vitest === null, '缺失 vitest 报告应为 null');
        assert(degraded.tests.surefire === null, '未提供 surefire 时应为 null');
      });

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