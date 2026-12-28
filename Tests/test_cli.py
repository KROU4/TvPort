import base64
import hashlib
import io
import json
import struct
import subprocess
import tarfile
import tempfile
import unittest
import warnings
import zipfile
import zlib
from pathlib import Path

JAR = Path(__file__).resolve().parents[1] / 'build' / 'tvport.jar'
PACKAGE = 'com.example.site'
VERSION = '1.2.3'
TITLE = 'Sample site'
APP_ID = 'local.tvport.web.com-example-site.p' + hashlib.sha256(PACKAGE.encode()).hexdigest()[:12]
MANIFEST = f'''<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
 package="{PACKAGE}" android:versionCode="7" android:versionName="{VERSION}">
 <application android:label="{TITLE}"/>
</manifest>'''
BODY = '<body><main>TVPORT_TEST_PAGE<button id="play">Play</button></main></body>'
PAGE = '<!doctype html><html>' + BODY + '</html>'
SCRIPT = 'window.tvPortTest = true;'
PNG = base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNgnVUPAAHGAR9Q9yiHAAAAAElFTkSuQmCC')
ANALYSIS_KEYS = {'packageName', 'version', 'title', 'appId', 'mode', 'details'}


def binary_manifest(utf8, title=TITLE, version_name=True):
    """Construct an Android resource XML document from the published chunk layout."""
    namespace = 'http://schemas.android.com/apk/res/android'
    values = ['manifest', 'package', PACKAGE, namespace, 'versionName', VERSION,
              'versionCode', 'application', 'label', title, 'android']
    missing = 0xFFFFFFFF

    def index(value):
        return missing if value is None else values.index(value)

    def chunk(kind, header, payload):
        return struct.pack('<HHI', kind, 8 + len(header), 8 + len(header) + len(payload)) + header + payload

    def length8(length):
        return bytes([length]) if length < 128 else bytes([0x80 | (length >> 8), length & 255])

    offsets = []
    strings = bytearray()
    for value in values:
        offsets.append(len(strings))
        wide = value.encode('utf-16le')
        if utf8:
            narrow = value.encode()
            strings += length8(len(wide) // 2) + length8(len(narrow)) + narrow + b'\0'
        else:
            strings += struct.pack('<H', len(wide) // 2) + wide + b'\0\0'
    strings += bytes(-len(strings) % 4)
    pool = chunk(1, struct.pack('<IIIII', len(values), 0, 0x100 if utf8 else 0,
                                28 + 4 * len(values), 0),
                 struct.pack('<' + 'I' * len(values), *offsets) + strings)

    def node(kind, payload):
        return chunk(kind, struct.pack('<II', 1, missing), payload)

    def attribute(ns, name, value):
        raw = index(value) if isinstance(value, str) else missing
        data_type = 3 if isinstance(value, str) else 0x10
        return struct.pack('<IIIHBBI', index(ns), index(name), raw, 8, 0, data_type,
                           index(value) if isinstance(value, str) else value)

    def start(name, attrs):
        return node(0x102, struct.pack('<IIHHHHHH', missing, index(name), 20, 20, len(attrs), 0, 0, 0)
                    + b''.join(attrs))

    def end(name):
        return node(0x103, struct.pack('<II', missing, index(name)))

    ns = struct.pack('<II', index('android'), index(namespace))
    attrs = [attribute(None, 'package', PACKAGE), attribute(namespace, 'versionCode', 7)]
    if version_name:
        attrs.append(attribute(namespace, 'versionName', VERSION))
    return chunk(3, b'', pool + node(0x100, ns) + start('manifest', attrs)
                 + start('application', [attribute(namespace, 'label', title)])
                 + end('application') + end('manifest') + node(0x101, ns))


class CliTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='tvport-tests-')
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()

    def apk(self, entries, manifest=MANIFEST, name='test app.apk'):
        path = self.root / name
        with zipfile.ZipFile(path, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
            if manifest is not None:
                archive.writestr('AndroidManifest.xml', manifest)
            with warnings.catch_warnings():
                warnings.simplefilter('ignore', UserWarning)
                for entry_name, value in entries:
                    archive.writestr(entry_name, value)
        return path

    def web(self, root='assets/www', page=PAGE, script=SCRIPT, main='index.html', extra=(), manifest=MANIFEST):
        return self.apk([(f'{root}/{main}', page), (f'{root}/js/site.js', script),
                         (f'{root}/icon.png', PNG), ('classes.dex', b'dex\n'),
                         ('lib/x86/libexample.so', b'synthetic'), *extra], manifest)

    def cli(self, *args, code=0, json_error=False):
        result = subprocess.run(['java', '-jar', str(JAR), *map(str, args)], cwd=self.root,
                                capture_output=True, encoding='utf-8', timeout=60, check=False)
        self.assertEqual(result.returncode, code, result.stderr + result.stdout)
        if code:
            self.assertEqual(result.stdout.strip(), '')
            self.assertTrue(result.stderr.strip())
            if json_error:
                error = json.loads(result.stderr)
                self.assertEqual(set(error), {'error'})
                self.assertTrue(error['error'])
        else:
            self.assertEqual(result.stderr.strip(), '')
            self.assertTrue(result.stdout.strip())
        return result.stdout.strip()

    def inspect(self, apk, *options, mode='Web', version=VERSION, title=TITLE):
        data = json.loads(self.cli('inspect', apk, *options, '--json'))
        self.assertEqual(set(data), ANALYSIS_KEYS)
        self.assertEqual(data['packageName'], PACKAGE)
        self.assertEqual(data['version'], version)
        self.assertEqual(data['title'], title)
        self.assertEqual(data['mode'], mode)
        self.assertTrue(data['appId'])
        self.assertTrue(data['details'])
        return data

    def read_ar(self, data):
        self.assertEqual(data[:8], b'!<arch>\n')
        position, members = 8, {}
        while position < len(data):
            header = data[position:position + 60]
            self.assertEqual(len(header), 60)
            self.assertEqual(header[58:], b'`\n')
            name = header[:16].decode('ascii').strip().rstrip('/')
            size = int(header[48:58])
            self.assertGreaterEqual(size, 0)
            position += 60
            self.assertLessEqual(position + size, len(data))
            self.assertNotIn(name, members)
            members[name] = data[position:position + size]
            position += size
            if size % 2:
                self.assertEqual(data[position:position + 1], b'\n')
                position += 1
        self.assertEqual(position, len(data))
        return members

    def read_tar(self, data):
        files = {}
        with tarfile.open(fileobj=io.BytesIO(data), mode='r:gz') as archive:
            for member in archive:
                self.assertFalse(member.name.startswith('/'))
                self.assertNotIn('..', member.name.split('/'))
                self.assertNotIn('\\', member.name)
                self.assertNotIn(':', member.name)
                if member.isdir():
                    continue
                self.assertTrue(member.isfile(), member.name)
                name = member.name.removeprefix('./')
                self.assertNotIn(name, files)
                files[name] = archive.extractfile(member).read()
        return files

    def assert_png(self, data):
        self.assertEqual(data[:8], b'\x89PNG\r\n\x1a\n')
        pos, types, idat = 8, [], bytearray()
        while pos < len(data):
            size, kind = struct.unpack_from('>I4s', data, pos)
            content = data[pos + 8:pos + 8 + size]
            self.assertEqual(len(content), size)
            crc, = struct.unpack_from('>I', data, pos + 8 + size)
            self.assertEqual(zlib.crc32(kind + content), crc)
            types.append(kind)
            if kind == b'IHDR':
                width, height = struct.unpack_from('>II', content)
                self.assertGreater(width, 0)
                self.assertGreater(height, 0)
            if kind == b'IDAT':
                idat.extend(content)
            pos += 12 + size
        self.assertEqual(pos, len(data))
        self.assertEqual(types[0], b'IHDR')
        self.assertEqual(types[-1], b'IEND')
        self.assertTrue(zlib.decompress(idat))

    def check_package(self, path, output, analysis):
        path = Path(path).resolve()
        self.assertEqual(path.parent, output.resolve())
        self.assertEqual(path.suffix, '.ipk')
        members = self.read_ar(path.read_bytes())
        self.assertEqual(set(members), {'debian-binary', 'control.tar.gz', 'data.tar.gz'})
        self.assertEqual(members['debian-binary'], b'2.0\n')
        control = self.read_tar(members['control.tar.gz'])['control'].decode()
        fields = dict(line.split(': ', 1) for line in control.splitlines() if ': ' in line)
        self.assertEqual(fields['Package'], analysis['appId'])
        self.assertEqual(fields['Version'], analysis['version'])
        self.assertEqual(fields['Architecture'], 'all')
        files = self.read_tar(members['data.tar.gz'])
        prefix = f"usr/palm/applications/{analysis['appId']}/"
        package_prefix = f"usr/palm/packages/{analysis['appId']}/"
        app = json.loads(files[prefix + 'appinfo.json'])
        for key, expected in [('id', analysis['appId']), ('version', analysis['version']),
                              ('title', analysis['title']), ('type', 'web')]:
            self.assertEqual(app[key], expected)
        info = json.loads(files[package_prefix + 'packageinfo.json'])
        self.assertEqual(info['id'], analysis['appId'])
        self.assertEqual(info['version'], analysis['version'])
        self.assertTrue(files[prefix + app['main']])
        self.assert_png(files[prefix + app['icon']])
        if 'largeIcon' in app:
            self.assert_png(files[prefix + app['largeIcon']])
        self.assertFalse(any(name.lower().endswith(('.dex', '.so', '.apk', 'androidmanifest.xml')) for name in files))
        self.assertTrue(all(name.startswith((prefix, package_prefix)) for name in files))
        return app, {name[len(prefix):]: data for name, data in files.items() if name.startswith(prefix)}

    def convert(self, apk, *options, output=None, flag='-o', mode='Web'):
        analysis = self.inspect(apk, *options, mode=mode)
        output = output or self.root / 'package output'
        result = json.loads(self.cli('convert', apk, *options, flag, output, '--json'))
        self.assertEqual(set(result), ANALYSIS_KEYS | {'outputPath'})
        self.assertEqual({key: result[key] for key in ANALYSIS_KEYS}, analysis)
        return self.check_package(result['outputPath'], output, analysis)

    def unsupported(self, apk):
        self.inspect(apk, mode='Unsupported')
        output = self.root / 'unsupported output'
        self.cli('convert', apk, '-o', output, '--json', code=3, json_error=True)
        self.assertFalse(list(output.rglob('*')))

    def test_version(self):
        self.assertIn('2.0.0', self.cli('--version'))

    def test_help(self):
        text = self.cli('--help')
        for token in ('inspect', 'convert', '--json', '--web-root', '--adapter', '--output'):
            self.assertIn(token, text)
        self.assertIn('Exit codes', text)

    def test_inspect_text(self):
        text = self.cli('inspect', self.web())
        for token in (PACKAGE, VERSION, TITLE, 'Web'):
            self.assertIn(token, text)

    def test_inspect_text_manifest(self):
        self.assertEqual(self.inspect(self.web())['appId'], APP_ID)

    def test_binary_manifest_utf8(self):
        title = 'Example ' + '\u00e9' * 130
        self.inspect(self.web(manifest=binary_manifest(True, title)), title=title)

    def test_binary_manifest_utf16(self):
        title = 'Example \u00e9 \U0001f600'
        self.inspect(self.web(manifest=binary_manifest(False, title)), title=title)

    def test_binary_manifest_typed_version_code(self):
        self.inspect(self.web(manifest=binary_manifest(True, version_name=False)), version='7')

    def test_supported_web_roots(self):
        for root in ('assets/www', 'assets/public', 'assets', 'assets/web', 'assets/dist',
                     'assets/wwwroot', 'assets/app'):
            with self.subTest(root=root):
                app, files = self.convert(self.web(root))
                self.assertIn(BODY, files[app['main']].decode())
                self.assertEqual(files['js/site.js'].decode(), SCRIPT)

    def test_remote_control_script(self):
        app, files = self.convert(self.web())
        self.assertRegex(files[app['main']].decode(), r'(?s)<head[^>]*>.*keydown.*</head>')

    def test_htm_entry_point(self):
        for root in ('assets/www', 'assets'):
            with self.subTest(root=root):
                app, files = self.convert(self.web(root, main='index.htm'))
                self.assertEqual(app['main'], 'index.htm')
                self.assertIn(BODY, files[app['main']].decode())

    def test_help_page_is_not_detected(self):
        self.unsupported(self.web('assets/help'))

    def test_root_relative_base(self):
        app, files = self.convert(self.web(page='<html><head><base href="/"></head><body></body></html>'))
        self.assertIn('<base href="./">', files[app['main']].decode())

    def test_local_absolute_urls(self):
        page = '<html><body><script src="/js/site.js?v=1#test"></script><img src="/icon.png"></body></html>'
        app, files = self.convert(self.web(page=page))
        self.assertIn('src="js/site.js?v=1#test"', files[app['main']].decode())
        self.assertIn('src="icon.png"', files[app['main']].decode())

    def test_external_and_relative_urls_survive(self):
        urls = ('js/site.js', 'https://example.test/remote.js', '//example.test/script.js')
        page = '<html>' + ''.join(f'<script src="{url}"></script>' for url in urls) + '</html>'
        app, files = self.convert(self.web(page=page))
        for url in urls:
            self.assertIn(f'src="{url}"', files[app['main']].decode())

    def test_android_asset_urls(self):
        page = '<html><head><base href="file:///android_asset/www/"></head><body><img src="file:///android_asset/www/icon.png"></body></html>'
        app, files = self.convert(self.web(page=page))
        text = files[app['main']].decode()
        self.assertIn('<base href="./">', text)
        self.assertIn('src="icon.png"', text)

    def test_nested_android_stylesheet(self):
        css = "body { background-image: url('file:///android_asset/www/icon.png?v=1'); }"
        _, files = self.convert(self.web(extra=[('assets/www/css/site.css', css)]))
        self.assertIn("url('../icon.png?v=1')", files['css/site.css'].decode())

    def test_required_android_bridge(self):
        self.unsupported(self.web(script="AndroidBridge.copy('sample');"))

    def test_optional_clipboard_bridge(self):
        script = '''if (window.AndroidBridge) { try { AndroidBridge.copy(lastResult); } catch (e) {} return; }
        try { navigator.clipboard.writeText(lastResult); } catch (e) {}'''
        page = '<html><body><script>function copy() {' + script + '}</script></body></html>'
        app, files = self.convert(self.web(page=page))
        self.assertIn('navigator.clipboard.writeText(lastResult)', files[app['main']].decode())

    def test_root_local_backend(self):
        self.unsupported(self.web(script="fetch('/api/items').then(response => response.json());"))

    def test_external_api(self):
        script = "fetch('https://example.test/api/items').then(response => response.json());"
        _, files = self.convert(self.web(script=script))
        self.assertEqual(files['js/site.js'].decode(), script)

    def test_missing_local_absolute_script(self):
        self.unsupported(self.web(page='<html><script src="/absent.js"></script></html>'))

    def test_required_android_bridge_in_module(self):
        page = '<html><script type="module" src="main.mjs"></script></html>'
        self.unsupported(self.web(page=page, extra=[('assets/www/main.mjs', 'AndroidBridge.copy("sample");')]))

    def test_missing_dot_relative_script(self):
        self.unsupported(self.web(page='<html><script src="./app.js"></script></html>'))

    def test_missing_android_asset_script(self):
        page = '<html><script src="file:///android_asset/www/app.js"></script></html>'
        self.unsupported(self.web(page=page))

    def test_relative_module_with_query_and_fragment(self):
        source = './main.mjs?v=1#test'
        page = f'<html><script type="module" src="{source}"></script></html>'
        module = 'export const value = 42;'
        app, files = self.convert(self.web(page=page, extra=[('assets/www/main.mjs', module)]))
        self.assertIn(f'src="{source}"', files[app['main']].decode())
        self.assertEqual(files['main.mjs'].decode(), module)

    def test_relative_script_resolves_against_base(self):
        page = '<html><head><base href="./js/"><script src="site.js"></script></head></html>'
        app, files = self.convert(self.web(page=page))
        text = files[app['main']].decode()
        self.assertIn('<base href="./js/">', text)
        self.assertIn('src="site.js"', text)
        self.assertEqual(files['js/site.js'].decode(), SCRIPT)

    def test_missing_script_relative_to_base(self):
        page = '<html><head><base href="./missing/"><script src="site.js"></script></head></html>'
        self.unsupported(self.web(page=page))

    def test_nested_page_root_base_resolves_to_package_root(self):
        page = '<html><head><base href="/"><script src="js/site.js"></script></head></html>'
        _, files = self.convert(self.web(extra=[('assets/www/pages/about.html', page)]))
        text = files['pages/about.html'].decode()
        self.assertIn('<base href="../">', text)
        self.assertIn('src="js/site.js"', text)
        self.assertEqual(files['js/site.js'].decode(), SCRIPT)

    def test_external_script_schemes_are_preserved(self):
        sources = ('https://example.org/main.js', 'data:text/javascript,void(0)', '//example.org/main.js')
        page = '<html>' + ''.join(f'<script src="{source}"></script>' for source in sources) + '</html>'
        app, files = self.convert(self.web(page=page))
        text = files[app['main']].decode()
        for source in sources:
            with self.subTest(source=source):
                self.assertIn(f'src="{source}"', text)

    def test_remote_control_script_ignores_head_in_javascript_string(self):
        inline = '<script>window.markup = "<head>";</script>'
        page = '<!doctype html><html><body>' + inline + '</body></html>'
        app, files = self.convert(self.web(page=page))
        text = files[app['main']].decode()
        self.assertIn(inline, text)
        self.assertRegex(text, r'(?s)<html>\s*<head>.*keydown.*</head>\s*<body>')

    def test_remote_control_script_ignores_head_in_comment(self):
        comment = '<!-- <head> placeholder -->'
        page = '<!doctype html>' + comment + '<html><head></head><body></body></html>'
        app, files = self.convert(self.web(page=page))
        text = files[app['main']].decode()
        self.assertIn(comment, text)
        self.assertRegex(text, r'(?s)<html>\s*<head>.*keydown.*</head>')

    def test_native_apk(self):
        self.unsupported(self.apk([('classes.dex', b'dex\n')]))

    def test_custom_web_root(self):
        apk = self.web('assets/custom')
        self.inspect(apk, mode='Unsupported')
        app, files = self.convert(apk, '--web-root', 'assets/custom')
        self.assertIn(BODY, files[app['main']].decode())

    def test_invalid_web_root(self):
        apk = self.web('assets/custom')
        for root in ('assets/../assets/custom', 'assets/missing', 'res'):
            with self.subTest(root=root):
                self.cli('inspect', apk, '--web-root', root, '--json', code=1, json_error=True)

    def test_adapter_supplies_independent_web_application(self):
        apk = self.apk([('classes.dex', b'dex\n')])
        adapter = self.root / 'adapter files'
        adapter.mkdir()
        (adapter / 'index.html').write_text(PAGE, encoding='utf-8')
        (adapter / 'site.js').write_text(SCRIPT, encoding='utf-8')
        app, files = self.convert(apk, '--adapter', adapter, mode='Adapter')
        self.assertIn(BODY, files[app['main']].decode())
        self.assertEqual(files['site.js'].decode(), SCRIPT)

    def test_adapter_without_index_fails(self):
        apk = self.apk([])
        adapter = self.root / 'adapter'
        adapter.mkdir()
        self.cli('inspect', apk, '--adapter', adapter, '--json', code=1, json_error=True)

    def test_adapter_symlink_fails(self):
        apk = self.apk([])
        adapter = self.root / 'adapter'
        adapter.mkdir()
        (adapter / 'index.html').write_text(PAGE, encoding='utf-8')
        external = self.root / 'external.txt'
        external.write_text('outside', encoding='utf-8')
        try:
            (adapter / 'linked.txt').symlink_to(external)
        except (OSError, NotImplementedError):
            self.skipTest('Creating symlinks requires platform permission')
        self.cli('inspect', apk, '--adapter', adapter, '--json', code=1, json_error=True)

    def test_adapter_and_web_root_are_mutually_exclusive(self):
        self.cli('inspect', self.web(), '--adapter', self.root, '--web-root', 'assets/www', code=2)

    def test_rejects_missing_apk(self):
        self.cli('inspect', self.root / 'absent.apk', '--json', code=1, json_error=True)

    def test_rejects_invalid_zip(self):
        apk = self.root / 'broken.apk'
        apk.write_bytes(b'Not a ZIP archive')
        self.cli('inspect', apk, code=1)

    def test_rejects_missing_manifest(self):
        self.cli('inspect', self.apk([], None), '--json', code=1, json_error=True)

    def test_rejects_malformed_binary_manifest(self):
        self.cli('inspect', self.apk([], binary_manifest(True)[:-1]), '--json', code=1, json_error=True)

    def test_rejects_xml_external_entities(self):
        manifest = '<!DOCTYPE manifest [<!ENTITY x SYSTEM "file:///does-not-exist">]>' + MANIFEST.split('?>', 1)[1]
        self.cli('inspect', self.apk([], manifest), '--json', code=1, json_error=True)

    def test_rejects_archive_path_traversal(self):
        self.cli('inspect', self.web(extra=[('assets/../escaped.txt', 'bad')]), '--json', code=1, json_error=True)

    def test_rejects_duplicate_zip_paths(self):
        self.cli('inspect', self.web(extra=[('assets/www/icon.png', PNG)]), '--json', code=1, json_error=True)

    def test_default_output_is_beside_input(self):
        apk = self.web()
        result = json.loads(self.cli('convert', apk.name, '--json'))
        self.check_package(result['outputPath'], apk.parent, self.inspect(apk))

    def test_long_output_option(self):
        self.convert(self.web(), flag='--output')

    def test_text_conversion_path(self):
        apk = self.web()
        path = self.cli('convert', apk, '-o', self.root)
        self.check_package(path, self.root, self.inspect(apk))

    def test_legacy_convert_command(self):
        apk = self.web()
        output = self.root / 'legacy output'
        self.cli('--convert', apk, output)
        paths = list(output.glob('*.ipk'))
        self.assertEqual(len(paths), 1)
        self.check_package(paths[0], output, self.inspect(apk))

    def test_repeat_conversion_keeps_valid_package(self):
        apk = self.web()
        self.convert(apk)
        self.convert(apk)
        self.assertTrue(list((self.root / 'package output').glob('*.ipk')))
        self.assertFalse(list((self.root / 'package output').glob('*.tmp')))

    def test_invalid_usage(self):
        self.cli('not-a-command', code=2)

    def test_invalid_usage_as_json(self):
        self.cli('inspect', '--json', code=2, json_error=True)

    def test_output_option_requires_value(self):
        self.cli('convert', self.web(), '--output', code=2)

    def test_output_file_is_preserved(self):
        output = self.root / 'existing file'
        output.write_text('keep', encoding='utf-8')
        self.cli('convert', self.web(), '--output', output, '--json', code=1, json_error=True)
        self.assertEqual(output.read_text(encoding='utf-8'), 'keep')


if __name__ == '__main__':
    unittest.main(verbosity=2)
