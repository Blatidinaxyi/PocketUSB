#!/usr/bin/env python3
"""Apply PocketUSB boot/recovery changes to a checkout of MSD v2.7.
GPL-3.0-only for derivative scripts; upstream copyright retained.
"""
import argparse
from pathlib import Path
import shutil

p=argparse.ArgumentParser(); p.add_argument('checkout',type=Path); a=p.parse_args()
root=a.checkout.resolve(); module=root/'app/module'; src=Path(__file__).resolve().parents[1]/'app/src/main/assets/msd-recover.sh'

def replace_once(text,old,new):
    if text.count(old)!=1: raise SystemExit('Upstream differs from expected v2.7; refusing patch: '+old[:100])
    return text.replace(old,new,1)

post=module/'post-fs-data.sh'; service=module/'service.sh'; gradle=root/'app/build.gradle.kts'
post_text=replace_once(post.read_text(), '"${mod_dir}"/msd-tool."$(getprop ro.product.cpu.abi)" sepatch -ST', '''if ! "${mod_dir}"/msd-tool."$(getprop ro.product.cpu.abi)" sepatch -ST; then
    echo 'PocketUSB: SELinux policy patch failed; daemon will not be started by this script' >&2
    exit 1
fi''')
service_text=service.read_text(); start=service_text.index('# Full path because'); end=service_text.index('ls -lZR /config/usb_gadget',start)
if '/system/bin/runcon u:r:msd_daemon:s0' not in service_text[start:end]: raise SystemExit('Unexpected service script')
service_text=service_text[:start]+'''# PocketUSB: check the service and report failures, do not start a duplicate.
/system/bin/sh "${mod_dir}/pocketusb-recover.sh" --start-only || exit 1

'''+service_text[end:]
gradle_text=replace_once(gradle.read_text(), '        from(File(moduleDir, "service.sh"))','''        from(File(moduleDir, "service.sh"))
        from(File(moduleDir, "pocketusb-recover.sh"))
        from(File(moduleDir, "action.sh"))''')
# Avoid presenting the modified module as an upstream official release/update.
gradle_text=replace_once(gradle_text, 'props["name"] = rootProject.name', 'props["name"] = "MSD / PocketUSB experimental"')
gradle_text=replace_once(gradle_text, 'props["author"] = "chenxiaolong"', 'props["author"] = "chenxiaolong; PocketUSB modifications"')
gradle_text=replace_once(gradle_text, '''            if (variant.name == "release") {
                props["updateJson"] = "${projectUrl}/raw/${releaseMetadataBranch}/app/module/updates/${variant.name}/info.json"
            }''', '            // No upstream automatic update URL for the modified module.')
post.write_text(post_text); service.write_text(service_text); gradle.write_text(gradle_text)
shutil.copyfile(src,module/'pocketusb-recover.sh')
(module/'action.sh').write_text('#!/system/bin/sh\n# Explicit manual action from the root manager.\nexec /system/bin/sh "${0%/*}/pocketusb-recover.sh" --repair-policy\n')
print('Applied PocketUSB changes; upstream Rust security model unchanged.')
