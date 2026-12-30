import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError, URLError

spec = importlib.util.spec_from_file_location('prepare_release', Path(__file__).with_name('prepare-release.py'))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


class PrepareReleaseTest(unittest.TestCase):
    def test_manual_branch_and_tag_versions(self):
        self.assertEqual(release.resolve_version('workflow_dispatch', 'branch', 'publish', '0.7.7'), '0.7.7')
        self.assertEqual(release.resolve_version('workflow_dispatch', 'tag', 'v0.7.7', '0.7.7'), '0.7.7')
        self.assertEqual(release.resolve_version('push', 'tag', 'v0.7.7', ''), '0.7.7')

    def test_two_digit_patch(self):
        for version in ('0.7.10', '0.7.99', '99.99.99'):
            self.assertEqual(release.resolve_version('push', 'tag', f'v{version}', ''), version)
            self.assertEqual(release.resolve_version('workflow_dispatch', 'branch', 'publish', version), version)

    def test_invalid_versions_and_events(self):
        for version in ('', 'v0.7.7', '0.7.7-SNAPSHOT', '0.7', '0.7.7.1', '0.7.7\n', ' 0.7.7',
                        '00.7.7', '100.0.0', '0.100.0', '0.7.100', '$(touch injected)'):
            with self.subTest(version=version), self.assertRaises(ValueError):
                release.resolve_version('workflow_dispatch', 'branch', 'publish', version)
        with self.assertRaises(ValueError):
            release.resolve_version('workflow_dispatch', 'tag', 'v0.7.6', '0.7.7')
        with self.assertRaises(ValueError):
            release.resolve_version('push', 'branch', 'publish', '')

    def test_existing_tag_must_point_to_current_commit(self):
        with patch.object(release.subprocess, 'run') as run, patch.object(release.subprocess, 'check_output') as head:
            run.return_value = subprocess.CompletedProcess([], 0, stdout='old\n')
            head.return_value = 'new\n'
            with self.assertRaises(ValueError):
                release.check_tag('0.7.7')
            head.return_value = 'old\n'
            release.check_tag('0.7.7')
            run.return_value = subprocess.CompletedProcess([], 1, stdout='')
            release.check_tag('0.7.8')
            run.return_value = subprocess.CompletedProcess([], 128, stdout='')
            with self.assertRaises(RuntimeError):
                release.check_tag('0.7.8')

    def test_published_version_and_network_failures_stop_release(self):
        with patch.object(release, 'urlopen') as open_url:
            open_url.return_value.__enter__.return_value.status = 200
            with self.assertRaises(ValueError):
                release.check_published_version('0.7.7')
            for code in (403, 429, 500):
                open_url.side_effect = HTTPError('https://example.invalid', code, 'test', {}, None)
                with self.assertRaises(RuntimeError):
                    release.check_published_version('0.7.7')
            open_url.side_effect = URLError('offline')
            with self.assertRaises(URLError):
                release.check_published_version('0.7.7')
            open_url.side_effect = HTTPError('https://example.invalid', 404, 'test', {}, None)
            release.check_published_version('0.7.7')

    def run_preflight(self, changelog, event='workflow_dispatch', requested='0.7.7'):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        (root / 'CHANGELOG.md').write_text(changelog)
        env = {
            'GITHUB_EVENT_NAME': event, 'GITHUB_REF_TYPE': 'tag' if event == 'push' else 'branch',
            'GITHUB_REF_NAME': 'v0.7.7' if event == 'push' else 'publish', 'REQUESTED_VERSION': requested,
            'RUNNER_TEMP': str(root), 'GITHUB_ENV': str(root / 'env'), 'GITHUB_OUTPUT': str(root / 'output'),
            'GITHUB_STEP_SUMMARY': str(root / 'summary'), 'GITHUB_SHA': 'abc123',
        }
        previous = Path.cwd()
        # Preserve the real extractor path while running against a temporary CHANGELOG.
        with patch.object(release, '__file__', str(Path(release.__file__).resolve())), \
                patch.dict(os.environ, env), patch.object(release, 'check_tag'), \
                patch.object(release, 'check_published_version') as published:
            os.chdir(root)
            try:
                try:
                    release.main()
                except (ValueError, subprocess.CalledProcessError):
                    self.assertFalse((root / 'env').exists())
                    self.assertFalse((root / 'output').exists())
                    published.assert_not_called()
                    raise
                if event == 'workflow_dispatch':
                    published.assert_called_once_with('0.7.7')
                else:
                    published.assert_not_called()
            finally:
                os.chdir(previous)
        return root

    def test_valid_changelog_exports_release_version_and_notes(self):
        root = self.run_preflight('# 0.7.7 / 2026-12-04\n\n* Fix startup crash.\n')
        self.assertEqual((root / 'env').read_text(), 'FLASHCAT_RELEASE_VERSION=0.7.7\n')
        self.assertEqual((root / 'output').read_text(), 'version=0.7.7\n')
        self.assertIn('Fix startup crash', (root / 'release-changelog.md').read_text())
        self.assertIn('Central Portal', (root / 'summary').read_text())

    def test_tag_zip_path_still_exports_tag_version(self):
        root = self.run_preflight('# 0.7.7 / 2026-12-04\n\n* Fix.\n', event='push', requested='')
        self.assertEqual((root / 'env').read_text(), 'FLASHCAT_RELEASE_VERSION=0.7.7\n')
        self.assertIn('GitHub Release', (root / 'summary').read_text())

    def test_missing_empty_or_duplicate_notes_do_not_export_version(self):
        for changelog in ('# Unreleased\n\n* Fix.\n', '# 0.7.7 / 2026-12-04\n',
                          '# 0.7.7 / 2026-12-04\n\n* Fix.\n\n# 0.7.7 / 2026-12-04\n\n* Duplicate.\n'):
            with self.subTest(changelog=changelog), self.assertRaises(subprocess.CalledProcessError):
                self.run_preflight(changelog)


if __name__ == '__main__':
    unittest.main()
