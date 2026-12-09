#!/usr/bin/env python3
"""Source checks only: does not build, generate AIDL, compile policy or contact a device."""
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[5]
AVIUM = ROOT / 'vendor/avium'
MANAGER = AVIUM / 'services/mountmanager'
for xml in MANAGER.rglob('*.xml'):
    ET.parse(xml)

api = (MANAGER / 'aidl/org/avium/mountmanager/IMountManager.aidl').read_text()
service = (MANAGER / 'service/src/org/avium/mountmanager/MountManagerService.java').read_text()
methods = re.findall(r'\b(?:void|String|ServiceState|MountRule\[\]|AppEntry\[\])\s+(\w+)\(', api)
for method in methods:
    assert re.search(r'public\s+\S+\s+' + method + r'\(', service), method

for daemon, interface, implementation in [
    ('mountns', 'IMountNamespaceService', 'MountNamespaceService'),
    ('blockd', 'IBlockService', 'BlockService'),
]:
    directory = AVIUM / 'utils' / daemon
    aidl = (directory / f'aidl/org/avium/{daemon}/{interface}.aidl').read_text()
    header = (directory / f'{implementation}.h').read_text()
    cpp = (directory / f'{implementation}.cpp').read_text()
    names = re.findall(r'\b(?:void|long|int|String|ProcessInfo\[\]|ResourceInfo\[\])\s+(\w+)\(', aidl)
    for name in names:
        assert name + '(' in header and implementation + '::' + name + '(' in cpp, name
    for source in re.findall(r'"([^"*]+\.(?:cpp|rc))"', (directory / 'Android.bp').read_text()):
        assert (directory / source).is_file(), source
    for source in directory.rglob('*.cpp'):
        for include in re.findall(r'#include "([^"]+)"', source.read_text()):
            assert (source.parent / include).is_file(), (source, include)

ui = (MANAGER / 'app/src/org/avium/mountmanager/ui/MainActivity.java').read_text()
assert 'org.avium.blockd' not in ui and 'org.avium.mountns' not in ui
assert 'Runtime.getRuntime' not in ui and 'ProcessBuilder' not in ui
assert 'IMountManager.Stub.asInterface' in ui
assert 'IMountNamespaceService.Stub.asInterface' in service
assert 'IBlockService.Stub.asInterface' in service
prepare = service[service.index('private String prepareBlock'):service.index('private void releaseBlock')]
assert prepare.index('block.attachLoop(') < prepare.index('block.createLinear(') < prepare.index('block.mountFilesystem(')
assert 'mountns.magicMount(' in service and 'block.bindMountToProcess(' in service
assert service.index('.put("baseline", baseline)') < service.index('mountns.magicMount(')
assert 'mountns.getMountId(' in service and 'persistJournal()' in service
assert 'Binder.getCallingUid()' in service and 'enforceCallingPermission' in service
assert 'assets.enforceOwner' in service and 'checkUriPermission(' in service
assert 'getInstalledApplicationsAsUser' in service and 'getRunningAppProcesses' in service
assert 'getMountView' in ui and '编辑此规则' in ui
android = '{http://schemas.android.com/apk/res/android}'
manifest = ET.parse(MANAGER / 'app/AndroidManifest.xml').getroot()
assert android + 'sharedUserId' not in manifest.attrib
backend = ET.parse(MANAGER / 'service/AndroidManifest.xml').getroot()
assert backend.attrib[android + 'sharedUserId'] == 'android.uid.system'
for config in ['packages.mk', 'sepolicy.mk']:
    assert 'AVIUM_MOUNT_MANAGER_ENABLED' in (AVIUM / 'config' / config).read_text()
for bp in [MANAGER / 'Android.bp']:
    for source in re.findall(r'"([^"*]+\.(?:xml|java))"', bp.read_text()):
        assert (bp.parent / source).is_file(), source
with tempfile.TemporaryDirectory(prefix='avium-static-') as directory:
    temp = Path(directory)
    for patch in sorted((AVIUM / 'sepolicy/patches').glob('*.patch')):
        for name in re.findall(r'^--- a/(.+)$', patch.read_text(), re.M):
            dest = temp / name
            if not dest.exists():
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes((ROOT / 'system/sepolicy' / name).read_bytes())
        subprocess.run(['git', 'apply', str(patch)], cwd=temp, check=True)
print('PASS: XML, interface coverage, local sources, Binder separation, loop→dm order,')
print('      journal intent, permission boundaries, package views and sequential policy patches.')
print('No build, AIDL generation, policy compilation or device test was performed.')
