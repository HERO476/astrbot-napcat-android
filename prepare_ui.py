"""Prepare the offline build from the original 1.0.36 APK, without modifying it."""
import argparse, zipfile, shutil
from pathlib import Path

root = Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument('apk', type=Path)
args = parser.parse_args()
dest = root / 'ui-inputs'
if dest.exists():
    raise SystemExit('ui-inputs already exists. Use a fresh source directory.')
sources = {
    'lib/arm64-v8a/': 'lib/arm64-v8a',
    'assets/bootstrap/': 'runtime/bootstrap',
    'assets/third-party/': 'dist/third-party',
    'assets/desktop-packages/': 'optional/desktop-packages',
    'assets/desktop-snapshot/': 'optional/desktop-snapshot',
    'assets/napcat/NapCat.Shell-4.18.41-linux-arm64-rebuild.zip': 'runtime/napcat/NapCat.Shell-4.18.41-linux-arm64-rebuild.zip',
}
with zipfile.ZipFile(args.apk) as z:
    for prefix, subdir in sources.items():
        entries = [n for n in z.namelist() if n.startswith(prefix) and not n.endswith('/')]
        if not entries:
            raise SystemExit('Missing input ' + prefix)
        for n in entries:
            target = dest / subdir
            if prefix.endswith('/'):
                target = target / n[len(prefix):]
            if not target.resolve().is_relative_to(dest.resolve()):
                raise ValueError(n)
            target.parent.mkdir(parents=True, exist_ok=True)
            with z.open(n) as src, target.open('xb') as dst:
                shutil.copyfileobj(src, dst)
props = root / 'local.properties'
paths = {'runtimeAssetsDir':'runtime', 'distributionAssetsDir':'dist','optionalAssetsDir':'optional','nativeLibsDir':'lib'}
with props.open('a', encoding='ascii') as out:
    out.write('\n')
    for key, subdir in paths.items():
        out.write(f'{key}=../ui-inputs/{subdir}\n')
print('Prepared offline build inputs.')
