#!/usr/bin/env python3
"""Validate system_ext sepolicy rules directly against system/sepolicy.
Requires an existing Soong ninja file for a configured product.
"""
import argparse
import pathlib
import shlex
import subprocess
import tempfile

parser = argparse.ArgumentParser()
parser.add_argument('ninja', help='Soong ninja shard containing system_ext_sepolicy.conf rule')
args = parser.parse_args()
root = pathlib.Path(__file__).resolve().parents[5]
source = pathlib.Path(args.ninja).read_text()
rule = 'rule m.system_ext_sepolicy.conf_android_common.conf\n    command = '
command = source.split(rule, 1)[1].split('\n', 1)[0]
command = shlex.split(command.split(' > ', 1)[0])
with tempfile.TemporaryDirectory(prefix='avium-policy-') as directory:
    work = pathlib.Path(directory)
    policy = 'vendor/avium/sepolicy/mountns/private/avium_mountns.te'
    if policy not in command:
        command.insert(command.index('system/sepolicy/private/roles_decl'), policy)
    for variant in ['user', 'userdebug']:
        invocation = [p.replace('target_build_variant=user', 'target_build_variant=' + variant)
                      for p in command]
        conf = work / (variant + '.conf')
        with conf.open('w') as output:
            subprocess.run(invocation, cwd=root, stdout=output, check=True)
        subprocess.run([str(root / 'out/host/linux-x86/bin/checkpolicy'), '-M', '-c', '30',
                        '-o', str(work / (variant + '.policy')), str(conf)], cwd=root, check=True)
        print(variant + ': policy compiled with neverallow checks')
