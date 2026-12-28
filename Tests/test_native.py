import hashlib
import io
import json
import re
import shutil
import struct
import subprocess
import tarfile
import tempfile
import unittest
import zipfile
import zlib
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urlsplit

JAR = Path(__file__).resolve().parents[1] / 'build' / 'tvport.jar'
ACTIVITY = 'Landroid/app/Activity;'
CONTEXT = 'Landroid/content/Context;'
BUNDLE = 'Landroid/os/Bundle;'
VIEW = 'Landroid/view/View;'
CLICK = 'Landroid/view/View$OnClickListener;'
BUTTON = 'Landroid/widget/Button;'
TEXT_VIEW = 'Landroid/widget/TextView;'
CHAR_SEQUENCE = 'Ljava/lang/CharSequence;'
INTEGER = 'Ljava/lang/Integer;'
STRING = 'Ljava/lang/String;'
VIDEO = 'Landroid/widget/VideoView;'
URI = 'Landroid/net/Uri;'
LAYOUT_ID = 0x7f010000
RAW_ID = 0x7f010000


def uleb(value):
    encoded = bytearray()
    while value >= 128:
        encoded.append((value & 127) | 128)
        value >>= 7
    encoded.append(value)
    return bytes(encoded)


def pack_words(*words):
    return struct.pack('<' + 'H' * len(words), *words)


def build_dex(package, activity_name, clickable=False, unsupported=False, arithmetic=False,
              video_uri=None, xml_click=False, lifecycle_start=False):
    """Assemble a DEX 035 with sorted ID tables, code items, a map, and checksums.

    Equivalent Java for the clickable activity:
        public void onCreate(Bundle state) {
            super.onCreate(state);
            Button button = new Button(this);
            button.setText("Press to change");
            setContentView(button);
            button.setOnClickListener(this);
        }
        public void onClick(View view) {
            ((Button) view).setText("Changed by click");
        }
    The second activity uses TextView and "Native message" with no listener.
    """
    owner = 'L' + package.replace('.', '/') + '/' + activity_name + ';'
    clickable = clickable or arithmetic
    widget = VIDEO if video_uri else BUTTON if clickable else TEXT_VIEW

    def method(declaring_class, name, *parameters):
        return declaring_class, name, ('V', parameters)

    constructor = method(owner, '<init>')
    create = method(owner, 'onCreate', BUNDLE)
    click = method(owner, 'handleClick' if xml_click else 'onClick', VIEW)
    super_constructor = method(ACTIVITY, '<init>')
    super_create = method(ACTIVITY, 'onCreate', BUNDLE)
    start = method(owner, 'onStart')
    super_start = method(ACTIVITY, 'onStart')
    widget_constructor = method(widget, '<init>', CONTEXT)
    set_text = method(TEXT_VIEW, 'setText', CHAR_SEQUENCE)
    set_content = method(ACTIVITY, 'setContentView', VIEW)
    set_listener = method(VIEW, 'setOnClickListener', CLICK)
    unknown_api = method(ACTIVITY, 'recreate')
    to_string = INTEGER, 'toString', (STRING, ('I',))
    parse_uri = URI, 'parse', (URI, (STRING,))
    set_video_uri = method(VIDEO, 'setVideoURI', URI)
    set_layout = method(ACTIVITY, 'setContentView', 'I')

    methods = {constructor, create, super_constructor, super_create,
               widget_constructor, set_text, set_content}
    if clickable:
        methods.update({click, set_listener})
    if video_uri:
        methods.update({parse_uri, set_video_uri})
    if xml_click:
        methods.update({click, set_layout})
    if unsupported:
        methods.add(unknown_api)
    if lifecycle_start:
        methods.update({start, super_start})
    if arithmetic:
        methods.add(to_string)
    protos = {m[2] for m in methods}
    types = {owner}
    strings = {'Press to change', 'Changed by click'} if clickable else {'Native message'}
    if video_uri:
        strings.add(video_uri)
    if xml_click:
        strings.add('Changed by click')
        types.add(BUTTON)
    for declaring_class, name, (returns, parameters) in methods:
        types.update((declaring_class, returns, *parameters))
        strings.add(name)

    def shorty(proto):
        return ''.join(t if len(t) == 1 else 'L' for t in (proto[0], *proto[1]))

    if arithmetic:
        strings.update(('count', 'Second click'))
    strings.update(shorty(p) for p in protos)
    strings.update(types)
    strings = sorted(strings)
    string_ids = {value: i for i, value in enumerate(strings)}
    types = sorted(types, key=string_ids.get)
    type_ids = {value: i for i, value in enumerate(types)}
    protos = sorted(protos, key=lambda p: (type_ids[p[0]], tuple(type_ids[t] for t in p[1])))
    proto_ids = {value: i for i, value in enumerate(protos)}
    methods = sorted(methods, key=lambda m: (type_ids[m[0]], string_ids[m[1]], proto_ids[m[2]]))
    method_ids = {value: i for i, value in enumerate(methods)}

    # Reserve header and ID sections first. Each data section is emitted once,
    # then referenced by its absolute offset from the ID tables/map.
    strings_off = 112
    types_off = strings_off + 4 * len(strings)
    protos_off = types_off + 4 * len(types)
    fields_off = protos_off + 12 * len(protos)
    methods_off = fields_off + (8 if arithmetic else 0)
    classes_off = methods_off + 8 * len(methods)
    data_off = classes_off + 32
    dex = bytearray(data_off)
    sections = [(0x0000, 1, 0), (0x0001, len(strings), strings_off),
                (0x0002, len(types), types_off), (0x0003, len(protos), protos_off),
                (0x0005, len(methods), methods_off), (0x0006, 1, classes_off)]
    if arithmetic:
        sections.insert(4, (0x0004, 1, fields_off))
        struct.pack_into('<HHI', dex, fields_off, type_ids[owner], type_ids['I'], string_ids['count'])

    def align():
        dex.extend(bytes(-len(dex) % 4))

    lists = sorted({p[1] for p in protos if p[1]} | ({(CLICK,)} if clickable else set()))
    if lists:
        sections.append((0x1001, len(lists), len(dex)))
    list_offsets = {}
    for items in lists:
        align()
        list_offsets[items] = len(dex)
        dex += struct.pack('<I', len(items)) + pack_words(*(type_ids[t] for t in items))
        align()

    sections.append((0x2002, len(strings), len(dex)))
    for i, string in enumerate(strings):
        struct.pack_into('<I', dex, strings_off + 4 * i, len(dex))
        dex += uleb(len(string)) + string.encode('ascii') + b'\0'
    for i, type_ in enumerate(types):
        struct.pack_into('<I', dex, types_off + 4 * i, string_ids[type_])
    for i, proto in enumerate(protos):
        struct.pack_into('<III', dex, protos_off + 12 * i, string_ids[shorty(proto)],
                         type_ids[proto[0]], list_offsets.get(proto[1], 0))
    for i, (declaring_class, name, proto) in enumerate(methods):
        struct.pack_into('<HHI', dex, methods_off + 8 * i, type_ids[declaring_class],
                         proto_ids[proto], string_ids[name])

    # invoke-kind format 35c, using registers C through G (at most two here).
    def invoke(opcode, target, *registers):
        c, d = (list(registers) + [0, 0])[:2]
        return [opcode | len(registers) << 12, method_ids[target], c | d << 4]

    def const_string(register, value):
        return [0x1a | register << 8, string_ids[value]]

    ctor = invoke(0x70, super_constructor, 0) + [0x0e]
    # v0 is the view, v1 the text, v2 = this, v3 = Bundle parameter.
    init = (invoke(0x6f, super_create, 2, 3)
            + [0x22, type_ids[widget]]
            + invoke(0x70, widget_constructor, 0, 2)
            + const_string(1, 'Press to change' if clickable else 'Native message')
            + invoke(0x6e, set_text, 0, 1)
            + invoke(0x6e, set_content, 2, 0))
    if video_uri:
        init = (invoke(0x6f, super_create, 2, 3)
                + [0x22, type_ids[widget]]
                + invoke(0x70, widget_constructor, 0, 2)
                + const_string(1, video_uri)
                + invoke(0x71, parse_uri, 1)
                + [0x010c]  # move-result-object v1
                + invoke(0x6e, set_video_uri, 0, 1)
                + invoke(0x6e, set_content, 2, 0))
    if xml_click:
        init = (invoke(0x6f, super_create, 2, 3)
                + [0x14, LAYOUT_ID & 0xFFFF, LAYOUT_ID >> 16]
                + invoke(0x6e, set_layout, 2, 0))
    if clickable:
        init += invoke(0x6e, set_listener, 0, 2)
    if unsupported:
        init += invoke(0x6e, unknown_api, 2)
    init += [0x0e]

    code = {constructor: (1, 1, 1, ctor), create: (4, 2, 2, init)}
    if lifecycle_start:
        # onCreate only delegates to Activity; onStart installs the view.
        code[create] = (2, 2, 2, invoke(0x6f, super_create, 0, 1) + [0x0e])
        code[start] = (3, 1, 2, invoke(0x6f, super_start, 2) + init[3:])
    if clickable or xml_click:
        # v0 holds the text, v1 = this, v2 = View parameter.
        on_click = ([0x021f, type_ids[BUTTON]]
                    + const_string(0, 'Changed by click')
                    + invoke(0x6e, set_text, 2, 0) + [0x0e])
        code[click] = (3, 2, 2, on_click)
    if arithmetic:
        # v0 = count, v1 = comparison constant, v2 = text, v3 = this,
        # v4 = clicked View. On the second click only, show "Second click".
        on_count = (
            [0x3052, 0,          # iget v0, v3, count:I
             0x00d8, 0x0100,     # add-int/lit8 v0, v0, 1
             0x3059, 0,          # iput v0, v3, count:I
             0x2112,             # const/4 v1, 2
             0x1033, 5]          # if-ne v0, v1, :normal (pc + 5)
            + const_string(2, 'Second click')
            + [0x0528]           # goto :display (pc + 5)
            + invoke(0x71, to_string, 0)
            + [0x020c]           # move-result-object v2
            + [0x041f, type_ids[BUTTON]]
            + invoke(0x6e, set_text, 4, 2)
            + [0x0e]
        )
        code[click] = (5, 2, 2, on_count)

    align()
    sections.append((0x2001, len(code), len(dex)))
    code_offsets = {}
    for m in sorted(code, key=method_ids.get):
        align()
        code_offsets[m] = len(dex)
        registers, incoming, outgoing, instructions = code[m]
        dex += struct.pack('<HHHHII', registers, incoming, outgoing, 0, 0, len(instructions))
        dex += pack_words(*instructions)

    class_data_off = len(dex)
    sections.append((0x2000, 1, class_data_off))
    virtual = sorted(set(code) - {constructor}, key=method_ids.get)
    dex += bytes([0, int(arithmetic), 1, len(virtual)])
    if arithmetic:
        dex += uleb(0) + uleb(2)  # private instance field count
    dex += uleb(method_ids[constructor]) + uleb(0x10001) + uleb(code_offsets[constructor])
    previous = 0
    for m in virtual:
        dex += uleb(method_ids[m] - previous) + uleb(1) + uleb(code_offsets[m])
        previous = method_ids[m]
    struct.pack_into('<8I', dex, classes_off, type_ids[owner], 1, type_ids[ACTIVITY],
                     list_offsets.get((CLICK,), 0), 0xFFFFFFFF, 0, class_data_off, 0)

    align()
    map_off = len(dex)
    sections.append((0x1000, 1, map_off))
    dex += struct.pack('<I', len(sections))
    for section_type, size, offset in sections:
        dex += struct.pack('<HHII', section_type, 0, size, offset)

    dex[:8] = b'dex\n035\0'
    struct.pack_into('<20I', dex, 32, len(dex), 112, 0x12345678, 0, 0, map_off,
                     len(strings), strings_off, len(types), types_off,
                     len(protos), protos_off, int(arithmetic), fields_off if arithmetic else 0,
                     len(methods), methods_off,
                     1, classes_off, len(dex) - data_off, data_off)
    dex[12:32] = hashlib.sha1(dex[32:]).digest()
    struct.pack_into('<I', dex, 8, zlib.adler32(dex[12:]))
    return bytes(dex)


def resource_table(package, type_name, key, asset):
    """Minimal resources.arsc with one default scalar file resource."""
    def chunk(kind, header, payload):
        return struct.pack('<HHI', kind, 8 + len(header), 8 + len(header) + len(payload)) + header + payload

    def pool(value):
        data = bytes([len(value), len(value)]) + value.encode('ascii') + b'\0'
        data += bytes(-len(data) % 4)
        return chunk(1, struct.pack('<5I', 1, 0, 0x100, 32, 0), struct.pack('<I', 0) + data)

    types, keys = pool(type_name), pool(key)
    config = struct.pack('<I', 64) + bytes(60)
    spec = chunk(0x0202, struct.pack('<BBHI', 1, 0, 0, 1), struct.pack('<I', 0))
    value = struct.pack('<HHIHBBI', 8, 0, 0, 8, 0, 3, 0)
    type_chunk = chunk(0x0201, struct.pack('<BBHII', 1, 0, 0, 1, 88) + config,
                       struct.pack('<I', 0) + value)
    name = package.encode('utf-16le').ljust(256, b'\0')
    header = struct.pack('<I', 0x7f) + name + struct.pack('<5I', 288, 1, 288 + len(types), 1, 0)
    package_chunk = chunk(0x0200, header, types + keys + spec + type_chunk)
    return chunk(2, struct.pack('<I', 1), pool(asset) + package_chunk)


def write_apk(path, package, activity, *, launcher=None, clickable=False, unsupported=False,
              corrupted=False, arithmetic=False, multidex=False, video_uri=None,
              xml_click=False, resources=(), lifecycle_start=False):
    dex = build_dex(package, activity, clickable, unsupported, arithmetic, video_uri, xml_click,
                    lifecycle_start)
    if corrupted:
        dex = dex[:-23]
    manifest = f'''<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="{package}" android:versionCode="1" android:versionName="1.0.0">
    <application android:label="Sample native">
        <activity android:name="{launcher or '.' + activity}" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>
    </application>
</manifest>'''
    with zipfile.ZipFile(path, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr('AndroidManifest.xml', manifest)
        if multidex:
            archive.writestr('classes.dex', build_dex(package, 'UnusedActivity'))
            archive.writestr('classes2.dex', dex)
        else:
            archive.writestr('classes.dex', dex)
        for entry, content in resources:
            archive.writestr(entry, content)
    return path


def read_files(ipk):
    ar = ipk.read_bytes()
    if ar[:8] != b'!<arch>\n':
        raise ValueError('Invalid IPK archive')
    offset = 8
    while offset < len(ar):
        header = ar[offset:offset + 60]
        name = header[:16].decode('ascii').strip().rstrip('/')
        size = int(header[48:58])
        payload = ar[offset + 60:offset + 60 + size]
        if name == 'data.tar.gz':
            with tarfile.open(fileobj=io.BytesIO(payload), mode='r:gz') as archive:
                return {member.name.removeprefix('./'): archive.extractfile(member).read()
                        for member in archive if member.isfile()}
        offset += 60 + size + size % 2
    raise ValueError('IPK is missing data.tar.gz')


class Scripts(HTMLParser):
    def __init__(self):
        super().__init__()
        self.local_scripts = []

    def handle_starttag(self, tag, attrs):
        source = dict(attrs).get('src')
        if tag == 'script' and source:
            self.local_scripts.append(source)


class NativeTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='tvport-native-')
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()

    def cli(self, *args):
        return subprocess.run(['java', '-jar', str(JAR), *map(str, args), '--json'],
                              cwd=self.root, capture_output=True, encoding='utf-8',
                              timeout=60, check=False)

    def success(self, *args):
        result = self.cli(*args)
        self.assertEqual(result.returncode, 0, result.stderr + result.stdout)
        self.assertEqual(result.stderr.strip(), '')
        return json.loads(result.stdout)

    def converted(self, apk, package, output):
        analysis = self.success('inspect', apk)
        self.assertEqual(analysis['mode'], 'Native', analysis)
        self.assertEqual(analysis['packageName'], package)
        result = self.success('convert', apk, '-o', output)
        self.assertEqual(result['mode'], 'Native')
        self.assertEqual(result['appId'], analysis['appId'])
        path = Path(result['outputPath'])
        self.assertEqual(path.parent.resolve(), output.resolve())
        self.assertEqual(path.suffix, '.ipk')
        files = read_files(path)
        prefix = f"usr/palm/applications/{analysis['appId']}/"
        app_files = {p.removeprefix(prefix): content for p, content in files.items()
                     if p.startswith(prefix)}
        self.assertIn('index.html', app_files)
        self.assertEqual(json.loads(app_files['appinfo.json'])['main'], 'index.html')
        self.assertFalse(any(p.lower().endswith(('.apk', '.dex')) for p in files))
        self.assertNotIn(apk.read_bytes(), app_files.values())
        html = app_files['index.html'].decode('utf-8')
        parser = Scripts()
        parser.feed(html)
        # A browser must be able to load every script from the generated package.
        for source in parser.local_scripts:
            uri = urlsplit(source)
            self.assertFalse(uri.scheme or uri.netloc, source)
            self.assertIn(uri.path.removeprefix('./'), app_files)
        self.assertTrue(parser.local_scripts or re.search(r'<script\b[^>]*>\s*\S', html, re.IGNORECASE))
        return analysis, app_files

    def test_clickable_native_activity_converts(self):
        package = 'org.example.counter'
        apk = write_apk(self.root / 'counter.apk', package, 'CounterActivity', clickable=True)
        self.converted(apk, package, self.root / 'output')

    def test_different_native_activity_converts(self):
        package = 'org.example.message'
        apk = write_apk(self.root / 'message.apk', package, 'MessageActivity')
        self.converted(apk, package, self.root / 'output')

    def test_multidex_counter_activity_converts(self):
        package = 'org.example.arithmetic'
        apk = write_apk(self.root / 'arithmetic.apk', package, 'ArithmeticActivity',
                        arithmetic=True, multidex=True)
        self.converted(apk, package, self.root / 'output')

    def browser(self):
        browser = next((path for name in ('google-chrome', 'google-chrome-stable',
                                         'chromium', 'chromium-browser', 'msedge')
                        if (path := shutil.which(name))), None)
        if browser is None:
            browser = next((str(path) for path in (
                Path('C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'),
                Path('C:/Program Files/Google/Chrome/Application/chrome.exe'),
                Path('C:/Program Files/Microsoft/Edge/Application/msedge.exe'),
            ) if path.is_file()), None)
        if browser is None:
            self.skipTest('Chromium or Edge is required for the native runtime smoke test')

        return browser

    def run_smoke(self, browser, activity, files, script):
        app = self.root / activity
        app.mkdir()
        for relative, content in files.items():
            target = app / relative
            self.assertTrue(target.resolve().is_relative_to(app))
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(content)
        page = app / 'index.html'
        html = page.read_text(encoding='utf-8')
        self.assertIn('</body>', html)
        page.write_text(html.replace('</body>', '<script src="smoke.js"></script></body>'),
                        encoding='utf-8')
        (app / 'smoke.js').write_text(script, encoding='utf-8')
        result = subprocess.run(
            [browser, '--headless', '--disable-gpu', '--no-first-run',
             '--no-default-browser-check', '--dump-dom',
             '--user-data-dir=' + str(self.root / ('profile-' + activity)),
             page.as_uri()],
            cwd=self.root, capture_output=True, encoding='utf-8',
            errors='replace', timeout=60, check=False)
        self.assertEqual(result.returncode, 0, result.stderr + result.stdout)
        self.assertIn('<output id="smoke-result">SMOKE_PASS</output>',
                      result.stdout, result.stderr + '\n' + result.stdout)


    def test_native_apps_run_in_chromium(self):
        browser = self.browser()
        scenarios = [
            ('org.example.counter', 'CounterActivity', {'clickable': True},
             ['Press to change', 'Changed by click']),
            ('org.example.message', 'MessageActivity', {}, ['Native message']),
            ('org.example.arithmetic', 'ArithmeticActivity', {'arithmetic': True, 'multidex': True},
             ['Press to change', '1', 'Second click', '3']),
        ]
        for package, activity, options, expected in scenarios:
            with self.subTest(activity=activity):
                apk = write_apk(self.root / (activity + '.apk'), package, activity, **options)
                _, files = self.converted(apk, package, self.root / 'output')
                script = f"""
(() => {{
    const expected = {json.dumps(expected)};
    const status = document.createElement('output');
    status.id = 'smoke-result';
    document.body.appendChild(status);
    try {{
        const target = document.querySelector(expected.length > 1 ? '#app button' : '#app');
        if (!target) throw new Error('Missing native view');
        for (let i = 0; i < expected.length; i++) {{
            if (i) target.click();
            if (target.textContent.trim() !== expected[i]) {{
                throw new Error('Expected ' + expected[i] + ', got ' + target.textContent);
            }}
            if (document.body.textContent.includes('Android runtime error:')) {{
                throw new Error('Android runtime error');
            }}
        }}
        status.textContent = 'SMOKE_PASS';
    }} catch (error) {{
        status.textContent = 'SMOKE_FAIL: ' + error.message;
    }}
}})();
"""
                self.run_smoke(browser, activity, files, script)

    def video_apk(self, name, uri, media_path='res/raw/clip.mp4', include_media=True):
        package = 'org.example.video'
        resources = [('resources.arsc', resource_table(package, 'raw', 'clip', media_path))]
        if include_media:
            resources.append((media_path, b'Synthetic media payload'))
        return write_apk(self.root / (name + '.apk'), package, 'VideoActivity',
                         video_uri=uri, resources=resources)

    def test_video_resource_is_copied_and_indexed(self):
        apk = self.video_apk('video', 'android.resource://org.example.video/raw/clip')
        _, files = self.converted(apk, 'org.example.video', self.root / 'output')
        path = f'media/{RAW_ID}.mp4'
        self.assertEqual(files[path], b'Synthetic media payload')
        self.assertIn(b"media-src 'self' https:", files['index.html'])
        self.assertIn(path.encode(), files['program.js'])
        self.assertIn(b'raw/clip', files['program.js'])

    def test_missing_video_resource_is_rejected(self):
        apk = self.video_apk('missing-video', 'android.resource://org.example.video/raw/clip',
                             include_media=False)
        self.rejected(apk)

    def test_unsafe_video_uris_are_rejected_by_runtime(self):
        browser = self.browser()
        for index, uri in enumerate((
                'file:///private/clip.mp4', 'http://example.org/clip.mp4',
                'https://user:password@example.org/clip.mp4',
                'android.resource://org.example.other/raw/clip',
                'android.resource://org.example.video/raw/../clip')):
            with self.subTest(uri=uri):
                name = f'unsafe-video-{index}'
                apk = self.video_apk(name, uri)
                _, files = self.converted(apk, 'org.example.video', self.root / 'output')
                self.run_smoke(browser, name, files, """
const status = document.createElement('output');
status.id = 'smoke-result';
const error = document.body.textContent.includes('Android runtime error:');
const source = document.querySelector('#app video[src]');
status.textContent = error && !source ? 'SMOKE_PASS' : 'SMOKE_FAIL';
document.body.appendChild(status);
""")

    def xml_click_apk(self, handler, *, width="match_parent", extra_attrs=""):
        layout = f"""<Button xmlns:android="http://schemas.android.com/apk/res/android"
android:layout_width="{width}" android:layout_height="wrap_content"
android:text="Press to change" android:onClick="{handler}" {extra_attrs}/>"""
        return self.xml_layout_apk(layout)

    def xml_layout_apk(self, layout):
        package = 'org.example.xmlclick'
        resource = resource_table(package, 'layout', 'main', 'res/layout/main.xml')
        return write_apk(self.root / 'xmlclick.apk', package, 'XmlClickActivity',
                         xml_click=True, resources=[('resources.arsc', resource),
                                                    ('res/layout/main.xml', layout)])

    def test_xml_onclick_invokes_public_activity_handler(self):
        browser = self.browser()
        apk = self.xml_click_apk('handleClick')
        _, files = self.converted(apk, 'org.example.xmlclick', self.root / 'output')
        self.run_smoke(browser, 'XmlClickActivity', files, """
const button = document.querySelector('#app button');
const initial = button && button.textContent.trim();
if (button) button.click();
const status = document.createElement('output');
status.id = 'smoke-result';
status.textContent = initial === 'Press to change' &&
    button.textContent.trim() === 'Changed by click' ? 'SMOKE_PASS' : 'SMOKE_FAIL';
document.body.appendChild(status);
""")

    def test_unknown_xml_onclick_is_rejected(self):
        self.rejected(self.xml_click_apk('absentHandler'))

    def test_unresolved_xml_width_resource_is_rejected(self):
        self.rejected(self.xml_click_apk('handleClick', width='@dimen/missing'))

    def test_unresolved_xml_relative_layout_anchor_is_rejected(self):
        self.rejected(self.xml_click_apk('handleClick', extra_attrs='android:layout_below="@id/missing"'))

    def test_unresolved_xml_style_is_rejected(self):
        self.rejected(self.xml_click_apk('handleClick', extra_attrs='style="@style/Foo"'))

    def test_xml_enabled_false_disables_button(self):
        browser = self.browser()
        apk = self.xml_click_apk('handleClick', extra_attrs='android:enabled="false"')
        _, files = self.converted(apk, 'org.example.xmlclick', self.root / 'output')
        self.run_smoke(browser, 'DisabledXmlButton', files, """
const button = document.querySelector('#app button');
if (button) button.click();
const status = document.createElement('output');
status.id = 'smoke-result';
status.textContent = button && button.disabled &&
    button.textContent.trim() === 'Press to change' ? 'SMOKE_PASS' : 'SMOKE_FAIL';
document.body.appendChild(status);
""")

    def test_onstart_can_install_native_view(self):
        browser = self.browser()
        package = 'org.example.lifecycle'
        apk = write_apk(self.root / 'lifecycle.apk', package, 'LifecycleActivity',
                        lifecycle_start=True)
        _, files = self.converted(apk, package, self.root / 'output')
        self.run_smoke(browser, 'LifecycleActivity', files, """
const mount = document.querySelector('#app');
const status = document.createElement('output');
status.id = 'smoke-result';
status.textContent = mount && mount.textContent.trim() === 'Native message' &&
    !document.body.textContent.includes('Android runtime error:') ? 'SMOKE_PASS' : 'SMOKE_FAIL';
document.body.appendChild(status);
""")

    def test_xml_layout_at_view_limit_is_rejected(self):
        layout = ('<FrameLayout xmlns:android="http://schemas.android.com/apk/res/android">'
                  + '<TextView/>' * 1023 + '</FrameLayout>')
        self.rejected(self.xml_layout_apk(layout), 'view or nesting limit')

    def test_xml_layout_at_nesting_limit_is_rejected(self):
        layout = ('<FrameLayout xmlns:android="http://schemas.android.com/apk/res/android">'
                  + '<FrameLayout>' * 63 + '</FrameLayout>' * 64)
        self.rejected(self.xml_layout_apk(layout), 'view or nesting limit')

    def test_xml_layout_text_over_limit_is_rejected(self):
        layout = ('<TextView xmlns:android="http://schemas.android.com/apk/res/android" android:text="'
                  + 'x' * 65537 + '"/>')
        self.rejected(self.xml_layout_apk(layout), 'text exceeds the TV runtime limit')

    def rejected(self, apk, expected_error=None):
        result = self.cli('inspect', apk)
        if result.returncode == 0:
            analysis = json.loads(result.stdout)
            self.assertEqual(analysis['mode'], 'Unsupported', result.stdout)
            if expected_error:
                self.assertIn(expected_error, analysis['details'])
        else:
            self.assertIn(result.returncode, (1, 3))
            self.assertTrue(json.loads(result.stderr)['error'])
            if expected_error:
                self.assertIn(expected_error, json.loads(result.stderr)['error'])
        output = self.root / 'output'
        result = self.cli('convert', apk, '-o', output)
        self.assertIn(result.returncode, (1, 3), result.stderr + result.stdout)
        self.assertEqual(result.stdout.strip(), '')
        self.assertTrue(json.loads(result.stderr)['error'])
        if expected_error:
            self.assertIn(expected_error, json.loads(result.stderr)['error'])
        self.assertEqual(list(output.glob('*.ipk')), [])

    def test_launcher_class_missing_from_dex_is_rejected(self):
        apk = write_apk(self.root / 'missing.apk', 'org.example.message', 'MessageActivity',
                        launcher='.AbsentActivity')
        self.rejected(apk)

    def test_unsupported_required_android_api_is_rejected(self):
        apk = write_apk(self.root / 'unsupported.apk', 'org.example.message', 'MessageActivity',
                        unsupported=True)
        self.rejected(apk)

    def test_truncated_dex_is_rejected(self):
        apk = write_apk(self.root / 'corrupted.apk', 'org.example.message', 'MessageActivity',
                        corrupted=True)
        self.rejected(apk)


if __name__ == '__main__':
    unittest.main()
