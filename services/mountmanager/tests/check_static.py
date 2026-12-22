#!/usr/bin/env python3
"""Source checks only: does not build, generate AIDL, compile policy or contact a device."""
from pathlib import Path
import re
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[5]
AVIUM = ROOT / 'vendor/avium'
MANAGER = AVIUM / 'services/mountmanager'

# 1. Validate all XML files parse cleanly and localization keys match across locales.
for xml in MANAGER.rglob('*.xml'):
    ET.parse(xml)

base_strings = {
    el.attrib['name']
    for el in ET.parse(MANAGER / 'app/res/values/strings.xml').getroot().findall('string')
}
assert len(base_strings) >= 100, f'Expected rich localized strings, got {len(base_strings)}'
for locale in ['values-zh-rCN', 'values-zh-rHK', 'values-zh-rTW']:
    loc_strings = {
        el.attrib['name']
        for el in ET.parse(MANAGER / 'app/res' / locale / 'strings.xml').getroot().findall('string')
    }
    missing = base_strings - loc_strings
    extra = loc_strings - base_strings
    assert not missing and not extra, (locale, missing, extra)

# 2. Verify IMountManager.aidl method coverage in MountManagerService.java and Kotlin UI.
api = (MANAGER / 'aidl/org/avium/mountmanager/IMountManager.aidl').read_text()
dsu_slot_aidl = (MANAGER / 'aidl/org/avium/mountmanager/DsuSlotEntry.aidl').read_text()
service = (MANAGER / 'service/src/org/avium/mountmanager/MountManagerService.java').read_text()
methods = re.findall(
    r'^\s*(?:@\w+\s+)*(?:void|boolean|int|long|[A-Z]\w*(?:\[\])?)\s+(\w+)\s*\(',
    api,
    re.M,
)
assert len(methods) >= 32, f'Unexpected IMountManager method count: {len(methods)}'
for method in methods:
    assert re.search(r'public\s+\S+\s+' + re.escape(method) + r'\s*\(', service), f'Service missing {method}'

for required_dsu_ext_method in ['mountDsuUserdataAsExternal', 'unmountDsuUserdataExternal']:
    assert required_dsu_ext_method in api, f'IMountManager.aidl missing {required_dsu_ext_method}'
    assert required_dsu_ext_method in service, f'MountManagerService.java missing {required_dsu_ext_method}'

for required_dsu_ext_field in [
    'userdataExternalMounted',
    'userdataExternalVolId',
    'userdataExternalUuid',
    'userdataExternalPath',
]:
    assert required_dsu_ext_field in dsu_slot_aidl, f'DsuSlotEntry.aidl missing {required_dsu_ext_field}'
    assert required_dsu_ext_field in service, f'MountManagerService.java missing mapping for {required_dsu_ext_field}'

# 3. Verify daemon AIDL coverage in mountns and blockd C++ implementations.
for daemon, interface, implementation in [
    ('mountns', 'IMountNamespaceService', 'MountNamespaceService'),
    ('blockd', 'IBlockService', 'BlockService'),
]:
    directory = AVIUM / 'utils' / daemon
    aidl = (directory / f'aidl/org/avium/{daemon}/{interface}.aidl').read_text()
    header = (directory / f'{implementation}.h').read_text()
    cpp_all = '\n'.join(p.read_text() for p in sorted(directory.glob('*.cpp')))
    names = re.findall(
        r'^\s*(?:@\w+\s+)*(?:void|boolean|int|long|[A-Z]\w*(?:\[\])?)\s+(\w+)\s*\(',
        aidl,
        re.M,
    )
    assert names, f'No AIDL methods parsed for {daemon}'
    if daemon == 'blockd':
        for required_blockd_method in ['mountDsuUserdataAsExternal', 'unmountDsuUserdataExternal']:
            assert required_blockd_method in names, f'IBlockService.aidl missing {required_blockd_method}'
    for name in names:
        assert name + '(' in header and implementation + '::' + name + '(' in cpp_all, (daemon, name)
    for source in re.findall(r'"([^"*]+\.(?:cpp|rc))"', (directory / 'Android.bp').read_text()):
        assert (directory / source).is_file(), source
    for source in directory.rglob('*.cpp'):
        for include in re.findall(r'#include "([^"]+)"', source.read_text()):
            assert (source.parent / include).is_file() or (directory / include).is_file(), (source, include)

# 4. Verify Kotlin Compose UI structure, AIDL usage, and strict Binder/process isolation.
assert not (MANAGER / 'app/src/org/avium/mountmanager/ui/MainActivity.java').exists(), 'Legacy MainActivity.java still exists'
kt_files = sorted((MANAGER / 'app/src').rglob('*.kt'))
assert kt_files, 'No Kotlin UI sources found under app/src'
ui_all = '\n'.join(p.read_text(encoding='utf-8') for p in kt_files)
client_kt = (MANAGER / 'app/src/org/avium/mountmanager/ui/MountManagerClient.kt').read_text(encoding='utf-8')

assert 'org.avium.blockd' not in ui_all and 'org.avium.mountns' not in ui_all, 'UI must never import daemon AIDLs'
assert 'Runtime.getRuntime' not in ui_all and 'ProcessBuilder' not in ui_all, 'UI must never spawn shell processes'
assert 'IMountManager.Stub.asInterface' in ui_all
assert 'enableEdgeToEdge()' in ui_all
assert 'MaterialExpressiveTheme' in ui_all
for required_ui_call in [
    'getState(',
    'listApps(',
    'listRules(',
    'getMountView(',
    'importAsset(',
    'saveRule(',
    'deleteRule(',
    'applyNow(',
    'setRuleEnabled(',
    'forceStopPackage(',
    'listAssets(',
    'deleteAsset(',
    'listDirectory(',
    'getLogs(',
    'clearLogs(',
    'listBlockDevices(',
    'listDmDevices(',
    'listManagedResources(',
    'inspectAvbHashtree(',
    'attachLoop(',
    'detachLoop(',
    'createLinear(',
    'createVerityFromAvb(',
    'createVerityManual(',
    'createCrypt(',
    'removeMapping(',
    'setMappingSuspended(',
    'forgetMissingResource(',
    'mountManagedDevice(',
    'unmountManagedDevice(',
    'listDsuSlots(',
    'mapDsuPartition(',
    'unmapDsuPartition(',
    'mountDsuPartition(',
    'unmountDsuPartition(',
    'mountDsuUserdataAsExternal(',
    'unmountDsuUserdataExternal(',
    'formatManagedDevice(',
    'checkManagedDevice(',
]:
    assert required_ui_call in ui_all, f'UI missing IMountManager call {required_ui_call}'

for required_client_call in [
    'mountDsuUserdataAsExternal(',
    'unmountDsuUserdataExternal(',
    'formatManagedDevice(',
    'checkManagedDevice(',
]:
    assert required_client_call in client_kt, f'MountManagerClient.kt missing {required_client_call}'

# 5. Verify Android.bp module separation (AviumMountManager links ONLY avium_mountmanager_api).
bp_text = (MANAGER / 'Android.bp').read_text()
app_block_match = re.search(
    r'android_app\s*\{[^}]*name:\s*"AviumMountManager"[\s\S]*?\n\}',
    bp_text,
)
assert app_block_match, 'AviumMountManager block not found in Android.bp'
app_block = app_block_match.group(0)
assert '"avium_mountmanager_api"' in app_block
assert 'avium_mountns_aidl' not in app_block, 'AviumMountManager must never link avium_mountns_aidl'
assert 'avium_blockd_aidl' not in app_block, 'AviumMountManager must never link avium_blockd_aidl'
assert '"app/src/**/*.kt"' in app_block
assert '"privapp_whitelist_org.avium.mountmanager"' in bp_text

# 6. Verify MountManagerService invariants.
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

# 7. Verify manifests, build integration, and local file references.
android = '{http://schemas.android.com/apk/res/android}'
manifest = ET.parse(MANAGER / 'app/AndroidManifest.xml').getroot()
assert android + 'sharedUserId' not in manifest.attrib
backend = ET.parse(MANAGER / 'service/AndroidManifest.xml').getroot()
assert backend.attrib[android + 'sharedUserId'] == 'android.uid.system'
for config in ['packages.mk', 'sepolicy.mk']:
    assert 'AVIUM_MOUNT_MANAGER_ENABLED' in (AVIUM / 'config' / config).read_text()
for source in re.findall(r'"([^"*]+\.(?:xml|java|kt))"', bp_text):
    assert (MANAGER / source).is_file(), source

# 8. Verify expanded filesystem support & userdebug sepolicy neverallow hygiene.
block_cpp = (AVIUM / 'utils/blockd/BlockService.cpp').read_text()
block_utils_cpp = (AVIUM / 'utils/blockd/utils/BlockUtils.cpp').read_text()
blockd_te = (AVIUM / 'sepolicy/blockd/private/avium_blockd.te').read_text()
for fs_tok in ['"exfat"', '"vfat"', '"ntfs"', '"erofs"']:
    assert fs_tok in block_cpp, f'BlockService.cpp missing {fs_tok}'
for magic_tok in ['"EXFAT   "', '"NTFS    "', '"FAT32   "', '"hsqs"']:
    assert magic_tok in block_utils_cpp, f'BlockUtils.cpp missing {magic_tok}'
assert 'shell_data_file:file r_file_perms' not in blockd_te, 'shell_data_file open neverallow regression in avium_blockd.te'
assert 'shell_data_file:file { read getattr map }' in blockd_te, 'Missing safe shell_data_file FD perms in avium_blockd.te'

print('PASS: XML & 4-locale strings, AIDL/service/UI coverage, Kotlin Compose UI,')
print('      Binder separation, loop->dm order, journal intent, and permission boundaries.')
print('No build, AIDL generation, policy compilation or device test was performed.')
