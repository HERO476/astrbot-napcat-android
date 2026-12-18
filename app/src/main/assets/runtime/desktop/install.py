"""Prepare a generic desktop in the existing Ubuntu guest. No bridge is installed."""
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import threading

ROOT = Path('/manager/extensions/desktop')
MARKER = Path('/var/lib/astrbot-manager/desktop.json')
PENDING = MARKER.with_suffix('.pending')
PACKAGES_MARKER = MARKER.with_name('desktop-packages.json')
SOURCES = json.loads((ROOT / 'sources.json').read_text())
TOOLS = ['Xvfb', 'xauth', 'fluxbox', 'feh', 'x11vnc', 'websockify', 'tmux', 'xdpyinfo', 'dbus-run-session', 'gcc', 'g++', 'make', 'python3', 'curl']
COMPATIBILITY_FILES = ['guest_compat.c', 'proc_locks.py', 'guest-compat']


def transfer_state(stage, downloaded=None, total=None, speed=0):
    value = dict(stage=stage, speed=speed)
    if downloaded is not None:
        value['downloaded'] = downloaded
    if total is not None:
        value['total'] = total
    print('ASTRBOT_TRANSFER ' + json.dumps(value), flush=True)


def desktop_state(phase, current=0, total=0, package=''):
    print('ASTRBOT_DESKTOP ' + json.dumps(dict(phase=phase, current=current, total=total, package=package)), flush=True)


def installed_packages():
    # One database read replaces a dpkg-query process for every bundled package.
    output = subprocess.check_output(['dpkg-query', '-W',
        '-f=${Package}\t${Architecture}\t${db:Status-Status}\t${Version}\n'], text=True)
    result = {}
    for line in output.splitlines():
        fields = line.split('\t')
        if len(fields) == 4 and fields[2] == 'installed':
            result[fields[0], fields[1]] = fields[3]
    return result


def preinstalled_packages_ready():
    if PENDING.exists() or not PACKAGES_MARKER.is_file():
        return False
    bundle_path = ROOT / 'bundled-packages/manifest.json'
    bundle = json.loads(bundle_path.read_text())
    marker = json.loads(PACKAGES_MARKER.read_text())
    if (marker.get('schemaVersion') != 1 or
            marker.get('bundleSHA256') != hashlib.sha256(bundle_path.read_bytes()).hexdigest() or
            marker.get('baseRuntimeSHA256') != bundle['baseRuntimeSha256']):
        return False
    installed = installed_packages()
    return all(installed.get((p['name'], p['architecture'])) == p['version'] for p in bundle['packages'])


def dependency_archives(bundle, bundle_directory):
    installed = installed_packages()
    archives = []
    for index, item in enumerate(bundle['packages'], 1):
        desktop_state('VERIFYING', index, len(bundle['packages']), item['name'])
        assert Path(item['file']).name == item['file'] and item['file'].endswith('.deb')
        archive = bundle_directory / item['file']
        assert archive.stat().st_size == item['bytes']
        with archive.open('rb') as stream:
            assert hashlib.file_digest(stream, 'sha256').hexdigest() == item['sha256']
        # Request both fields together; retain archive identity checks without
        # starting two Linux processes per package under PRoot.
        output = subprocess.check_output(['dpkg-deb', '-f', str(archive), 'Package', 'Version'], text=True)
        control = dict(line.split(': ', 1) for line in output.splitlines() if ': ' in line)
        assert control.get('Package') == item['name'] and control.get('Version') == item['version']
        current = installed.get((item['name'], item['architecture']))
        if current is not None and (current == item['version'] or subprocess.run(
                ['dpkg', '--compare-versions', current, 'ge', item['version']]).returncode == 0):
            continue  # Preserve equal or newer user-installed packages.
        archives.append(str(archive))
    return archives


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def atomic_json(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + '.new')
    temporary.write_text(json.dumps(data, indent=2) + '\n')
    temporary.chmod(0o600)
    os.replace(temporary, path)


def compatibility_digest():
    digest = hashlib.sha256()
    for name in COMPATIBILITY_FILES:
        digest.update((ROOT / name).read_bytes())
    return digest.hexdigest()


QQ_PACKAGE = 'linuxqq'
QQ_ARCHITECTURE = 'arm64'
QQ_MIN_BYTES = 100 * 1024 * 1024
QQ_MAX_BYTES = 600 * 1024 * 1024
# Builds verified against this integration; anything else must be at least QQ_MIN_BUILD.
QQ_MIN_BUILD = 53644
QQ_COMPATIBLE_BUILDS = {'3.2.34-53644', '3.2.36-55539', '3.2.36-55723', '3.2.32-51802'}


def qq_build(version):
    revision = version.rsplit('-', 1)[-1]
    return int(revision) if revision.isdigit() else 0


def qq_version_allowed(version):
    return version in QQ_COMPATIBLE_BUILDS or qq_build(version) >= QQ_MIN_BUILD


def ar_members(path):
    """Walk the ar container and refuse anything that is not exactly three well-formed members.

    A truncated archive, a member whose declared length runs past EOF, a stray padding byte or an
    extra member all indicate a repacked/tampered file and must fail here, before dpkg sees it.
    """
    total = path.stat().st_size
    members = []
    with path.open('rb') as stream:
        assert stream.read(8) == b'!<arch>\n', 'not a Debian package'
        while True:
            header = stream.read(60)
            if not header:
                break
            assert len(header) == 60, 'truncated ar member header'
            assert header[58:60] == b'`\n', 'corrupt ar member header'
            name = header[0:16].decode('ascii', 'replace').strip().rstrip('/')
            size_text = header[48:58].decode('ascii', 'replace').strip()
            assert size_text.isdigit(), f'bad ar member size {size_text!r} for {name}'
            size = int(size_text)
            offset = stream.tell()
            assert offset + size <= total, f'truncated ar member {name}'
            members.append({'name': name, 'size': size, 'offset': offset})
            stream.seek(size + (size & 1), os.SEEK_CUR)
        assert stream.tell() == total, 'unexpected trailing bytes after the last ar member'
    names = [member['name'] for member in members]
    assert len(members) == 3, f'expected 3 ar members, found {len(members)}: {names}'
    assert names[0] == 'debian-binary', f'unexpected first member {names[0]}'
    assert names[1].startswith('control.tar'), f'unexpected control member {names[1]}'
    assert names[2].startswith('data.tar'), f'unexpected data member {names[2]}'
    with path.open('rb') as stream:
        stream.seek(members[0]['offset'])
        assert stream.read(min(members[0]['size'], 4)) == b'2.0\n', 'unsupported deb format version'
    return members


def qq_payload_digests(path):
    """Verify every regular file in data.tar against the package's own md5sums.

    This is the integrity check for builds the app has no pinned SHA-256 for: a single changed
    byte, an injected file or a removed file makes the listing disagree with the payload.
    """
    control = subprocess.check_output(['dpkg-deb', '--ctrl-tarfile', str(path)], timeout=120)
    expected = {}
    with tarfile.open(fileobj=io.BytesIO(control)) as bundle:
        entry = next((bundle.extractfile(name) for name in ('./md5sums', 'md5sums')
                      if name in bundle.getnames()), None)
        assert entry is not None, 'package has no md5sums list'
        for line in entry.read().decode('utf-8', 'replace').splitlines():
            digest, _, name = line.partition('  ')
            digest = digest.strip()
            if len(digest) == 32 and name:
                expected[name.lstrip('./')] = digest
    assert expected, 'empty md5sums list'
    desktop_state('VERIFYING', 0, len(expected), 'md5sums')
    process = subprocess.Popen(['dpkg-deb', '--fsys-tarfile', str(path)], stdout=subprocess.PIPE,
                               stderr=subprocess.DEVNULL)
    # A corrupt archive can stall the decompressor forever; kill it after the same budget the
    # caller uses for the whole mode, so the installer always returns one line instead of hanging.
    watchdog = threading.Timer(120, process.kill)
    watchdog.daemon = True
    watchdog.start()
    seen = set()
    try:
        with tarfile.open(fileobj=process.stdout, mode='r|') as payload:
            for member in payload:
                if not member.isfile():
                    continue
                name = member.name.lstrip('./')
                digest = expected.get(name)
                assert digest is not None, f'{name} is not listed in md5sums'
                actual = hashlib.md5()
                source = payload.extractfile(member)
                for chunk in iter(lambda: source.read(1024 * 1024), b''):
                    actual.update(chunk)
                assert actual.hexdigest() == digest, f'md5 mismatch for {name}'
                seen.add(name)
                if len(seen) % 20000 == 0:
                    desktop_state('VERIFYING', len(seen), len(expected), 'md5sums')
    finally:
        watchdog.cancel()
        if process.stdout:
            process.stdout.close()
        process.wait()
    assert process.returncode == 0, 'dpkg-deb could not read the payload (timeout or corruption)'
    missing = sorted(set(expected) - seen)
    assert not missing, f'md5sums lists missing files (first: {missing[0]})'


def download_expectation():
    """Digest recorded by the app for the file it just downloaded, if any.

    The app writes download-source.json next to the archive before every network download, so a
    mirror package is held to the exact bytes it published instead of only its internal md5sums.
    """
    try:
        data = json.loads((ROOT / 'download-source.json').read_text())
    except Exception:
        return None
    sha = data.get('sha256')
    if not isinstance(sha, str) or len(sha) != 64:
        return None
    return data


def inspect_qq_archive(archive, spec, verify_payload=True, expected_digest=None):
    """Identity policy for a Linux QQ deb.

    A file whose size equals the pinned archive must also match its digest: same size is not proof.
    A downloaded mirror package must match the digest the app recorded for it. Only a package with
    no published digest at all (bundled asset or user-supplied file) falls back to ar structure
    plus the package's own md5sums.
    """
    size = archive.stat().st_size
    assert QQ_MIN_BYTES <= size <= QQ_MAX_BYTES, f'unexpected deb size {size}'
    members = ar_members(archive)
    output = subprocess.check_output(
        ['dpkg-deb', '-f', str(archive), 'Package', 'Architecture', 'Version'], text=True, timeout=60)
    control = dict(line.split(': ', 1) for line in output.splitlines() if ': ' in line)
    assert control.get('Package') == QQ_PACKAGE, f'package {control.get("Package")} is not {QQ_PACKAGE}'
    assert control.get('Architecture') == QQ_ARCHITECTURE, f'architecture {control.get("Architecture")} is not {QQ_ARCHITECTURE}'
    version = control.get('Version', '')
    assert version, 'missing Version'
    build = qq_build(version)
    assert qq_version_allowed(version), \
        f'unsupported QQ build {version} (need >= {QQ_MIN_BUILD} or a known good build)'
    pinned = size == spec['bytes']
    digest = None
    if pinned or expected_digest:
        with archive.open('rb') as stream:
            digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    if pinned:
        assert digest == spec['sha256'], 'the archive has the pinned size but not the pinned digest'
    if expected_digest:
        assert digest == expected_digest, 'downloaded archive does not match its published SHA-256'
    if verify_payload and not pinned and not expected_digest:
        qq_payload_digests(archive)
    return {'version': version, 'build': build, 'bytes': size, 'pinned': pinned,
            'digest': digest, 'members': members}


def install_compatibility():
    staged = ROOT / 'libguest-compat.so.new'
    try:
        run('gcc', '-shared', '-fPIC', '-O2', '-Wall', '-Wextra', '-Werror',
            '-Wl,-z,relro,-z,now', '-o', str(staged), str(ROOT / 'guest_compat.c'), '-ldl')
        run('python3', '-c', 'import ctypes,sys; ctypes.CDLL(sys.argv[1])', str(staged))
        staged.chmod(0o700)
        os.replace(staged, ROOT / 'libguest-compat.so')
    finally:
        staged.unlink(missing_ok=True)
    (ROOT / 'guest-compat').chmod(0o700)


def install_qq():
    archive = ROOT / 'download.deb'
    spec = SOURCES['qq']
    expected = download_expectation()
    identity = inspect_qq_archive(archive, spec, expected_digest=(expected or {}).get('sha256'))
    version = identity['version']
    pinned = identity['pinned']
    digest = identity['digest']
    if digest is None:
        with archive.open('rb') as stream:
            digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    if expected:
        wanted = expected.get('version')
        assert not wanted or wanted == version, f'downloaded {version} does not match the requested {wanted}'
        size = expected.get('bytes')
        assert not size or int(size) == identity['bytes'], 'downloaded size does not match the requested archive'
    target, staged, previous = (ROOT / name for name in ['qq', 'qq.installing', 'qq.previous'])
    marker = ROOT / 'qq.json'
    if previous.exists():
        assert not previous.is_symlink(), 'Previous QQ must be a managed directory'
        if target.exists():
            assert not target.is_symlink(), 'Existing QQ must be a managed directory'
            package = json.loads((target / 'opt/QQ/resources/app/package.json').read_text())
            committed = json.loads(marker.read_text()) if marker.exists() else {}
            if (package.get('version') == version == committed.get('version')
                    and committed.get('archiveSHA256') == digest):
                # The marker commits the replacement. Cleanup may have been interrupted.
                assert package['main'] == './application.asar/app_launcher/index.js'
                assert not (target / 'opt/QQ/resources/app/loadNapCat.js').exists()
                shutil.rmtree(previous)
            else:
                # Replacement was not committed; retain it as staging and restore the old QQ.
                if staged.exists():
                    assert not staged.is_symlink()
                    shutil.rmtree(staged)
                target.rename(staged)
                previous.rename(target)
        else:
            previous.rename(target)
    if target.exists():
        assert not target.is_symlink(), 'Existing QQ must be a managed directory'
        package = json.loads((target / 'opt/QQ/resources/app/package.json').read_text())
        assert package['main'] == './application.asar/app_launcher/index.js'
        assert not (target / 'opt/QQ/resources/app/loadNapCat.js').exists()
    if staged.exists():
        assert not staged.is_symlink()
        shutil.rmtree(staged)
    staged.mkdir()
    run('dpkg-deb', '-x', str(archive), str(staged), timeout=300)
    package = json.loads((staged / 'opt/QQ/resources/app/package.json').read_text())
    assert package['version'] == version, f'package {package.get("version")} does not match deb {version}'
    assert package['main'] == './application.asar/app_launcher/index.js'
    assert not (staged / 'opt/QQ/resources/app/loadNapCat.js').exists()
    output = subprocess.check_output(['ldd', str(staged / 'opt/QQ/qq')], text=True, timeout=60)
    assert 'not found' not in output, output
    old_marker = json.loads(marker.read_text()) if marker.exists() else None
    if target.exists():
        target.rename(previous)
    try:
        staged.rename(target)
        atomic_json(marker, {'schemaVersion': 1, 'version': version, 'archiveSHA256': digest,
                             'pinned': pinned})
    except BaseException:
        if target.exists():
            target.rename(staged)
        if previous.exists():
            previous.rename(target)
        if old_marker is not None:
            atomic_json(marker, old_marker)
        else:
            marker.unlink(missing_ok=True)
        raise
    if previous.exists():
        shutil.rmtree(previous)


def main():
    mode = sys.argv[1]
    if mode == 'activate':
        # Only a build-generated snapshot with the exact locked package state can
        # bypass installation. Modified/older guests use the offline repair path.
        if not preinstalled_packages_ready():
            return 75
        desktop_state('CHECKING')
        assert all(shutil.which(tool) for tool in TOOLS)
        assert Path('/usr/share/novnc/vnc.html').is_file()
        desktop_state('COMPATIBILITY')
        install_compatibility()
        packages = subprocess.check_output(['dpkg-query', '-W', '-f=${binary:Package}\t${Version}\n', *SOURCES['packages']], text=True)
        atomic_json(MARKER, {'schemaVersion': 1, 'packages': packages.splitlines(), 'compatibilitySHA256': compatibility_digest()})
    elif mode in ('dependencies', 'preinstall'):
        assert subprocess.check_output(['dpkg', '--print-architecture'], text=True).strip() == SOURCES['architecture']
        release = dict(line.split('=', 1) for line in Path('/etc/os-release').read_text().splitlines() if '=' in line)
        assert release.get('VERSION_ID', '').strip('"') == SOURCES['ubuntuVersion']
        environment = dict(os.environ, DEBIAN_FRONTEND='noninteractive')
        if PENDING.is_file():
            transfer_state('INSTALLING')
            desktop_state('RECOVERING')
            run('dpkg', '--configure', '-a', env=environment)
        atomic_json(PENDING, {'schemaVersion': 1})
        # No network during initialization or repair. Every package is supplied by
        # the APK and independently verified before dpkg changes the environment.
        bundle_directory = ROOT / 'bundled-packages'
        bundle = json.loads((bundle_directory / 'manifest.json').read_text())
        assert bundle['schemaVersion'] == 1 and bundle['architecture'] == SOURCES['architecture']
        assert bundle['requestedPackages'] == SOURCES['packages']
        archives = dependency_archives(bundle, bundle_directory)
        transfer_state('INSTALLING')
        desktop_state('UNPACKING', total=len(archives))
        if archives:
            options = ['--abort-after=1'] if mode == 'preinstall' else []
            run('dpkg', *options, '--force-confold', '-i', *archives, env=environment)
        desktop_state('CONFIGURING')
        run('dpkg', '--configure', '-a', env=environment)
        desktop_state('CHECKING')
        assert all(shutil.which(tool) for tool in TOOLS)
        assert Path('/usr/share/novnc/vnc.html').is_file()
        if mode == 'preinstall':
            atomic_json(PACKAGES_MARKER, {'schemaVersion': 1,
                'bundleSHA256': hashlib.sha256((bundle_directory / 'manifest.json').read_bytes()).hexdigest(),
                'baseRuntimeSHA256': bundle['baseRuntimeSha256']})
        else:
            desktop_state('COMPATIBILITY')
            install_compatibility()
            packages = subprocess.check_output(['dpkg-query', '-W', '-f=${binary:Package}\t${Version}\n', *SOURCES['packages']], text=True)
            atomic_json(MARKER, {'schemaVersion': 1, 'packages': packages.splitlines(), 'compatibilitySHA256': compatibility_digest()})
        PENDING.unlink()
        run('apt-get', 'clean')
    elif mode == 'qq':
        # Any failure is reported as one machine-readable line: the UI must show a localized
        # reason, never a Python traceback.
        try:
            install_qq()
        except Exception as error:
            reason = (str(error).strip().splitlines() or [type(error).__name__])[0]
            print('ASTRBOT_QQ_ERROR ' + json.dumps({'reason': reason[:300]}), flush=True)
            return 65
    else:
        raise ValueError('Unknown preparation operation')


if __name__ == '__main__':
    sys.exit(main())
