import json
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

from Tests.test_native import build_dex, read_files

JAR = Path(__file__).resolve().parents[1] / 'build' / 'tvport.jar'
PACKAGE = 'org.example.hosted'
URL = 'https://app.example.org'
MANIFEST = f'''<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="{PACKAGE}" android:versionCode="1" android:versionName="1.0.0">
    <application android:label="Sample hosted"/>
</manifest>'''
WEB = '<!doctype html><html><body>Local web content</body></html>'


class HostedTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='tvport-hosted-')
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        self.output = self.root / 'output'

    def apk(self, config, *, name='hosted.apk'):
        path = self.root / name
        with zipfile.ZipFile(path, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr('AndroidManifest.xml', MANIFEST)
            archive.writestr('classes.dex', build_dex(PACKAGE, 'SampleActivity'))
            archive.writestr('assets/capacitor.config.json', config)
            archive.writestr('assets/capacitor.plugins.json', '[]')
            archive.writestr('assets/public/index.html', WEB)
        return path

    def cli(self, *args):
        return subprocess.run(['java', '-jar', str(JAR), *map(str, args), '--json'],
                              cwd=self.root, capture_output=True, encoding='utf-8',
                              timeout=60, check=False)

    def success(self, *args):
        result = self.cli(*args)
        self.assertEqual(result.returncode, 0, result.stderr + result.stdout)
        self.assertEqual(result.stderr.strip(), '')
        return json.loads(result.stdout)

    def converted(self, apk, mode):
        analysis = self.success('inspect', apk)
        self.assertEqual(analysis['mode'], mode, analysis)
        self.assertEqual(analysis['packageName'], PACKAGE)
        result = self.success('convert', apk, '-o', self.output)
        self.assertEqual(result['mode'], mode)
        self.assertEqual(result['appId'], analysis['appId'])
        path = Path(result['outputPath'])
        self.assertEqual(path.parent.resolve(), self.output.resolve())
        prefix = f"usr/palm/applications/{analysis['appId']}/"
        return {p.removeprefix(prefix): content for p, content in read_files(path).items()
                if p.startswith(prefix)}

    def test_explicit_https_config_generates_hosted_launcher(self):
        apk = self.apk(json.dumps({'server': {'url': URL}}))
        files = self.converted(apk, 'Hosted')
        self.assertEqual(json.loads(files['appinfo.json'])['main'], 'index.html')
        self.assertIn(f'href="{URL}"', files['index.html'].decode('utf-8'))
        self.assertIn('src="launch.js"', files['index.html'].decode('utf-8'))
        self.assertEqual(files['launch.js'].decode('utf-8').strip(),
                         f'window.location.replace("{URL}");')
        self.assertNotIn(WEB.encode('utf-8'), files.values())
        self.assertFalse(any(name.endswith(('.apk', '.dex')) for name in files))

    def test_config_without_url_converts_bundled_web(self):
        apk = self.apk(json.dumps({'server': {'androidScheme': 'https'}}))
        files = self.converted(apk, 'Web')
        self.assertIn(b'<body>Local web content</body>', files['index.html'])
        self.assertNotIn('launch.js', files)

    def rejected(self, config):
        apk = self.apk(config)
        inspection = self.cli('inspect', apk)
        if inspection.returncode == 0:
            self.assertEqual(json.loads(inspection.stdout)['mode'], 'Unsupported')
        else:
            self.assertIn(inspection.returncode, (1, 3))
            self.assertTrue(json.loads(inspection.stderr)['error'])
        conversion = self.cli('convert', apk, '-o', self.output)
        self.assertIn(conversion.returncode, (1, 3), conversion.stderr + conversion.stdout)
        self.assertEqual(conversion.stdout.strip(), '')
        self.assertTrue(json.loads(conversion.stderr)['error'])
        self.assertEqual(list(self.output.glob('*.ipk')), [])

    def test_insecure_http_url_is_rejected(self):
        self.rejected(json.dumps({'server': {'url': 'http://app.example.org'}}))

    def test_loopback_url_is_rejected(self):
        self.rejected(json.dumps({'server': {'url': 'https://127.0.0.1'}}))

    def test_fragment_url_is_rejected(self):
        self.rejected(json.dumps({'server': {'url': URL + '#section'}}))

    def test_url_credentials_are_rejected(self):
        self.rejected(json.dumps({'server': {'url': 'https://user:pass@app.example.org'}}))

    def test_duplicate_json_keys_are_rejected(self):
        self.rejected('{"server":{"url":"https://app.example.org",'
                      '"url":"https://other.example.org"}}')


if __name__ == '__main__':
    unittest.main()
