import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile
import public_package as pack

class PublicPackageTest(unittest.TestCase):
    def archive(self, files):
        stream = io.BytesIO()
        with zipfile.ZipFile(stream, 'w') as z:
            for name, value in files.items():
                z.writestr(name, value)
        return stream.getvalue()

    def test_synthetic_secret_value_is_rejected_without_echo(self):
        value = b'synthetic-sensitive-value-never-print-17'
        with self.assertRaises(pack.PolicyError) as cm:
            pack.scan_archive(self.archive({'classes.dex': b'prefix' + value}), 'apk', (value,))
        self.assertNotIn(value.decode(), str(cm.exception))

    def test_incomplete_web_jar_is_rejected(self):
        with self.assertRaises(pack.PolicyError):
            pack.scan_archive(self.archive({'BOOT-INF/classes/banner.txt': b'banner'}), 'jar')

    def test_legacy_compiled_ai_defaults_are_rejected(self):
        with self.assertRaises(pack.PolicyError):
            pack.scan_archive(self.archive({'classes.dex': b'dex AI_PRIMARY_KEY'}), 'apk')

    def test_private_paths_are_rejected(self):
        for name in ['db/jobs.db', 'assets/local.properties', 'browser-data/Default/Cookies',
                     'secrets/debug.keystore', '.git/config', 'assets/resume.txt',
                     'private-backups/snapshot.txt', '../escape']:
            with self.subTest(name=name), self.assertRaises(pack.PolicyError):
                pack.scan_archive(self.archive({name: b'private'}), 'apk')

    def test_embedded_database_with_innocent_name_is_rejected(self):
        with self.assertRaises(pack.PolicyError):
            pack.scan_archive(self.archive({'assets/innocent.bin': b'SQLite format 3\x00data'}), 'apk')

    def test_nested_dependency_checks_synthetic_values(self):
        marker = b'fictional-nested-credential-29'
        dependency = self.archive({'example.txt': marker})
        jar = self.archive({'BOOT-INF/classes/dist/index.html': b'<html/>', 'BOOT-INF/lib/example.jar': dependency})
        with self.assertRaises(pack.PolicyError):
            pack.scan_archive(jar, 'jar', (marker,))

    def test_web_resource_allowlist_rejects_screenshot(self):
        with self.assertRaises(pack.PolicyError):
            pack.scan_archive(self.archive({'BOOT-INF/classes/dist/index.html': b'<html/>', 'BOOT-INF/classes/images/private.png': b'png'}), 'jar')

    def test_allowlisted_source_does_not_sweep_local_artifacts(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / 'src').mkdir()
            (root / 'src/Main.java').write_text('class Main {}')
            for name in ['local.properties', 'resume.txt', 'jobs.db', 'debug.keystore', 'private-backups.txt']:
                (root / name).write_text('fictional private data')
            policy = {'source_exact': [], 'shared_exact': [], 'source_trees': {'src': ['.java']}}
            self.assertEqual(['src/Main.java'], pack.source_files(root, policy))

    def test_allowed_empty_key_example_is_valid(self):
        blob = self.archive({'config/ai.example.json': json.dumps({'api_key': ''})})
        self.assertEqual(1, pack.scan_archive(blob, 'source'))

    def test_source_archive_member_set_is_exact(self):
        blob = self.archive({'Main.java': 'class Main {}', 'unexpected.txt': 'extra'})
        with self.assertRaises(pack.PolicyError):
            pack.scan_archive(blob, 'source', source_names=['Main.java'])

    def test_symlink_source_cannot_import_external_file(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / 'real.java').write_text('class Hidden {}')
            try:
                (root / 'link.java').symlink_to(root / 'real.java')
            except OSError:
                self.skipTest('Creating symlinks is not permitted on this Windows account')
            policy = {'source_exact': ['link.java'], 'shared_exact': [], 'source_trees': {}}
            with self.assertRaises(pack.PolicyError):
                pack.source_files(root, policy)

if __name__ == '__main__':
    unittest.main()