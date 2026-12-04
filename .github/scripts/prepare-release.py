#!/usr/bin/env python3
"""Validate the release before building, then export one version for all Gradle steps."""
import os
from pathlib import Path
import re
import subprocess
import sys
from urllib.error import HTTPError
from urllib.request import urlopen


def resolve_version(event, ref_type, ref_name, requested):
    if event == 'workflow_dispatch':
        version = requested
    elif event == 'push' and ref_type == 'tag' and ref_name.startswith('v'):
        version = ref_name[1:]
    else:
        raise ValueError('Only manual releases and vX.Y.Z tag pushes are supported.')
    if not re.fullmatch(r'(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)', version):
        raise ValueError('Enter a release version such as 0.7.7, without v, whitespace or a SNAPSHOT suffix.')
    # Match Version's versionCode ranges; reject unsupported versions before the expensive build.
    major, minor, patch = (int(part) for part in version.split('.'))
    if major >= 100 or minor >= 100 or patch >= 10:
        raise ValueError('SDK versionCode currently requires major/minor < 100 and patch < 10.')
    if ref_type == 'tag' and ref_name != f'v{version}':
        raise ValueError('The entered version must match the selected tag.')
    return version


def check_tag(version):
    existing = subprocess.run(
        ['git', 'rev-parse', '--verify', '--quiet', f'refs/tags/v{version}^{{commit}}'],
        capture_output=True, text=True,
    )
    if existing.returncode == 0:
        head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()
        if existing.stdout.strip() != head:
            raise ValueError(f'Tag v{version} already points to another commit. Select that tag or use a new version.')
    elif existing.returncode != 1:
        raise RuntimeError('Could not check the existing release tag.')


def check_published_version(version):
    # A fast duplicate check for the SDK's mandatory core module. Central still validates
    # the full deployment, including partial or staged releases not visible in this index.
    artifact = 'dd-sdk-android-core'
    url = f'https://repo.maven.apache.org/maven2/cloud/flashcat/{artifact}/{version}/{artifact}-{version}.pom'
    try:
        with urlopen(url, timeout=30) as response:
            if response.status != 200:
                raise RuntimeError(f'Unexpected Maven Central response: {response.status}')
    except HTTPError as error:
        if error.code == 404:
            return
        raise RuntimeError(f'Cannot check Maven Central: HTTP {error.code}') from error
    raise ValueError(f'cloud.flashcat:{artifact}:{version} is already published; use a new version.')


def main():
    version = resolve_version(
        os.environ['GITHUB_EVENT_NAME'], os.environ['GITHUB_REF_TYPE'],
        os.environ['GITHUB_REF_NAME'], os.environ.get('REQUESTED_VERSION', ''),
    )
    check_tag(version)
    notes = Path(os.environ['RUNNER_TEMP']) / 'release-changelog.md'
    subprocess.run([
        'bash', str(Path(__file__).with_name('extract-release-notes.sh')),
        '--changelog', 'CHANGELOG.md', '--version', version, '--level', '1', '--output', str(notes),
    ], check=True)
    if os.environ['GITHUB_EVENT_NAME'] == 'workflow_dispatch':
        check_published_version(version)
    with open(os.environ['GITHUB_ENV'], 'a') as output:
        output.write(f'FLASHCAT_RELEASE_VERSION={version}\n')
    with open(os.environ['GITHUB_OUTPUT'], 'a') as output:
        output.write(f'version={version}\n')
    with open(os.environ['GITHUB_STEP_SUMMARY'], 'a') as output:
        output.write(f'## SDK 正式版 {version}\n\n')
        output.write(f'- 构建提交：`{os.environ["GITHUB_SHA"]}`\n')
        if os.environ['GITHUB_EVENT_NAME'] == 'workflow_dispatch':
            output.write('- 目标：Maven Central；上传成功后需在 Central Portal 手动确认发布。\n')
        else:
            output.write('- 目标：GitHub Release 的 Maven 仓库 ZIP。\n')
    print(f'Release version: {version}')


if __name__ == '__main__':
    try:
        main()
    except (ValueError, RuntimeError, OSError, subprocess.CalledProcessError) as error:
        print(f'Release preflight failed: {error}', file=sys.stderr)
        sys.exit(1)
