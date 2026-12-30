"""Local APK checks for the current offline milestone. Never runs adb or sends a packet."""
import argparse
import re
import subprocess
from pathlib import Path
from xml.etree import ElementTree
from zipfile import ZipFile


ANDROID = "{http://schemas.android.com/apk/res/android}"
BLOCKED = re.compile(
    r"android\.permission\.(?:INTERNET|BLUETOOTH(?:_[A-Z_]+)?|"
    r"QUERY_ALL_PACKAGES|MANAGE_DOCUMENTS|MANAGE_EXTERNAL_STORAGE|"
    r"(?:READ|WRITE)_EXTERNAL_STORAGE|READ_MEDIA_[A-Z_]+|"
    r"ACCESS_LOCAL_NETWORK|NEARBY_WIFI_DEVICES|CHANGE_WIFI_STATE|CHANGE_NETWORK_STATE|"
    r"NFC(?:_[A-Z_]+)?|RANGING|UWB_RANGING|LOCAL_MAC_ADDRESS|"
    r"ACCESS_(?:FINE|COARSE|BACKGROUND)_LOCATION)"
)
SYMBOLS = (
    b"local/health/direct/DirectCheck", b"local.probe.pair",
    b"openGattServer", b"connectGatt", b"getBluetoothLeScanner",
    b"getBluetoothLeAdvertiser", b"startAdvertising", b"startScan", b"startLeScan",
    b"startDiscovery", b"createBond", b"createRfcommSocket", b"createInsecureRfcommSocket",
    b"listenUsingRfcomm", b"listenUsingInsecureRfcomm", b"createL2capChannel",
    b"createInsecureL2capChannel", b"listenUsingL2capChannel", b"listenUsingInsecureL2capChannel",
    b"listenUsingSocketSettings", b"createUsingSocketSettings", b"attachSystemDataTransport",
    b"android/net/wifi/aware/", b"android/net/wifi/p2p/", b"android/nfc/NfcAdapter",
    b"com/google/android/gms/nearby/", b"com/google/android/gms/wearable/",
    b"local/health/checks/", b"local/probe/pair/", b"org/sqlite/JDBC", b"org/sqlite/core/NativeDB",
)


DIRECT_API = {b"openGattServer", b"connectGatt", b"getBluetoothLeScanner",
              b"getBluetoothLeAdvertiser", b"startAdvertising", b"startScan"}


def check_permissions(names, direct=None, release=False, boot_trial=False):
    names = set(names)
    if direct:
        expected = {"android.permission.BLUETOOTH_CONNECT",
                    "android.permission.BLUETOOTH_" + ("ADVERTISE" if direct == "phone" else "SCAN"),
                    "android.permission.FOREGROUND_SERVICE",
                    "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE"}
        if release or boot_trial:
            expected.add("android.permission.RECEIVE_BOOT_COMPLETED")
        suffix="" if release else ".debug"
        allowed = expected | {f"local.health.{direct}.direct{suffix}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}
        if direct == "watch":
            if release:
                allowed.add("local.health.watch.debug.TRANSFER_ONCE")
            allowed.update("android.permission." + perm for perm in
                           ("RECEIVE_BOOT_COMPLETED", "ACTIVITY_RECOGNITION", "BODY_SENSORS",
                            "BODY_SENSORS_BACKGROUND", "health.READ_HEART_RATE",
                            "health.READ_HEALTH_DATA_IN_BACKGROUND"))
        if not expected <= names <= allowed:
            raise ValueError("unexpected link permissions")
        names -= expected
    found = sorted(name for name in names if BLOCKED.fullmatch(name))
    if found:
        raise ValueError("unexpected permissions " + ", ".join(found))


def check_watch_handoff(root):
    permission="local.health.watch.debug.TRANSFER_ONCE"
    send="local.health.watch.LegacyExportActivity"
    receive="local.health.watch.WatchImportActivity"
    pkg=root.get("package")
    def named(nodes,name):
        return [node for node in nodes if node.get(ANDROID+"name")==name]
    declarations=named(root.findall("permission"),permission)
    uses=named(root.findall("uses-permission"),permission)
    sources=named(root.findall("application/activity"),send)
    targets=named(root.findall("application/activity"),receive)
    if pkg=="local.health.watch.debug":
        if len(declarations)!=1 or len(sources)!=1 or uses or targets:
            raise ValueError("unexpected transfer source")
        level=declarations[0].get(ANDROID+"protectionLevel","")
        pin=declarations[0].get(ANDROID+"knownCerts","")
        if (set(level.split("|"))!={"signature","knownSigner"} or not re.fullmatch("[0-9A-F]{64}",pin)
                or sources[0].get(ANDROID+"permission")!=permission or len(sources[0])
                or sources[0].get(ANDROID+"exported")!="true"):
            raise ValueError("unprotected transfer source")
    elif pkg=="local.health.watch.direct":
        if (declarations or sources or len(uses)!=1 or len(targets)!=1 or len(targets[0])
                or targets[0].get(ANDROID+"exported")!="false"):
            raise ValueError("unexpected transfer destination")
    elif declarations or uses or sources or targets:
        raise ValueError("transfer components outside confirmed variants")


def recovery_manifest(app, direct, release):
    if app is None:
        return False
    armed=app.get(ANDROID+"name")=="local.health.direct.RestartFixture"
    moved=[node.get(ANDROID+"name") for node in app if node.get(ANDROID+"process")==":restart"]
    expected={"local.health.direct."+name for name in ("ReceiveWindow","DirectJob","DirectService","ReceiptJob","ReceiptJob$Wake")}
    wake=[node for node in app if node.get(ANDROID+"name")=="local.health.direct.ReceiptJob$Wake"]
    extra=[node for node in app if node.get(ANDROID+"name")=="local.health.direct.ReceiptJob"]
    if armed:
        if (release or direct not in ("phone","watch") or len(moved)!=len(expected) or set(moved)!=expected
                or len(extra)!=1 or extra[0].tag!="service" or len(extra[0])
                or len(wake)!=1 or wake[0].tag!="receiver" or len(wake[0]) or wake[0].get(ANDROID+"exported")!="false"
                or extra[0].get(ANDROID+"exported")!="false"
                or extra[0].get(ANDROID+"permission")!="android.permission.BIND_JOB_SERVICE"
                or app.get(ANDROID+"process") is not None):
            raise ValueError("unexpected recovery process")
    elif moved or extra or wake:
        raise ValueError("unscoped recovery process")
    return armed


def check_manifest(path, direct=None, release=False):
    root = ElementTree.parse(path).getroot()
    check_watch_handoff(root)
    trial=recovery_manifest(root.find("application"),direct,release)
    app=root.find("application")
    boot_trial=app is not None and app.get(ANDROID+"name")=="local.health.direct.BootFixture"
    if boot_trial and (not direct or release or trial or app.get(ANDROID+"process") is not None):
        raise ValueError("invalid isolated boot application")
    if direct:
        app = root.find("application")
        suffix="" if release else ".debug"
        if (root.get("package") != f"local.health.{direct}.direct{suffix}" or app is None
                or (release and (root.find("instrumentation") is not None or
                    app.get(ANDROID+"debuggable","false")!="false" or app.get(ANDROID+"testOnly","false")!="false"))
                or app.get(ANDROID+"allowBackup") != "false" or app.get(ANDROID+"usesCleartextTraffic") != "false"
                or app.get(ANDROID+"dataExtractionRules") != "@xml/extraction"):
            raise ValueError("unexpected direct variant")
        remaining = {"LinkActivity": "activity", "DirectService": "service",
                     "ReceiveWindow": "receiver", "DirectJob": "service"}
        if trial:
            remaining["ReceiptJob"]="service"
            remaining["ReceiptJob$Wake"]="receiver"
        if release or boot_trial:
            remaining["BootResume"]="receiver"
        for node in app:
            name = node.get(ANDROID+"name","")
            if name.startswith("local.probe.") or node.get(ANDROID+"permission") == "android.permission.DUMP":
                raise ValueError("bench entry point")
            if name.startswith("local.health.direct."):
                key = name.rsplit(".",1)[-1]
                job = key=="DirectJob"
                boot=key=="BootResume" and (release or boot_trial)
                actions={"android.intent.action.BOOT_COMPLETED"}
                if release:
                    actions.add("android.intent.action.MY_PACKAGE_REPLACED")
                if boot and (len(node)!=1 or node[0].tag!="intent-filter" or len(node[0])!=len(actions) or
                        {a.get(ANDROID+"name") for a in node[0] if a.tag=="action"}!=actions
                        or node.get(ANDROID+"directBootAware","false")!="false"):
                    raise ValueError("unexpected boot entry")
                if (remaining.pop(key,None)!=node.tag or (len(node) and not boot)
                        or node.get(ANDROID+"exported")!=str(job).lower()
                        or (job and node.get(ANDROID+"permission")!="android.permission.BIND_JOB_SERVICE")
                        or (key=="DirectService" and node.get(ANDROID+"foregroundServiceType")!="connectedDevice")):
                    raise ValueError("exposed or unexpected direct component")
        if remaining:
            raise ValueError("missing direct components")
        if direct=="watch" and not any(
                node.get(ANDROID+"name")=="android.permission.BLUETOOTH_SCAN"
                and node.get(ANDROID+"usesPermissionFlags")=="neverForLocation" for node in root):
            raise ValueError("scan must be location-independent")
    if root.get("package", "").split(".")[:3] == ["local", "health", "watchface"]:
        app = root.find("application")
        if (app is None or app.get(ANDROID+"hasCode") != "false"
                or any(n.tag.startswith("uses-permission") for n in root)
                or any(n.tag not in ("property", "meta-data") for n in app)
                or not any(p.get(ANDROID+"name") == "com.google.wear.watchface.format.version"
                           and p.get(ANDROID+"value") == "2" for p in app.findall("property"))):
            raise ValueError("unexpected WFF manifest")
    check_permissions((node.get(ANDROID + "name", "") for node in root
                      if node.tag.startswith("uses-permission")), direct, release, boot_trial)


def check_code(archive, direct=None, *, ui=False, recovery=False, boot_trial=False):
    """Conservative indicators only. This does not inspect native code or prove OS isolation."""
    dex = [entry for entry in archive.namelist() if re.fullmatch(r"classes[0-9]*\.dex", entry)]
    if not dex:
        raise ValueError("missing application DEX")
    required = {b"Llocal/health/link/SecurePipe;", b"Llocal/health/link/PairKeys;",
                b"Llocal/health/link/QueueFlow;", b"Llocal/health/link/Radio;", b"Llocal/health/storage/SyncSession;",
                b"Llocal/health/direct/DirectService;", b"Llocal/health/direct/LinkActivity;"}
    idle_producer=False
    if boot_trial:
        if not direct or recovery or ui:
            raise ValueError("invalid boot fixture")
        required.update({b"Llocal/health/direct/BootFixture;",b"Llocal/health/direct/BootResume;",
                         b"Llocal/health/recovery/SealedTestFile;",b"direct-boot-v1"})
    idle_consumer=False
    for entry in dex:
        code = archive.read(entry)
        required = {s for s in required if s not in code}
        blocked = (set(SYMBOLS)-DIRECT_API if direct else
                   set(SYMBOLS) | {b"local/health/direct/",b"local/health/link/"})
        # Debug tools must not expose even aggregate health counts through a shell dump.
        blocked.update({b"ph-counts",b"PH measured hr=",b"PH stored hr=",b"PH status=",b"PH integrity="})
        if ui:
            # Only a synthetic view may be drawn. No display capture or pixel readback.
            blocked.update({b"android/media/projection/",b"android/app/UiAutomation",b"android/view/PixelCopy",
                            b"acquireLatestImage",b"acquireNextImage",b"takeScreenshot"})
            # The fixture calls named classes already in Direct. Never allow a second BLE stack.
            blocked.discard(b"local/health/direct/")
            refs = set(re.findall(rb"local/health/direct/([A-Za-z0-9_$]+)", code))
            generated={b"ServiceWindow$$ExternalSyntheticLambda%d"%i for i in range(4)}
            # The extra callback dispatches the isolated withdrawal trial on the
            # existing link looper. Keep all other generated names out.
            if (b"Llocal/health/direct/ServiceWindow;" in code and b"withdrawTrial\x00" in code
                    and re.search(rb"lambda\$withdrawTrial\$[0-9]+\x00",code)):
                generated.add(b"ServiceWindow$$ExternalSyntheticLambda4")
            # Only the test window can seed the empty queue from its IO callback.
            # D8 may split the Kotlin producer and the Java service observer.
            if all(marker in code for marker in (b"Llocal/health/direct/ServiceWindow;",
                    b"Llocal/check/ui/MixedDelivery;",b"insertWhileIdle\x00",b"runWindow\x00")):
                idle_producer=True
            if all(marker in code for marker in (b"Llocal/health/direct/ServiceWindow;",
                    b"Llocal/health/direct/ServiceWindow$IdleStart;",b"runWindow\x00",b"EMPTY_START_FAILED\x00")):
                idle_consumer=True
                generated.update({b"ServiceWindow$IdleStart",b"ServiceWindow$IdleStart$$ExternalSyntheticLambda0"})
                # The watch job trial removes just the first slot's alternate signals on
                # the IO looper, then announces that slot back on the main looper.
                if all(marker in code for marker in (b"service_watch_timeout\x00",b"expectJobStop\x00",
                        b"cancelAlarm\x00",b"cancelWindowSignal\x00",b"_WATCHJOB17\x00",b"JOB_DEFERRED\x00")):
                    generated.update({b"ServiceWindow$IdleStart$$ExternalSyntheticLambda1",
                                      b"ServiceWindow$IdleStart$$ExternalSyntheticLambda2"})
            generated.update(b"SeriesObserver$$ExternalSyntheticLambda%d"%i for i in range(3))
            # Action recorder and the synthetic double-tap listener. No other preview helpers.
            generated.update({b"LayoutPreview$$ExternalSyntheticLambda0",b"LayoutPreview$$ExternalSyntheticLambda1"})
            if all(marker in code for marker in (b"Llocal/health/direct/ServiceWindow;",
                    b"Llocal/health/direct/ServiceWindow$PowerTrial;",b"Llocal/health/direct/DirectService$PowerPause;",
                    b"verifyPowerPause\x00",b"checkReschedule\x00",b"android.intent.action.BATTERY_CHANGED")):
                generated.update({b"ServiceWindow$PowerTrial",b"DirectService$PowerPause"})
            if all(marker in code for marker in (b"Llocal/health/direct/ServiceWindow;",
                    b"Llocal/health/storage/SyncJobs;",b"checkReschedule\x00",b"recoveryOffer\x00",
                    b"cancelWindow\x00",b"offerRecovery\x00",b"getPendingJob\x00")):
                generated.add(b"ReceiveWindow")
            if refs - generated - {b"ServiceWindow",b"SeriesObserver",b"WindowTrace",b"Connection",b"DirectService",
                                   b"LayoutPreview",b"LinkPanel",b"LinkPanel$Action",b"LinkPanel$State",
                                   b"DirectService$QueueOwner",b"RunPlan$Status"}:
                raise ValueError("unexpected UI service reference")
            blocked.discard(b"local/health/link/")
            symbols = set(re.findall(rb"local/health/link/([A-Za-z0-9_$]+)", code))
            allowed = {b"PairKeys", b"PairKeys$State", b"Radio", b"Radio$Listener", b"SecurePipe",
                       b"SecurePipe$Flow", b"SecurePipe$Host"}
            if b"Llocal/check/ui/DirectDelivery;" in code:
                allowed.update({b"QueueFlow", b"SecurePipe$Interrupted"})
            if symbols - allowed:
                raise ValueError("unexpected UI transport reference")
            blocked.update({b"\x04save\x00", b"\x08exchange\x00", b"getPrivateKey", b"exportKeyingMaterial", b"\x08activate\x00",
                            b"requestPermissions", b"\x07confirm\x00", b"\x07approve\x00", b"\x06revoke\x00"})
        else:
            blocked.add(b"local/check/ui/")
            if not recovery:
                blocked.update({b"local/health/direct/RestartFixture",b"local/health/direct/ReceiptJob",
                                b"local/health/direct/ReceiptTiming"})
                if not boot_trial:
                    blocked.add(b"local/health/recovery/SealedTestFile")
            if not boot_trial:
                blocked.add(b"local/health/direct/BootFixture")
            blocked.update({b"local/health/direct/ServiceWindow",b"local/health/direct/WindowTrace"})
        found = [symbol.decode() for symbol in blocked if symbol in code]
        if found:
            raise ValueError(entry + " contains " + ", ".join(found))
    if idle_producer!=idle_consumer:
        raise ValueError("incomplete idle delivery fixture")
    if direct and required:
        raise ValueError("incomplete direct APK")


def check_face(archive, resources):
    files = set(archive.namelist())
    # AAPT2 can shorten the filenames in a minified resource-only APK.
    if ":raw/watchface:" not in resources or ":xml/watch_face_info:" not in resources:
        raise ValueError("missing WFF resources")
    if any(f.endswith((".dex", ".so", ".jar", ".class")) or f.startswith(("lib/", "assets/")) for f in files):
        raise ValueError("code or assets in resource-only APK")
    source = Path("watchface/src/main/res/raw/watchface.xml").read_bytes()
    if sum(archive.read(f) == source for f in files if f.endswith(".xml")) != 1:
        raise ValueError("WFF differs from source")


def check_hosts(resources, isolated=False, release=False):
    """Check packaged values, including any unexpected configuration overrides."""
    for role in ("phone", "watch"):
        suffix="" if release else ".debug"
        expected = "local.probe.pair" if isolated else f"local.health.{role}.direct{suffix}"
        keys = re.findall(r"^\s*resource \S+ \S+:string/direct_"+role+r"_host:.*$",resources,re.M)
        values = re.findall(r"^\s*resource \S+ \S+:string/direct_"+role+
                            r'_host:.*\n\s*\(string(?:8|16)?\) "([^"]+)"',resources,re.M)
        if len(keys) != 1 or values != [expected]:
            raise ValueError("unexpected host resource for "+role)
    if not isolated and "local.probe.pair" in resources:
        raise ValueError("bench resource in Direct")


def check_receipt_job(tree,recovery):
    rows=[row for row in re.split(r"(?m)^\s*E: ",tree) if '"local.health.direct.ReceiptJob"' in row]
    wake=[row for row in re.split(r"(?m)^\s*E: ",tree) if '"local.health.direct.ReceiptJob$Wake"' in row]
    if len(rows)!=int(recovery) or len(wake)!=int(recovery):
        raise ValueError("unexpected recovery job count")
    if recovery and (not wake[0].startswith("receiver ")
            or not re.search(r'android:exported\(.*?\)=\(type 0x12\)0x0\s',wake[0])
            or not re.search(r'android:process\(.*?\)=":restart"',wake[0])):
        raise ValueError("exposed recovery signal")
    if recovery and (not rows[0].startswith("service ")
            or not re.search(r'android:exported\(.*?\)=\(type 0x12\)0x0\s',rows[0])
            or not re.search(r'android:permission\(.*?\)="android.permission.BIND_JOB_SERVICE"',rows[0])
            or not re.search(r'android:process\(.*?\)=":restart"',rows[0])):
        raise ValueError("unprotected recovery job")


def check_apk(path, aapt, direct=None, release=False):
    boot_trial=False
    output = subprocess.check_output([aapt, "dump", "permissions", path], text=True)
    if not re.search(r"^package: local\.health\.(phone|watch|watchface)(?:\.[a-zA-Z0-9_]+)*$", output, re.M):
        raise ValueError("unexpected package or unreadable aapt output")
    suffix="" if release else ".debug"
    if direct and output.splitlines()[0] != f"package: local.health.{direct}.direct{suffix}":
        raise ValueError("wrong Direct package or build type")
    package=output.splitlines()[0]
    if package in ("package: local.health.watch.debug","package: local.health.watch.direct"):
        tree=subprocess.check_output([aapt,"dump","xmltree",path,"AndroidManifest.xml"],text=True)
        sender=package.endswith(".debug")
        name="LegacyExportActivity" if sender else "WatchImportActivity"
        declarations=re.split(r"(?m)^\s*E: ",tree)
        activities=[row for row in declarations if row.startswith("activity ") and
                    f'"local.health.watch.{name}"' in row]
        if len(activities)!=1 or not re.search(r"android:exported\(.*?\)=\(type 0x12\)"+
                                              ("0xffffffff" if sender else "0x0")+r"\s",activities[0]):
            raise ValueError("incorrect migration activity visibility")
        migration="local.health.watch.debug.TRANSFER_ONCE"
        if sender:
            grants=[row for row in declarations if row.startswith("permission ") and migration in row]
            if (len(grants)!=1 or "0x8000002" not in grants[0] or
                not re.search(r'android:knownCerts\(.*?\)="[A-F0-9]{64}"',grants[0]) or
                not re.search(r'android:permission\(.*?\)="'+re.escape(migration)+r'"',activities[0])):
                raise ValueError("missing migration certificate protection")
        elif not any(row.startswith("uses-permission ") and migration in row for row in declarations):
            raise ValueError("missing transfer permission")
    if direct:
        resources = subprocess.check_output([aapt, "dump", "--values", "resources", path], text=True)
        check_hosts(resources,release=release)
        if not release:
            tree=subprocess.check_output([aapt,"dump","xmltree",path,"AndroidManifest.xml"],text=True)
            boot_trial='"local.health.direct.BootFixture"' in tree
            if ('"local.health.direct.BootResume"' in tree)!=boot_trial:
                raise ValueError("unexpected debug boot receiver")
            if boot_trial and ('"android.intent.action.BOOT_COMPLETED"' not in tree or
                               '"android.intent.action.LOCKED_BOOT_COMPLETED"' in tree):
                raise ValueError("unscoped boot receiver")
        check_permissions(re.findall(r"uses-permission[^:]*: name='([^']+)'", output), direct,release,boot_trial)
        if release:
            manifest=subprocess.check_output([aapt,"dump","xmltree",path,"AndroidManifest.xml"],text=True)
            check_receipt_job(manifest,False)
            if ("E: instrumentation" in manifest or "local.health.direct.BootResume" not in manifest or
                    re.search(r"android:(?:debuggable|testOnly).*0xffffffff",manifest)):
                raise ValueError("unexpected release APK")
    else:
        check_permissions(re.findall(r"android\.permission\.[A-Z_]+", output))
    with ZipFile(path) as archive:
        if re.search(r"^package: local\.health\.watchface(?:\.|$)", output, re.M):
            if "uses-permission" in output:
                raise ValueError("watch face must have no permissions")
            check_face(archive, subprocess.check_output([aapt, "dump", "resources", path], text=True))
        else:
            recovery=False
            if direct and not release:
                tree=subprocess.check_output([aapt,"dump","xmltree",path,"AndroidManifest.xml"],text=True)
                recovery='"local.health.direct.RestartFixture"' in tree
                check_receipt_job(tree,recovery)
            check_code(archive, direct, recovery=recovery,boot_trial=boot_trial)
            if direct and release:
                check_automatic(archive)


def check_automatic(archive):
    forbidden = ("Принять сейчас","Отправить сейчас","Включить автообмен","Создать пару",
                 "Включить и после перезагрузки","Возобновить автообмен","Сверить пару заново")
    required = {b"Llocal/health/direct/PersonalApp;", "Сверить код".encode(), "Отозвать доверие".encode()}
    for path in archive.namelist():
        if not path.endswith(".dex"):
            continue
        data=archive.read(path)
        if any(label.encode() in data for label in forbidden):
            raise ValueError("Manual transfer controls in personal APK")
        required={label for label in required if label not in data}
    if required:
        raise ValueError("Missing recovery or trust controls")


def check_ui(path, aapt, role):
    target = f"local.health.{role}.direct.debug"
    runner = "local.check.ui.DirectUi"
    if path.name == "AndroidManifest.xml":
        root = ElementTree.parse(path).getroot()
        tests = root.findall("instrumentation")
        app = root.find("application")
        if (len(root.findall("application"))!=1 or root.get("package") != target+".test" or len(tests)!=1 or app is None
                or any(c.tag not in ("uses-sdk","instrumentation","application") for c in root)
                or tests[0].get(ANDROID+"name")!=runner or tests[0].get(ANDROID+"targetPackage")!=target
                or app.get(ANDROID+"allowBackup")!="false" or app.get(ANDROID+"usesCleartextTraffic")!="false"
                or app.get(ANDROID+"fullBackupContent")!="false"
                or app.get(ANDROID+"dataExtractionRules")!="@xml/ui_extraction"
                or any(x.tag!="uses-library" or x.get(ANDROID+"name")!="android.test.runner" for x in app)):
            raise ValueError("unexpected UI test manifest")
        return
    permissions = subprocess.check_output([aapt,"dump","permissions",path],text=True).splitlines()
    xml = subprocess.check_output([aapt,"dump","xmltree",path,"AndroidManifest.xml"],text=True)
    if (permissions!=["package: "+target+".test"] or xml.count("E: instrumentation ")!=1
            or f'"{runner}"' not in xml or f'"{target}"' not in xml):
        raise ValueError("unexpected packaged UI target or permissions")
    with ZipFile(path) as archive:
        check_code(archive, ui=True)
        code = b"".join(archive.read(k) for k in archive.namelist() if k.endswith(".dex"))
        if (b"Llocal/check/ui/DirectUi;" not in code or any(k.endswith((".so",".jar")) for k in archive.namelist())
                or any(symbol in code for symbol in (b"getUiAutomation", b"takeScreenshot", b"requestPermissions",
                    b"sendPointerSync", b"sendKeySync", b"getRootInActiveWindow", b"openFileOutput"))):
            raise ValueError("unexpected test capabilities")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--aapt", type=Path, required=True)
    variants = parser.add_mutually_exclusive_group()
    variants.add_argument("--direct", choices=["phone", "watch"])
    variants.add_argument("--direct-release",choices=["phone","watch"])
    variants.add_argument("--ui", choices=["phone", "watch"])
    parser.add_argument("files", nargs="+", type=Path)
    args = parser.parse_args()
    for item in args.files:
        try:
            if args.ui:
                check_ui(item,args.aapt,args.ui)
            elif item.name == "AndroidManifest.xml":
                check_manifest(item, args.direct or args.direct_release,bool(args.direct_release))
            elif item.suffix == ".apk":
                check_apk(item, args.aapt, args.direct or args.direct_release,bool(args.direct_release))
            else:
                raise ValueError("unsupported file")
        except ValueError as exc:
            raise SystemExit(f"{item}: {exc}") from exc
        print("Direct BLE guard OK" if args.direct or args.direct_release else "Offline guard OK", item)
