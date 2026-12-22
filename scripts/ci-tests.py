#!/usr/bin/env python3
"""Fail closed on empty, skipped or incomplete CI evidence (standard library only)."""

import argparse
from collections import Counter
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import stat
import tempfile
from uuid import UUID
import xml.etree.ElementTree as ET


BACKEND = 'com.sqlmanager.service.etl.'
WORKER = 'com.sqlmanager.etl.runtime.'
DRIVER = 'com.sqlmanager.common.driver.VendorJdbcDriverContractTest#'
# Only these specific tests are inapplicable on the GitHub Linux runner without vendor jars.
ALLOWED_SKIPS = {
    'backend': {
        DRIVER + 'gbase8sVendorDriverAcceptsOnlyTheGbasedbtSubProtocol',
        DRIVER + 'oscarVendorDriverAcceptsTheOscarSubProtocol',
        BACKEND + 'EtlArtifactStoreTest#unsupportedHostFailsClosedWithoutCreatingARootForEitherFormat',
        BACKEND + 'EtlFileRootTest#aHostWithoutNativeFileKeysIsRejectedRatherThanUsingTimestamps',
        BACKEND + 'EtlFileRootTest#windowsUntrustedMutationAllowIsRejectedEvenBesideADeny',
        BACKEND + 'EtlFileRootTest#windowsExistingAssetAclIsCheckedRatherThanAssumingInheritance',
        BACKEND + 'EtlFileRootTest#windowsInheritedMutationGrantsAreNotIgnored',
    },
    'etl-worker': {
        'com.sqlmanager.etl.connector.file.FileRecordSourceTest#'
        'unsupportedProvidersFailClosedInsteadOfFallingBackToPathOrTimestamp',
    },
}
REQUIRED = {
    'producer': {
        WORKER + 'RejectContentProducerIT#exportsSealedTypedContentAndOwningSnapshotForJava8Consumer',
    },
    'interop': {
        BACKEND + 'R9QueryWorkerIT#sealedPublishAndRealWorker',
        BACKEND + 'EtlRejectContentInteropIT#verifiesActualJava21ContentAgainstTheJava8SnapshotDerivedPlan',
        BACKEND + 'EtlRejectRuntimeServiceIT#mixedSuccessPersistsIndependentFactsAndAllowsAnotherActualRunOnTheSameRoot',
        BACKEND + 'EtlRejectRuntimeServiceIT#thresholdFailureConfirmsFullRejectKeepsPrimaryAbsentAndThenAllowsSameRootSuccess',
        BACKEND + 'EtlJdbcRejectReplayIT#publishesAndReplaysOnlySelectedPhysicalRejectLine',
    },
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


SUMMARY = re.compile(r'^Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)(?=,|\s*$)', re.M)
COUNTS = ('tests', 'failures', 'errors', 'skipped')


def surefire_pairs(directory):
    # A .txt summary has no method identities and cannot prove which tests were skipped.
    suites = {}
    for path in sorted(directory.rglob('*')):
        kind = path.suffix.lower()
        if kind not in {'.xml', '.txt'} or not path.is_file():
            continue
        key = (path.parent, path.stem.removeprefix('TEST-'))
        pair = suites.setdefault(key, {})
        require(kind not in pair, f'{path.name}: 重复的 Surefire 报告')
        pair[kind] = path
    require(suites, '缺少本轮 Surefire XML 报告')
    for (_, name), pair in suites.items():
        require('.xml' in pair, f'{name}: 文本报告缺少同名 Surefire XML')
        yield pair['.xml'], pair.get('.txt')


def check_surefire(mode, directory, sources=None):
    passed = Counter()
    skipped = []
    suites = set()
    for path, text in surefire_pairs(directory):
        suite = ET.parse(path).getroot()
        name = suite.get('name')
        require(name and path.name == f'TEST-{name}.xml', f'{path.name}: XML 文件名与套件名不符')
        require(name not in suites, f'{name}: 跨文件重复的 Surefire 套件')
        suites.add(name)
        if text is not None:
            summaries = SUMMARY.findall(text.read_text(encoding='utf-8'))
            require(len(summaries) == 1, f'{text.name}: 需要且只允许一条 Surefire 汇总')
            require(tuple(map(int, summaries[0])) == tuple(int(suite.attrib[k]) for k in COUNTS),
                    f'{text.name}: 文本与 XML 计数不一致')
        cases = suite.findall('testcase')
        require(cases, f'{path.name}: 不允许空套件')
        require(suite.tag == 'testsuite' and int(suite.attrib['tests']) == len(cases), f'{path.name}: 用例数不一致')
        require(int(suite.attrib['errors']) == int(suite.attrib['failures']) == 0, f'{path.name}: 非零错误或失败')
        require(int(suite.attrib['skipped']) == len(suite.findall('testcase/skipped')), f'{path.name}: 跳过数不一致')
        for case in cases:
            # Surefire can include $Nested classes under the outer suite and repeat parameterized names.
            owner = case.get('classname', '')
            require(owner == name or owner.startswith(name + '$'), f'{path.name}: 用例不属于当前套件')
            key = owner + '#' + case.attrib['name'].removesuffix('()')
            require(not any(child.tag not in {'skipped', 'system-out', 'system-err'} for child in case),
                    f'{path.name}: 非通过状态')
            if case.find('skipped') is not None:
                require(key in ALLOWED_SKIPS.get(mode, set()), f'{key}: 意外跳过')
                skipped.append(key)
            else:
                passed[key] += 1
    require(passed, '没有实际通过的用例')
    if sources is not None:
        # Project convention: one *Test.java per regular suite. ITs run separately.
        expected = {'.'.join(p.relative_to(sources).with_suffix('').parts)
                    for p in sources.rglob('*Test.java') if p.is_file()}
        require(expected, f'{sources}: 未发现常规测试源码')
        require(suites == expected, f'常规套件覆盖不完整：缺少 {sorted(expected - suites)[:5]}，'
                                    f'多出 {sorted(suites - expected)[:5]}')
    for key in REQUIRED.get(mode, set()):
        require(passed[key] == 1, f'{key}: 必跑方法应恰好成功一次，实际 {passed[key]}')
    return {'passed': sum(passed.values()), 'allowedSkips': skipped, 'reports': len(suites)}


# EtlRejectRuntimeServiceIT has fixed input and two independent output roots.
PRIMARY = (b'{"id":0,"amount":1.2300,"flag":false}\n'
           b'{"id":2,"amount":1.2300,"flag":true}\n')
REJECT_HEADER = {'schemaVersion': 1, 'nodeId': 'guard', 'ruleIndex': 0, 'fieldIndex': 0}
REJECT_ROWS = [{**REJECT_HEADER, 'record': {'id': i, 'amount': 1.23, 'flag': flag}}
               for i, flag in ((-1, False), (None, None))]


def canonical(value):
    # This fixture's snapshots use only integer numbers. Compare JSON types too (False != 0).
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False)


def digest(text):
    return sha256(text.encode('utf-8')).hexdigest()


def unique_object(pairs):
    obj = dict(pairs)
    require(len(obj) == len(pairs), 'JSON 对象含重复字段')
    return obj


def read_json(path):
    return json.loads(path.read_text(encoding='utf-8'), object_pairs_hook=unique_object)


def check_entry(path, directory=False):
    info = path.lstat()
    require(not getattr(info, 'st_file_attributes', 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT, '证据目录包含链接')
    if directory:
        require(stat.S_ISDIR(info.st_mode), '需要真实的运行目录')
    else:
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_size > 0,
                '证据目录包含空文件、链接或非常规文件')


def file_facts(data):
    return {'rowCount': 2, 'sizeBytes': len(data), 'sha256': sha256(data).hexdigest()}


def check_artifacts(run, entries, proof, committed):
    # Derive names from the owning snapshot, never open a path supplied by a descriptor.
    snapshot = proof['snapshot']
    plan = snapshot['plan']
    sink, reject = plan['sink'], plan['reject']
    storage = sink['storageIdentity']
    generation = proof['generation']
    snapshot_hash = digest(canonical(snapshot))
    require(snapshot_hash == proof['snapshotHash'] and type(generation) is int and generation > 0
            and re.fullmatch('[0-9a-f]{64}', storage) and sink['nodeId'] == 'write' and sink['format'] == 'NDJSON',
            '运行快照、代次或主文件计划不符')
    quality = plan['steps'][0]['config']['quality']
    require(canonical(quality) == canonical({'action': 'REJECT'} if committed else {'action': 'REJECT', 'maxFailures': 0}),
            '运行终态与阈值计划不符')
    owner = {'runId': run.name, 'generation': generation, 'snapshotHash': snapshot_hash, 'storageIdentity': storage}
    primary = digest(f'file-artifact-v1\n{run.name}\n{generation}\n{snapshot_hash}\nwrite')
    identity = {**REJECT_HEADER, 'role': 'REJECT', 'format': 'NDJSON_ENVELOPE_V1', 'storageIdentity': storage,
                'recordSchemaHash': digest(canonical(reject['recordFields']))}
    require(canonical({k: reject[k] for k in identity}) == canonical(identity), '拒绝文件计划不符')
    key = {**identity, **owner, 'budget': reject['budget']}
    rejected = digest('etl-reject-artifact-v1\0' + canonical(key))
    identity.update(owner, artifactId=rejected, mainArtifactId=primary)
    plan_hash = digest('etl-reject-storage-plan-v1\0' + canonical({**identity, 'budget': reject['budget']}))
    require(proof['rejectPlanHash'] == plan_hash, '拒绝确认计划摘要不符')

    expected = {'readback.json', rejected + '.ndjson', rejected + '.reject-confirmed'}
    if committed:
        expected.update({primary + '.ndjson', primary + '.confirmed'})
    require(entries == expected, '产物或确认文件集合不符')
    data = (run / (rejected + '.ndjson')).read_bytes()
    lines = data.decode('utf-8').split('\n')
    require(len(lines) == 3 and not lines[-1] and canonical([
        json.loads(line, object_pairs_hook=unique_object) for line in lines[:2]]) == canonical(REJECT_ROWS),
        '拒绝行内容不符')
    descriptor = {**identity, **file_facts(data)}
    require(canonical(proof['rejectArtifact']) == canonical({
        'schemaVersion': 1, 'status': 'CONFIRMED', 'artifact': descriptor}), '拒绝文件描述或摘要不符')
    require(canonical(read_json(run / (rejected + '.reject-confirmed'))) == canonical({
        'schemaVersion': 1, 'planHash': plan_hash, 'artifact': descriptor}), '拒绝确认文件不符')
    if committed:
        data = (run / (primary + '.ndjson')).read_bytes()
        require(data == PRIMARY, '主文件内容不符')
        require(canonical(read_json(run / (primary + '.confirmed'))) == canonical({
            **owner, 'artifactId': primary, 'nodeId': 'write', 'format': 'NDJSON', **file_facts(data)}), '主确认文件不符')
    return storage


def check_runtime(directory, worker_sha):
    require(re.fullmatch('[0-9a-f]{64}', worker_sha), '缺少本轮 Worker SHA-256')
    check_entry(directory, directory=True)
    histories = {}
    states = Counter()
    for run in directory.iterdir():
        check_entry(run, directory=True)
        entries = set()
        for entry in run.iterdir():
            check_entry(entry)
            entries.add(entry.name)
        require('readback.json' in entries and str(UUID(run.name)) == run.name, '运行目录身份不符')
        proof = read_json(run / 'readback.json')
        require(proof['runId'] == run.name and proof['workerSha256'] == worker_sha, '运行身份或 Worker SHA-256 不符')
        require(proof['parentJavaVersion'].startswith('1.8.') and re.search(r'version "21[."]', proof['childJavaVersion']),
                '非 Java 8 → Java 21')
        summary, ordinal = proof['resultSummary'], proof['runOrdinal']
        status = summary['status']
        committed = status == 'SUCCEEDED'
        require(status in ('SUCCEEDED', 'FAILED') and summary['code'] == ('NONE' if committed else 'INVALID_VALUE')
                and summary['targetState'] == ('COMMITTED' if committed else 'ROLLED_BACK')
                and summary['readRows'] == 4 and summary['batchedRows'] == 2
                and proof['primaryDataPresent'] is committed and proof['primarySidecarPresent'] is committed,
                '运行状态或主产物状态不符')
        require(type(ordinal) is int and ordinal in (1, 2)
                and canonical([proof['remainingRootLocks'], proof['actualChildrenExited']]) == canonical([0, ordinal]),
                '运行序号、子进程数或锁证明不完整')
        storage = check_artifacts(run, entries, proof, committed)
        history = histories.setdefault(storage, {})
        require(ordinal not in history, '同一输出根重复运行序号')
        history[ordinal] = proof
        states[status] += 1

    require(len(histories) == 2 and states == {'SUCCEEDED': 3, 'FAILED': 1}, '缺少成功、阈值失败或同根复用的真实拒绝产物')
    for history in histories.values():
        require(set(history) == {1, 2} and history[2]['resultSummary']['status'] == 'SUCCEEDED', '缺少同根第二次成功运行')
        require((history[1]['snapshotHash'] == history[2]['snapshotHash']) ==
                (history[1]['resultSummary']['status'] == 'SUCCEEDED'), '同根运行快照关系不符')
        children, codes = [], []
        for ordinal in (1, 2):
            proof = history[ordinal]
            status = proof['resultSummary']['status']
            code = 0 if status == 'SUCCEEDED' else 1
            codes.append(code)
            children.append({'ordinal': ordinal, 'runId': proof['runId'], 'generation': proof['generation'],
                             'snapshotHash': proof['snapshotHash'], 'status': status, 'expectedStatus': status,
                             'expectedExitCode': code, 'actualExitCode': code})
            require(canonical(proof['actualChildExitCodes']) == canonical(codes)
                    and canonical(proof['childResults']) == canonical(children), '子进程身份、历史、状态或退出码不符')
    return {'workerSha256': worker_sha, 'confirmedRejects': states}


def runtime_fixture(base, worker_sha):
    data = (b'{"schemaVersion":1,"nodeId":"guard","ruleIndex":0,"fieldIndex":0,'
            b'"record":{"id":-1,"amount":1.2300,"flag":false}}\n'
            b'{"schemaVersion":1,"nodeId":"guard","ruleIndex":0,"fieldIndex":0,'
            b'"record":{"id":null,"amount":1.2300,"flag":null}}\n')
    fields = [{'name': 'id', 'type': 'INT64'}, {'name': 'amount', 'type': 'DECIMAL'}, {'name': 'flag', 'type': 'BOOLEAN'}]
    budget = {'maxRows': 10000, 'maxBytes': 67108864, 'maxFieldBytes': 65536, 'maxEnvelopeBytes': 1048576}
    for group, exits in enumerate(((1, 0), (0, 0))):
        children = []
        storage = digest(str(group))
        for ordinal, code in enumerate(exits, 1):
            run = base / str(UUID(int=2 * group + ordinal))
            run.mkdir()
            status = 'FAILED' if code else 'SUCCEEDED'
            quality = {'action': 'REJECT', 'maxFailures': 0} if code else {'action': 'REJECT'}
            spec = {'schemaVersion': 1, 'role': 'REJECT', 'format': 'NDJSON_ENVELOPE_V1', 'nodeId': 'guard',
                    'ruleIndex': 0, 'fieldIndex': 0, 'recordSchemaHash': digest(canonical(fields)), 'storageIdentity': storage}
            sink = {'nodeId': 'write', 'format': 'NDJSON', 'storageIdentity': storage}
            snapshot = {'plan': {'sink': sink, 'reject': dict(spec, recordFields=fields, budget=budget),
                                 'steps': [{'config': {'quality': quality}}]}}
            snapshot_hash = digest(canonical(snapshot))
            owner = {'runId': run.name, 'generation': 2, 'snapshotHash': snapshot_hash}
            primary = digest(f'file-artifact-v1\n{run.name}\n2\n{snapshot_hash}\nwrite')
            binding = dict(spec, **owner, budget=budget)
            rejected = digest('etl-reject-artifact-v1\0' + canonical(binding))
            binding.update(artifactId=rejected, mainArtifactId=primary)
            plan_hash = digest('etl-reject-storage-plan-v1\0' + canonical(binding))
            binding.pop('budget')
            artifact = dict(binding, **file_facts(data))
            (run / (rejected + '.ndjson')).write_bytes(data)
            (run / (rejected + '.reject-confirmed')).write_text(canonical({
                'schemaVersion': 1, 'planHash': plan_hash, 'artifact': artifact}), encoding='utf-8')
            if not code:
                (run / (primary + '.ndjson')).write_bytes(PRIMARY)
                (run / (primary + '.confirmed')).write_text(canonical({
                    **owner, **sink, 'artifactId': primary, **file_facts(PRIMARY)}), encoding='utf-8')
            children.append(dict(owner, ordinal=ordinal, status=status, expectedStatus=status,
                                 expectedExitCode=code, actualExitCode=code))
            proof = {
                **owner, 'workerSha256': worker_sha, 'parentJavaVersion': '1.8.0', 'childJavaVersion': 'version "21"',
                'remainingRootLocks': 0, 'actualChildrenExited': ordinal, 'runOrdinal': ordinal,
                'childResults': children, 'actualChildExitCodes': exits[:ordinal],
                'resultSummary': {'status': status, 'targetState': 'ROLLED_BACK' if code else 'COMMITTED',
                                  'code': 'INVALID_VALUE' if code else 'NONE', 'readRows': 4, 'batchedRows': 2},
                'primaryDataPresent': not code, 'primarySidecarPresent': not code,
                'rejectArtifact': {'schemaVersion': 1, 'status': 'CONFIRMED', 'artifact': artifact},
                'snapshot': snapshot, 'rejectPlanHash': plan_hash,
            }
            (run / 'readback.json').write_text(canonical(proof), encoding='utf-8')


def self_test():
    def reject(fn):
        try:
            fn()
        except ValueError:
            return
        raise AssertionError('无效证明未被拦截')

    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        reports = root / 'empty'

        def check():
            return check_surefire('interop', reports)

        def write(keys, skip=False, failure=False):
            nonlocal reports
            reports = Path(tempfile.mkdtemp(dir=root))
            suites = {}
            for i, key in enumerate(keys):
                name, method = key.split('#')
                suite = suites.setdefault(name, ET.Element('testsuite', name=name, failures='0', errors='0', skipped='0'))
                case = ET.SubElement(suite, 'testcase', classname=name, name=method)
                if not i and skip:
                    ET.SubElement(case, 'skipped')
                    suite.set('skipped', '1')
                if not i and failure:
                    ET.SubElement(case, 'failure')
            for name, suite in suites.items():
                suite.set('tests', str(len(suite)))
                ET.ElementTree(suite).write(reports / f'TEST-{name}.xml')

        keys = sorted(REQUIRED['interop'])
        reject(check)
        for invalid in [[], keys[:-1], keys + keys[:1], keys + ['example.Other#extra']]:
            write(invalid, skip=len(invalid) > len(keys) and invalid[-1] != keys[0])
            reject(check)
        write(keys, failure=True)
        reject(check)
        write(keys, skip=True)
        reject(check)
        write(keys)
        require(check()['passed'] == len(keys), '不完整的 IT 自检')
        write([next(iter(ALLOWED_SKIPS['backend'])), 'Other#pass'], skip=True)
        require(len(check_surefire('backend', reports)['allowedSkips']) == 1, '白名单自检失败')
        reject(lambda: check_surefire('etl-worker', reports))
        write(sorted(REQUIRED['producer']))
        check_surefire('producer', reports)
        reject(check)

        # Removing a whole XML/TXT pair must not turn a partial build into a full one.
        sources = root / 'example'
        sources.mkdir()
        (sources / 'LeftTest.java').touch()
        (sources / 'RightTest.java').touch()
        (sources / 'ManualIT.java').touch()
        (sources / 'Fixture.java').touch()
        write(['example.LeftTest#run'])
        reject(lambda: check_surefire('backend', reports, root))
        write(['example.LeftTest#run', 'example.RightTest#run'])
        require(check_surefire('backend', reports, root)['reports'] == 2, '源码与套件同名时应通过')
        write(['example.LeftTest#run', 'other.RightTest#run'])
        reject(lambda: check_surefire('backend', reports, root))
        write(['example.LeftTest#run', 'example.RightTest#run', 'example.ManualIT#run'])
        reject(lambda: check_surefire('backend', reports, root))
        reject(lambda: check_surefire('backend', reports, root / 'absent'))

        # A passing XML must not mask a different suite whose XML went missing.
        mixed = root / 'mixed'
        mixed.mkdir()
        (mixed / 'TEST-A.xml').write_text(
            '<testsuite name="A" tests="1" failures="0" errors="0" skipped="0">'
            '<testcase classname="A" name="ok"/></testsuite>', encoding='utf-8')
        # A healthy suite must not turn an empty companion into a passing run.
        empty = mixed / 'TEST-B.xml'
        empty.write_text('<testsuite name="B" tests="0" failures="0" errors="0" skipped="0"/>', encoding='utf-8')
        reject(lambda: check_surefire('backend', mixed))
        empty.unlink()
        other = mixed / 'B.txt'
        summary = 'Tests run: 1, Failures: 0, Errors: 0, Skipped: 1, Time elapsed: 0.1 s\n'
        other.write_text(summary, encoding='utf-8')

        def check_mixed():
            return check_surefire('backend', mixed)

        reject(check_mixed)  # orphan B.txt
        paired = mixed / 'TEST-B.xml'
        paired.write_text('<testsuite name="B" tests="1" failures="0" errors="0" skipped="1">'
                          '<testcase classname="B" name="unknown"><skipped/></testcase></testsuite>', encoding='utf-8')
        reject(check_mixed)  # counts agree, but the skip isn't allowed
        paired.write_text('<testsuite name="B" tests="1" failures="0" errors="0" skipped="0">'
                          '<testcase classname="B" name="ok"/></testsuite>', encoding='utf-8')
        reject(check_mixed)  # counts disagree
        valid = summary.replace('Skipped: 1', 'Skipped: 0')
        other.write_text(valid + valid, encoding='utf-8')
        reject(check_mixed)
        other.write_text(valid, encoding='utf-8')
        require(check_mixed() == {'passed': 2, 'allowedSkips': [], 'reports': 2}, '配对报告重复计数')
        paired.write_bytes((mixed / 'TEST-A.xml').read_bytes())
        reject(check_mixed)  # A's XML renamed to B, even with matching TXT counts
        paired.write_text(paired.read_text(encoding='utf-8').replace('name="A" tests=', 'name="B" tests='),
                          encoding='utf-8')
        reject(check_mixed)  # renaming the suite alone still leaves A's cases
        paired.write_text('<testsuite name="B" tests="1" failures="0" errors="0" skipped="0">'
                          '<testcase classname="B$Nested" name="example()[1]"/></testsuite>', encoding='utf-8')
        require(check_mixed()['passed'] == 2, '参数化或嵌套用例被误拒绝')
        (mixed / 'duplicate').mkdir()
        (mixed / 'duplicate' / paired.name).write_bytes(paired.read_bytes())
        reject(check_mixed)  # one suite in two subdirectories

        evidence = root / 'runtime'
        evidence.mkdir()
        worker_sha = 'a' * 64

        def runtime():
            return check_runtime(evidence, worker_sha)

        def corrupt(path, data):
            original = path.read_bytes()
            path.write_bytes(data)
            reject(runtime)
            path.write_bytes(original)

        reject(runtime)
        runtime_fixture(evidence, worker_sha)
        valid = {'workerSha256': worker_sha, 'confirmedRejects': {'SUCCEEDED': 3, 'FAILED': 1}}
        require(runtime() == valid, '正常运行时证据被误拒绝')
        reject(lambda: check_runtime(evidence, 'b' * 64))
        failed, succeeded = (evidence / str(UUID(int=n)) for n in (1, 2))
        first = failed / 'readback.json'
        second = succeeded / 'readback.json'
        reject_sidecar = next(failed.glob('*.reject-confirmed'))
        primary_sidecar = next(succeeded.glob('*.confirmed'))
        corrupt(next(failed.glob('*.ndjson')), b'[]\n[]\n')
        corrupt(primary_sidecar.with_suffix('.ndjson'), b'damaged')
        for sidecar in (primary_sidecar, reject_sidecar):
            corrupt(sidecar, b'not-json')
            corrupt(sidecar, b'{}')
        for field, value in [('runId', failed.name), ('sizeBytes', len(PRIMARY) + 1), ('sha256', '0' * 64)]:
            corrupt(primary_sidecar, canonical({**read_json(primary_sidecar), field: value}).encode())
        corrupt(reject_sidecar, canonical(dict(read_json(reject_sidecar), planHash='0' * 64)).encode())
        bad = read_json(first)
        bad['actualChildExitCodes'][0] = 0
        bad['childResults'][0].update(expectedExitCode=0, actualExitCode=0)
        corrupt(first, canonical(bad).encode())
        bad = read_json(second)
        bad['childResults'][0]['runId'] = succeeded.name
        corrupt(second, canonical(bad).encode())
        bad = read_json(second)
        bad.update(runOrdinal=1, actualChildrenExited=1, actualChildExitCodes=[0],
                   childResults=[dict(bad['childResults'][-1], ordinal=1)])
        corrupt(second, canonical(bad).encode())
        corrupt(second, canonical(dict(read_json(second), actualChildExitCodes=[0, 0])).encode())
        leftover = failed / (read_json(first)['rejectArtifact']['artifact']['mainArtifactId'] + '.ndjson')
        leftover.touch()
        reject(runtime)
        leftover.unlink()
        leftover.mkdir()
        reject(runtime)
        leftover.rmdir()
        os.link(first, root / 'hardlink')
        reject(runtime)
        (root / 'hardlink').unlink()
        if os.name == 'posix':
            leftover.symlink_to(first)
            reject(runtime)
            leftover.unlink()
        require(runtime() == valid, '恢复证据后自检失败')
    print('CI_EVIDENCE_SELF_TEST_OK')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=[*ALLOWED_SKIPS, *REQUIRED, 'self-test'])
    parser.add_argument('directory', type=Path, nargs='?')
    parser.add_argument('--evidence', type=Path)
    parser.add_argument('--sha')
    args = parser.parse_args()
    if args.mode == 'self-test':
        self_test()
        return
    if not args.directory or (args.mode == 'interop' and not (args.evidence and args.sha)):
        parser.error('需要 Surefire 目录；interop 还需要 --evidence 和 --sha')
    sources = None
    if args.mode in ALLOWED_SKIPS:
        sources = Path(__file__).resolve().parents[1] / f'sql-manager-{args.mode}' / 'src/test/java'
    result = check_surefire(args.mode, args.directory, sources)
    if args.mode == 'interop':
        result.update(check_runtime(args.evidence, args.sha))
    print(json.dumps({args.mode: result}, sort_keys=True))


if __name__ == '__main__':
    main()
