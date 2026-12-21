"""Allowlisted local public-candidate packaging; no network, startup or real config reads."""
import argparse
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import re
import sys
import tempfile
import zipfile

class PolicyError(Exception):
    pass

SECRET = re.compile(rb"(?i)(?:sk-[a-z0-9_-]{12,}|bearer\s+[a-z0-9_.-]{18,}|https://qyapi\.weixin\.qq\.com/cgi-bin/webhook/send\?key=[^\s\"']+)")
CREDENTIAL_ASSIGNMENT = re.compile(rb'''(?im)["']?(?:api[_-]?key|ai\.(?:primary|fallback)\.key|password|secret|access[_-]?token)["']?\s*[:=]\s*["']([a-z0-9_./+\-=]{16,})["']''')
FORBIDDEN_SUFFIXES = ('.db', '.db-wal', '.db-shm', '.db-journal', '.sqlite', '.sqlite3', '.keystore', '.jks', '.p12', '.pfx', '.pem', '.log', '.tar', '.bundle', '.bak')
FORBIDDEN_PARTS = {'.git', '.gradle', '.idea', '.vscode', 'node_modules', 'browser-data', 'cookies', 'private-backups', 'boss-private-backups', 'signing', 'databases', 'shared_prefs'}

def safe_path(name):
    p = PurePosixPath(name.replace('\\', '/'))
    if p.is_absolute() or '..' in p.parts or (p.parts and ':' in p.parts[0]):
        raise PolicyError('unsafe archive path')
    return p

def forbidden(name):
    p = safe_path(name)
    return (any(x.lower() in FORBIDDEN_PARTS or x.lower().startswith('browser-data.') for x in p.parts)
            or p.name.lower().startswith('.env') or p.name.lower() == 'local.properties'
            or p.name.lower().endswith(FORBIDDEN_SUFFIXES)
            or bool(re.search(r'(?i)(?:^|[/_-])(?:resume|简历|cookie)(?:[._/-]|$)', p.as_posix())))

def scan_bytes(name, data, sentinels=()):
    if SECRET.search(data) or CREDENTIAL_ASSIGNMENT.search(data):
        raise PolicyError('credential pattern: ' + name)
    if b'SQLite format 3\x00' in data:
        raise PolicyError('database content: ' + name)
    for value in sentinels:
        if value and value in data:
            raise PolicyError('synthetic forbidden value found: ' + name)

def scan_archive(blob, kind, sentinels=(), source_names=None, depth=0):
    if depth > 4:
        raise PolicyError('nested archive depth')
    try:
        z = zipfile.ZipFile(io.BytesIO(blob))
    except zipfile.BadZipFile as e:
        raise PolicyError('invalid ZIP container') from e
    with z:
        if z.testzip() is not None:
            raise PolicyError('ZIP CRC failure')
        names = [n for n in z.namelist() if not n.endswith('/')]
        if len(names) != len(set(names)):
            raise PolicyError('duplicate archive member')
        if kind == 'jar' and 'BOOT-INF/classes/dist/index.html' not in names:
            raise PolicyError('public JAR missing built frontend index')
        if kind == 'apk':
            for name in names:
                if re.fullmatch(r'classes\d*\.dex', name):
                    dex = z.read(name)
                    if b'AI_PRIMARY_' in dex or b'AI_FALLBACK_' in dex:
                        raise PolicyError('APK still contains legacy compiled AI defaults')
        if source_names is not None and set(names) != set(source_names):
            raise PolicyError('source archive differs from allowlist')
        for name in names:
            safe_path(name)
            data = z.read(name)
            dependency = kind == 'jar' and name.startswith('BOOT-INF/lib/')
            if kind != 'dependency' and not dependency and forbidden(name):
                raise PolicyError('private path: ' + name)
            if kind == 'jar' and name.startswith('BOOT-INF/classes/'):
                rel = name.removeprefix('BOOT-INF/classes/')
                if not (rel.startswith('com/getjobs/') and rel.endswith('.class')
                        or rel in {'application.yaml', 'banner.txt', 'META-INF/build-info.properties'}
                        or rel.startswith('dist/')):
                    raise PolicyError('resource outside public allowlist: ' + name)
            if dependency or kind == 'dependency':
                for value in sentinels:
                    if value and value in data:
                        raise PolicyError('synthetic forbidden value found in dependency')
            else:
                scan_bytes(name, data, sentinels)
            if data.startswith(b'PK\x03\x04'):
                nested_kind = 'dependency' if dependency or kind == 'dependency' else 'source'
                scan_archive(data, nested_kind, sentinels, depth=depth + 1)
        return len(names)

def source_files(root, policy):
    selected = set(policy['source_exact'] + policy['shared_exact'])
    for folder, suffixes in policy['source_trees'].items():
        for p in (root / folder).rglob('*'):
            if p.is_file() and p.suffix in suffixes:
                selected.add(p.relative_to(root).as_posix())
    for name in sorted(selected):
        path = root / name
        if not path.is_file():
            raise PolicyError('missing required source file: ' + name)
        if any(p.is_symlink() for p in (path, *path.parents)) or not path.resolve().is_relative_to(root.resolve()):
            raise PolicyError('symlink/source escape: ' + name)
        safe_path(name)
    return sorted(selected)

def write_source_zip(root, names, destination):
    with zipfile.ZipFile(destination, 'x', zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for name in names:
            info = zipfile.ZipInfo(name, (2026, 1, 1, 0, 0, 0))
            info.external_attr = 0o100644 << 16
            z.writestr(info, (root / name).read_bytes(), compress_type=zipfile.ZIP_DEFLATED)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-only', action='store_true')
    parser.add_argument('--sentinels', type=Path, help='JSON array of synthetic-only forbidden values; never real credentials')
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    policy = json.loads((root / 'scripts/public-policy.json').read_text(encoding='utf-8'))
    sentinels = tuple(v.encode() for v in json.loads(args.sentinels.read_text(encoding='utf-8'))) if args.sentinels else ()
    output = args.output or root / 'public-output/candidate'
    if output.exists():
        raise PolicyError('output exists; choose a new candidate directory')
    if not output.resolve().is_relative_to((root / 'public-output').resolve()):
        raise PolicyError('output must stay inside this clone public-output directory')
    names = source_files(root, policy)
    examples = json.loads((root / 'config/ai.example.json').read_text(encoding='utf-8'))
    if any(examples[ch]['api_key'] for ch in ('primary', 'fallback')):
        raise PolicyError('example credential must be empty')
    for name in names:
        scan_bytes(name, (root / name).read_bytes(), sentinels)
    artifact = root / policy['artifact']
    if not args.source_only and not artifact.is_file():
        raise PolicyError('public build artifact missing')
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='stage-', dir=output.parent) as temp:
        stage = Path(temp)
        source = stage / (policy['project'] + '-source.zip')
        write_source_zip(root, names, source)
        scan_archive(source.read_bytes(), 'source', sentinels, names)
        reports = [{'file': source.name, 'kind': 'source', 'member_count': len(names), 'allowlist_exact': True}]
        if not args.source_only:
            data = artifact.read_bytes()
            count = scan_archive(data, policy['artifact_kind'], sentinels)
            target = stage / artifact.name
            target.write_bytes(data)
            reports.append({'file': target.name, 'kind': policy['artifact_kind'], 'member_count': count})
        for record in reports:
            p = stage / record['file']
            record['bytes'] = p.stat().st_size
            record['sha256'] = hashlib.sha256(p.read_bytes()).hexdigest()
        report = {'project': policy['project'], 'candidate_only': True, 'not_published': True,
                  'synthetic_forbidden_value_count': len(sentinels), 'synthetic_matches': 0,
                  'real_configuration_read': False, 'files': reports,
                  'limits': ['Not a full privacy audit or Git history clearance.',
                             'No device install, service startup, AI/network call, or functional release acceptance.',
                             'Source policy excludes existing screenshot/payment/resume image resources.']}
        (stage / 'CHECK-RESULT.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        (stage / 'SHA256SUMS.txt').write_text(''.join(r['sha256'] + '  ' + r['file'] + '\n' for r in reports), encoding='utf-8')
        stage.rename(output)
    print(json.dumps({'result': 'PASS', 'project': policy['project'], 'files': len(reports), 'synthetic_matches': 0, 'output': str(output)}, ensure_ascii=False))

if __name__ == '__main__':
    try:
        main()
    except (PolicyError, OSError, ValueError) as e:
        if isinstance(e, PolicyError): print('FAIL: ' + str(e), file=sys.stderr)
        else: print('FAIL: input/output or JSON error (details suppressed)', file=sys.stderr)
        sys.exit(1)