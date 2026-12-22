#!/usr/bin/env python3
"""Verify EtlFileUploadProxyIT on an isolated, quiescent file store (Python 3.8+).

Use the unmodified stdout of ONE successful IT invocation, including its verified
actorId line. Logs predating that line are invalid. Run before and after restart:
  python scripts/ci-upload-files.py --log it.log --root /absolute/read-only/mount
  tar -C /absolute/read-only/mount -cf - . | python scripts/ci-upload-files.py --log it.log --tar-stdin

Pass binary stdin unchanged and check BOTH producer and verifier exit codes. Windows
PowerShell 5.1 text pipelines corrupt tar. Do not use a TTY or compressed archives.
This does not replace checking the IT exit code, Surefire or the proxy's own temp root.
"""

import argparse
import hashlib
import os
from pathlib import Path
import re
import stat
import struct
import sys
import tarfile


# Independent expectations for the IT's repeating 00..ff raw byte stream.
VECTORS = {
    1048576: ('FIXED', 'fbbab289f7f94b25736c58be46a994c441fd02552cc6022352e3d86d2fab7c83'),
    1048577: ('FIXED', '607deb6eccbc844880b9d7b523751a4cdba0452727b885c74264bfe1fb7843e2'),
    67108864: ('FIXED', '281e519df3077b557c6b03f5da83c4e8d397219259615dd7c3308f89cae8f2a6'),
    1048578: ('SLOW', '1a257c73d9bfefb11144111a029f625ef1fc7c94321c33dc49cf08f89faf9f35'),
}
ACTOR = re.compile(r'status=authenticated-actor actorId=([1-9][0-9]{0,18})')
ROW = re.compile(r'status=(FIXED|SLOW)-201 sizeBytes=([1-9][0-9]{0,8}) '
                 r'assetId=([0-9a-f]{8}-[0-9a-f]{4}-8[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}) '
                 r'sha256=([0-9a-f]{64})')
END = 'status=ready-and-rejected-uploads-absent'
META = struct.Struct('>4sqq32s')  # EtlFileStore: magic, owner, sizeBytes, raw SHA-256
BLOCK = tarfile.BLOCKSIZE


class Invalid(Exception):
    """Only fixed reason codes are printed, never filenames, log lines or credentials."""


def require(condition, code):
    if not condition:
        raise Invalid(code)


def local_path(path, directory):
    # The operator supplies trusted local paths, not archive paths. Reject links,
    # junctions, non-regular inputs and UNC paths before reading any file contents.
    path = path.absolute()
    require('..' not in path.parts and not path.anchor.startswith(('\\\\', '//')), 'LOCAL_PATH')
    for part in (*reversed(path.parents), path):
        info = part.lstat()
        require(not getattr(info, 'st_file_attributes', 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT, 'LOCAL_PATH')
        if part == path and not directory:
            require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, 'LOCAL_FILE')
        else:
            require(stat.S_ISDIR(info.st_mode), 'LOCAL_PATH')
    return info


def expected_files(log):
    require(local_path(log, False).st_size <= 16 * 1024 * 1024, 'IT_LOG')
    raw = log.read_bytes()
    codec = 'utf-16' if raw.startswith((b'\xff\xfe', b'\xfe\xff')) else 'utf-8-sig'
    records, sizes = {}, set()
    actor = None
    ended = False
    for line in raw.decode(codec, errors='replace').splitlines():
        if line.startswith('status=authenticated-actor'):
            match = ACTOR.fullmatch(line)
            require(actor is None and match, 'IT_LOG')
            actor = int(match.group(1))
            require(actor < 2**63, 'IT_LOG')
        elif line == END:
            require(not ended and sizes == VECTORS.keys(), 'IT_LOG')
            ended = True
        elif line.startswith('status=') and '-201 ' in line:
            match = ROW.fullmatch(line)
            require(actor is not None and not ended and match, 'IT_LOG')
            mode, length, asset, digest = match.groups()
            size = int(length)
            require(size not in sizes and VECTORS.get(size) == (mode, digest), 'IT_LOG')
            require(asset + '.blob' not in records, 'IT_LOG')
            sizes.add(size)
            for suffix in ('.blob', '.meta'):
                records[asset + suffix] = size, bytes.fromhex(digest), actor
    require(ended and len(records) == 8, 'IT_LOG')
    return records


def read_exact(stream, count):
    data = stream.read(count)
    require(len(data) == count, 'TAR_TRUNCATED')
    return data


class Check:
    def __init__(self, expected):
        self.expected = expected
        self.seen = set()

    def file(self, name, length, stream):
        require(name in self.expected and name not in self.seen, 'FILE_SET')
        size, digest, actor = self.expected[name]
        if name.endswith('.meta'):
            require(length == META.size, 'METADATA')
            magic, owner, stored_size, stored_digest = META.unpack(read_exact(stream, length))
            require(magic == b'ETF1' and owner == actor
                    and stored_size == size and stored_digest == digest, 'METADATA')
        else:
            require(length == size, 'BLOB_SIZE')
            sha = hashlib.sha256()
            while length:
                chunk = read_exact(stream, min(1024 * 1024, length))
                sha.update(chunk)
                length -= len(chunk)
            require(sha.digest() == digest, 'BLOB_SHA256')
        self.seen.add(name)

    def root(self, root):
        require(root.is_absolute(), 'ABSOLUTE_ROOT_REQUIRED')
        local_path(root, True)
        require(set(os.listdir(root)) == self.expected.keys(), 'FILE_SET')
        # Use only validated IT-generated leaf names, never user-controlled directory entries.
        for name in self.expected:
            leaf = root / name
            info = local_path(leaf, False)
            with leaf.open('rb') as data:
                require(os.path.samestat(info, os.fstat(data.fileno())), 'LOCAL_FILE')
                self.file(name, info.st_size, data)
                require(not data.read(1), 'LOCAL_FILE')
        require(set(os.listdir(root)) == self.expected.keys(), 'FILE_SET')

    def tar(self, stream):
        # Decode a single ordinary header at a time. No extraction, member lookup,
        # implicit following of links or expansion of PAX/GNU extension records.
        marker = False
        while True:
            block = read_exact(stream, BLOCK)
            if not any(block):
                require(not any(read_exact(stream, BLOCK)), 'TAR_TRAILING_DATA')
                padding = stream.read(1024 * 1024 + 1)
                require(len(padding) % BLOCK == 0 and not any(padding), 'TAR_TRAILING_DATA')
                break
            item = tarfile.TarInfo.frombuf(block, encoding='ascii', errors='strict')
            if item.type == tarfile.DIRTYPE:
                require(not marker and item.name == '.' and item.size == 0, 'FILE_SET')
                marker = True
                continue
            require(item.type in (tarfile.REGTYPE, tarfile.AREGTYPE) and not item.linkname, 'TAR_TYPE')
            name = item.name[2:] if item.name.startswith('./') else item.name
            self.file(name, item.size, stream)
            require(not any(read_exact(stream, -item.size % BLOCK)), 'TAR_PADDING')


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--log', required=True, type=Path, help='local raw stdout of one EtlFileUploadProxyIT')
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--root', type=Path, help='absolute local read-only upload root')
    source.add_argument('--tar-stdin', action='store_true', help='uncompressed tar -C ROOT -cf - . on stdin')
    args = parser.parse_args()
    try:
        check = Check(expected_files(args.log))
        if args.tar_stdin:
            check.tar(sys.stdin.buffer)
        else:
            check.root(args.root)
        require(check.seen == check.expected.keys(), 'FILE_SET')
    except Invalid as error:
        print('FAIL', error, file=sys.stderr)
        return 1
    except (tarfile.TarError, UnicodeError, ValueError, OverflowError):
        print('FAIL INVALID_INPUT', file=sys.stderr)
        return 1
    except OSError:
        print('ERROR LOCAL_IO: check the IT log, mount or binary stdin', file=sys.stderr)
        return 2
    print('PASS pairs=%d files=%d blobBytes=%d' % (len(VECTORS), len(check.seen), sum(VECTORS)))
    return 0


if __name__ == '__main__':
    sys.exit(main())
