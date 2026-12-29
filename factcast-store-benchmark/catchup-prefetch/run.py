"""Run the catchup prefetch comparison against a local FactCast working tree."""

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET


BENCHMARK = Path(__file__).with_name('FetchingQueryBenchmark.java')
PACKAGE = Path('org/factcast/store/internal/catchup/tools/fetching')


def prepare(source, build):
    # Include local store changes without installing a snapshot or editing the checkout.
    files = subprocess.check_output(
        ['git', 'ls-files', '-z', '--cached', '--others', '--exclude-standard'], cwd=source)
    for name in os.fsdecode(files).split('\0'):
        path = source / name
        if not path.is_file() or path.is_symlink() or not path.resolve().is_relative_to(source):
            continue
        target = build / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, target)
    tests = build / 'factcast-store/src/test/java' / PACKAGE
    tests.mkdir(parents=True, exist_ok=True)
    shutil.copy2(BENCHMARK, tests)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('factcast', type=Path, help='root of the FactCast Git checkout')
    parser.add_argument('--rows', type=int)
    parser.add_argument('--payload-bytes', type=int)
    parser.add_argument('--pages', help='comma-separated JDBC page sizes')
    parser.add_argument('--work-micros', help='comma-separated extra processing times per row')
    args = parser.parse_args()
    source = args.factcast.resolve()
    if not (source / 'factcast-store/pom.xml').is_file():
        parser.error('expected a FactCast checkout containing factcast-store/pom.xml')

    properties = {'rows': args.rows, 'payloadBytes': args.payload_bytes,
                  'pages': args.pages, 'workMicros': args.work_micros}
    command = ['mvn-lite', '-pl', 'factcast-store', '-am', '-Dtest=FetchingQueryBenchmark',
               '-Dsurefire.failIfNoSpecifiedTests=false', '-Djacoco.skip=true',
               '-Dfetch.benchmark=true', 'test']
    command.extend(f'-Dfetch.{key}={value}' for key, value in properties.items() if value is not None)

    base = Path('/tmp/agents')
    base.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=base, prefix='factcast-prefetch-') as directory:
        build = Path(directory)
        prepare(source, build)
        subprocess.run([*command, '-f', str(build / 'pom.xml')], cwd=source, check=True)
        reports = build / 'factcast-store/target/surefire-reports'
        report, = reports.glob('TEST-*.FetchingQueryBenchmark.xml')
        output = ET.parse(report).findtext('.//system-out', '')
        if 'page=' not in output:
            raise SystemExit('No prefetch measurements found in the Surefire report')
        print(output.strip())


if __name__ == '__main__':
    main()
