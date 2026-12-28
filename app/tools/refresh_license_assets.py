# SPDX-License-Identifier: GPL-3.0-only
"""Refresh offline attribution from exact resolved inputs, without downloading code.

Run :app:writeDebugLicenseInventory first. Original archive notices are preserved,
including nested classes.jar notices. POM metadata is copied verbatim where present;
absence of a bundled notice is stated, never filled with guessed copyright.
"""
from pathlib import Path
import hashlib
import io
import re
import shutil
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[2]
ASSETS = ROOT / 'app/src/main/assets/licenses'
INPUTS = ROOT / 'app/build/reports/licenses/debug-runtime-inputs.tsv'
ASSETS.mkdir(parents=True, exist_ok=True)
notice = []
index = [
    'Shutter-Down — offline open-source notices',
    'Own source: GPL-3.0-only. LICENSE-GPL-3.0.txt is the official complete text.',
    'Third-party components retain their own licenses; they are not relicensed GPL.',
    'This inventory is debugRuntimeClasspath, not every unused catalog candidate.',
    'No claim is made that a production release or complete corresponding source distribution exists.',
    'Artifact SHA-256 below fixes exact binary inputs. Source/POM URLs and metadata follow.',
    'Original bundled notices are in ORIGINAL-NOTICES.txt, unedited between separators.',
    'Apache components without bundled text use the official Apache-2.0.txt included here.',
    'Copyright is copied only when upstream supplies it; none is invented.',
    '',
]
namespace = {'m': 'http://maven.apache.org/POM/4.0.0'}

def archive_notices(data, prefix=''):
    found = []
    with zipfile.ZipFile(data) as archive:
        for name in sorted(archive.namelist()):
            if name.endswith('/'):
                continue
            if not name.endswith('.class') and re.search(r'(^|/)(license|licence|notice|copying|copyright)([._-].*)?$', name, re.I):
                found.append((prefix + name, archive.read(name).decode('utf-8', errors='replace')))
            elif name == 'classes.jar':
                found.extend(archive_notices(io.BytesIO(archive.read(name)), prefix + name + '!/'))
    return found

seen = set()
for line in INPUTS.read_text().splitlines():
    coords, path_text = line.split('\t', 1)
    if coords in seen:
        continue
    seen.add(coords)
    artifact = Path(path_text)
    group, name, version = coords.split(':')
    google = group.startswith('androidx.')
    base = 'https://dl.google.com/dl/android/maven2/' if google else 'https://repo.maven.apache.org/maven2/'
    base += group.replace('.', '/') + '/' + name + '/' + version + '/' + name + '-' + version
    index += [coords, '  Binary SHA-256: ' + hashlib.sha256(artifact.read_bytes()).hexdigest(), '  POM: ' + base + '.pom', '  Sources: ' + base + '-sources.jar']
    poms = sorted(artifact.parent.parent.glob('*/*.pom'))
    if poms:
        pom_text = poms[0].read_text()
        xml = ET.fromstring(pom_text)
        # Some published POMs (notably BC) omit the Maven XML namespace.
        pom_namespace = namespace if xml.tag.startswith('{') else {}
        for xpath in ('m:name', 'm:url', 'm:scm/m:url', 'm:licenses/m:license/m:name', 'm:licenses/m:license/m:url', 'm:developers/m:developer/m:name', 'm:developers/m:developer/m:organization'):
            for element in xml.findall(xpath if pom_namespace else xpath.replace('m:', ''), pom_namespace):
                if element.text:
                    index.append('  ' + xpath.replace('m:', '') + ': ' + element.text.strip())
        notice += ['\n===== ' + coords + ' :: original published POM =====\n', pom_text]
        # Deliberately narrow, fixed-version inheritance evidence; not a recursive resolver.
        if coords == 'com.google.guava:listenablefuture:1.0':
            expected_parent = ('com.google.guava', 'guava-parent', '26.0-android')
            actual_parent = tuple(xml.findtext('m:parent/m:' + field, namespaces=namespace) for field in ('groupId', 'artifactId', 'version'))
            if actual_parent != expected_parent:
                raise RuntimeError('Unexpected listenablefuture parent: ' + str(actual_parent))
            parent_file = ROOT / 'third_party/licenses/guava-parent-26.0-android.pom'
            parent_text = parent_file.read_text()
            parent_xml = ET.fromstring(parent_text)
            parent_url = 'https://repo.maven.apache.org/maven2/com/google/guava/guava-parent/26.0-android/guava-parent-26.0-android.pom'
            index += ['  Inherited license: Apache-2.0', '  Exact parent: com.google.guava:guava-parent:26.0-android', '  Parent POM: ' + parent_url, '  Parent POM SHA-256: ' + hashlib.sha256(parent_file.read_bytes()).hexdigest()]
            for field in ('m:name', 'm:url'):
                for element in parent_xml.findall('m:licenses/m:license/' + field, namespace):
                    if element.text:
                        index.append('  Inherited licenses/license/' + field.replace('m:', '') + ': ' + element.text.strip())
            notice += ['\n===== ' + coords + ' :: original exact parent POM, com.google.guava:guava-parent:26.0-android =====\n', parent_text]
    else:
        raise RuntimeError('Resolved artifact has no cached original POM: ' + coords)
    texts = archive_notices(artifact)
    if texts:
        for name_in_archive, text in texts:
            index.append('  Bundled original: ' + name_in_archive)
            notice += ['\n===== ' + coords + ' :: ' + name_in_archive + ' =====\n', text]
    else:
        index.append('  No LICENSE/NOTICE file in published binary; see declared POM license and upstream source.')
    index.append('')

shutil.copyfile(ROOT / 'LICENSE', ASSETS / 'LICENSE-GPL-3.0.txt')
shutil.copyfile(ROOT / 'third_party/licenses/Apache-2.0.txt', ASSETS / 'Apache-2.0.txt')
# Fixed-version originals supplement binaries whose archives omit their license.
supplements = [
    ('MBassador-1.3.2-MIT.txt', 'MBassador-1.3.2-MIT.txt', 'https://raw.githubusercontent.com/bennidi/mbassador/60c153fb72868fc31e535852cf0c420022d26c2b/LICENSE'),
    ('bcprov-jdk18on-1.85.2-sources-org_bouncycastle_LICENSE.java', 'BouncyCastle-1.85.2-LICENSE-source.txt', 'https://repo.maven.apache.org/maven2/org/bouncycastle/bcprov-jdk18on/1.85.2/bcprov-jdk18on-1.85.2-sources.jar!/org/bouncycastle/LICENSE.java'),
]
index += ['Fixed-version upstream supplements (verbatim originals, no implementation reused):']
for source_name, asset_name, source_url in supplements:
    original = ROOT / 'third_party/licenses' / source_name
    shutil.copyfile(original, ASSETS / asset_name)
    index += [asset_name, '  Source: ' + source_url, '  SHA-256: ' + hashlib.sha256(original.read_bytes()).hexdigest()]
(ASSETS / 'INDEX.txt').write_text('\n'.join(index) + '\n')
(ASSETS / 'ORIGINAL-NOTICES.txt').write_text('\n'.join(notice) + '\n')
print(f'Preserved {len(seen)} resolved components and original POM/archive notices in {ASSETS}')
