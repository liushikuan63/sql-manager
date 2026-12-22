"""Offline CLI probes for ci-upload-files.py; no application, containers or network."""

import hashlib
import os
from pathlib import Path
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest


CLI = Path(__file__).with_name('ci-upload-files.py')
MIB = 1024 * 1024
CHUNK = bytes(range(256)) * (MIB // 256)


class UploadFilesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory(prefix='upload-proof-')
        staging = Path(cls.temp.name)
        cls.root = staging / 'isolated'
        cls.root.mkdir()
        cls.log = staging / 'it.log'
        cls.blobs, cls.rows = [], ['status=authenticated-actor actorId=7']
        for i, size in enumerate([MIB, MIB + 1, 64 * MIB, MIB + 2]):
            asset = '98765432-0000-8000-8000-%012d' % i
            path = cls.root / (asset + '.blob')
            cls.blobs.append(path)
            digest = hashlib.sha256()
            with path.open('wb') as output:
                for offset in range(0, size, MIB):
                    chunk = CHUNK[:size - offset]
                    digest.update(chunk)
                    output.write(chunk)
            path.with_suffix('.meta').write_bytes(struct.pack('>4sqq32s', b'ETF1', 7, size, digest.digest()))
            mode = 'SLOW' if size == MIB + 2 else 'FIXED'
            cls.rows.append('status=%s-201 sizeBytes=%d assetId=%s sha256=%s' % (
                mode, size, asset, digest.hexdigest()))
        cls.rows.append('status=ready-and-rejected-uploads-absent')
        cls.log.write_text('\n'.join(cls.rows), encoding='utf-8')

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def run_cli(self, error=None, stream=None, log=None):
        args = [sys.executable, '-B', str(CLI), '--log', str(log or self.log)]
        args.extend(['--root', str(self.root)] if stream is None else ['--tar-stdin'])
        result = subprocess.run(args, stdin=stream, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30)
        self.assertEqual(1 if error else 0, result.returncode, result.stderr)
        if error:
            self.assertIn(error.encode('ascii'), result.stderr)
            self.assertNotIn(b'PASS', result.stdout)
        else:
            self.assertIn(b'PASS pairs=4 files=8 blobBytes=70254595', result.stdout)

    def test_isolated_root_and_raw_ustar_stream(self):
        self.run_cli()
        with tempfile.TemporaryFile(dir=self.temp.name) as data:
            with tarfile.open(fileobj=data, mode='w|', format=tarfile.USTAR_FORMAT) as tar:
                tar.add(self.root, arcname='.')
            data.seek(0)
            self.run_cli(stream=data)
            data.seek(0, os.SEEK_END)
            data.write(b'unexpected second archive')
            data.seek(0)
            self.run_cli('TAR_TRAILING_DATA', data)

    def test_orphan_temporary_and_same_count_substitution(self):
        orphan = self.root / 'a0000000-0000-8000-8000-000000000000.blob'
        for extra in [orphan, self.root / '.upload-residue']:
            with self.subTest(extra=extra.suffix):
                extra.write_bytes(b'x')
                try:
                    self.run_cli('FILE_SET')
                finally:
                    extra.unlink()
        missing = self.blobs[0].with_suffix('.meta')
        missing.rename(orphan)
        try:
            self.run_cli('FILE_SET')  # still eight entries
        finally:
            orphan.rename(missing)

    def test_hard_link_not_an_independent_local_file(self):
        alias = self.log.with_name('outside')
        os.link(self.blobs[0], alias)
        try:
            self.run_cli('LOCAL_FILE')
        finally:
            alias.unlink()

    def test_same_size_corruption_and_invalid_manifest(self):
        blob = self.blobs[0]
        with blob.open('r+b') as out:
            out.write(b'X')
        try:
            self.run_cli('BLOB_SHA256')
        finally:
            with blob.open('r+b') as out:
                out.write(b'\x00')
        meta = blob.with_suffix('.meta')
        original = meta.read_bytes()
        try:
            for offset in [0, 11, 19, 51]:  # magic / positive but different owner / size / SHA
                with self.subTest(offset=offset):
                    corrupt = bytearray(original)
                    corrupt[offset] ^= 1
                    meta.write_bytes(corrupt)
                    self.run_cli('METADATA')
        finally:
            meta.write_bytes(original)

    def test_all_manifests_owned_by_someone_else(self):
        manifests = [blob.with_suffix('.meta') for blob in self.blobs]
        originals = {path: path.read_bytes() for path in manifests}
        try:
            for path, data in originals.items():
                path.write_bytes(data[:4] + struct.pack('>q', 8) + data[12:])
            with self.subTest(source='root'):
                self.run_cli('METADATA')
            with self.subTest(source='tar'), tempfile.TemporaryFile(dir=self.temp.name) as stream:
                with tarfile.open(fileobj=stream, mode='w|', format=tarfile.USTAR_FORMAT) as archive:
                    archive.add(self.root, arcname='.')
                stream.seek(0)
                self.run_cli('METADATA', stream)
            # Prove the verifier reads the login ID, not a fixed fixture value.
            other_log = self.log.with_name('other-actor.log')
            other_log.write_text('\n'.join(['status=authenticated-actor actorId=8'] + self.rows[1:]), encoding='utf-8')
            self.run_cli(log=other_log)
        finally:
            for path, data in originals.items():
                path.write_bytes(data)

    def test_log_must_be_complete_unique_and_match_the_known_payloads(self):
        log = self.log.with_name('wrong.log')
        actor, first = self.rows[:2]
        for rows in [[], self.rows[:-1], self.rows + self.rows, [actor] + [first] * 4 + self.rows[-1:],
                     [actor, first[:-1] + '0'] + self.rows[2:], self.rows[1:], [actor] + self.rows,
                     [first, actor] + self.rows[2:], self.rows + [actor],
                     [actor[:-1] + '0'] + self.rows[1:], [actor[:-1] + '9223372036854775808'] + self.rows[1:]]:
            with self.subTest(rows=len(rows)):
                log.write_text('\n'.join(rows), encoding='utf-8')
                self.run_cli('IT_LOG', log=log)

    def test_rejects_tar_paths_links_duplicate_entries_and_truncation(self):
        name = self.blobs[0].with_suffix('.meta').name
        header = tarfile.TarInfo('./' + name)
        header.size = 52
        full_entry = header.tobuf() + (self.root / name).read_bytes().ljust(512, b'\0')
        link = tarfile.TarInfo(name)
        link.type = tarfile.SYMTYPE
        link.linkname = './unused'
        cases = [(tarfile.TarInfo(prefix + name).tobuf(), 'FILE_SET')
                 for prefix in ('../', '/', 'sub/', '././', 'C:\\')]
        cases.extend([(tarfile.TarInfo('./.upload-residue').tobuf(), 'FILE_SET'),
                      (tarfile.TarInfo('a0000000-0000-8000-8000-000000000000.blob').tobuf(), 'FILE_SET'),
                      (bytes(1024), 'FILE_SET'), (link.tobuf(), 'TAR_TYPE'), (full_entry * 2, 'FILE_SET'),
                      (header.tobuf() + b'\0', 'TAR_TRUNCATED'), (full_entry, 'TAR_TRUNCATED')])
        for payload, code in cases:
            with self.subTest(code=code), tempfile.TemporaryFile(dir=self.temp.name) as stream:
                stream.write(payload)
                stream.seek(0)
                self.run_cli(code, stream)


if __name__ == '__main__':
    unittest.main(verbosity=2)
