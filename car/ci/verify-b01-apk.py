"""Fail if a generated APK drifts from the private Leapmotor B01 build contract."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import zipfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('--aapt2', type=Path, required=True)
    args = parser.parse_args()
    result = subprocess.run([str(args.aapt2), 'dump', 'badging', str(args.apk)], stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, check=True, timeout=30)
    badging = result.stdout.decode('utf-8', errors='replace')
    assert "package: name='com.github.tvbox.osc.jun'" in badging, 'Wrong package'
    assert "sdkVersion:'32'" in badging, 'B01 minSdk must be API 32'
    assert 'application-debuggable' not in badging, 'Release APK must not be debuggable'
    assert not re.search(r'^uses-(?:implied-)?feature:', badging, re.M), 'Unexpected required hardware feature'
    xmltree_res = subprocess.run([str(args.aapt2), 'dump', 'xmltree', str(args.apk), '--file', 'AndroidManifest.xml'],
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True, timeout=30)
    manifest_tree = xmltree_res.stdout.decode('utf-8', errors='replace')
    # Check what the merger emitted, including permissions inherited from library AARs.
    retired_permissions = {
        'android.permission.ACCESS_FINE_LOCATION', 'android.permission.ACCESS_COARSE_LOCATION',
        'android.permission.ACCESS_BACKGROUND_LOCATION', 'android.permission.GET_TASKS',
        'android.permission.READ_PHONE_STATE', 'android.permission.MOUNT_UNMOUNT_FILESYSTEMS',
        'android.car.permission.CAR_SPEED', 'android.car.permission.CAR_POWERTRAIN',
    }
    merged_names = set(re.findall(r'android:name(?:\([^)]*\))?\s*=\s*"([^"]+)"', manifest_tree))
    assert 'android.permission.INTERNET' in merged_names, 'Manifest permission check could not read names'
    assert not retired_permissions & merged_names, 'Unexpected permissions: ' + str(sorted(retired_permissions & merged_names))
    # Missing or unknown values are not proof of opt-out; Android defaults backup to on.
    backup_match = re.search(r'android:allowBackup(?:\([^)]*\))?\s*=\s*(?:\(type 0x12\))?\s*(false|0x0+|0)\b', manifest_tree)
    assert backup_match, 'Release APK must explicitly set android:allowBackup=false'
    with zipfile.ZipFile(args.apk) as apk:
        # Android ZIP names use UTF-8 bytes even when the UTF-8 flag is absent.
        names = []
        for info in apk.infolist():
            name = info.filename
            if not info.flag_bits & 0x800:
                try:
                    name = name.encode('cp437').decode('utf-8')
                except UnicodeError:
                    pass
            names.append(name)
        assert len(names) == len(set(names)), 'Duplicate ZIP paths'
        assert apk.testzip() is None, 'Corrupt ZIP entry'
        abi = sorted({name.split('/')[1] for name in names if name.startswith('lib/') and name.endswith('.so')})
        assert abi == ['arm64-v8a'], 'B01 is ARM64-only: ' + str(abi)
        assert apk.getinfo('resources.arsc').compress_type == zipfile.ZIP_STORED, 'Compressed resource table'
        for name in ('assets/chaquopy/requirements-arm64-v8a.imy', 'assets/chaquopy/requirements-common.imy'):
            assert name in names, 'Missing Python runtime dependency archive: ' + name
        assert 'assets/chaquopy/requirements-armeabi-v7a.imy' not in names, 'Unexpected 32-bit Python payload'
        assert 'assets/js/lib/模板.js' in names, 'UTF-8 asset path corrupted'
    digest = hashlib.sha256(args.apk.read_bytes()).hexdigest()
    print(json.dumps({'result': 'B01_APK_PASS', 'minSdk': 32, 'abi': abi, 'bytes': args.apk.stat().st_size, 'sha256': digest}))
    return 0


if __name__ == '__main__':
    sys.exit(main())
