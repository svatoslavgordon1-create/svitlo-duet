#!/usr/bin/env python3
"""Adds the freshly built .ipa to apps.json (AltStore / SideStore source format).

Usage: make_source.py <version> <build> <ipa_path> <download_url>
Keeps the newest version first and the last 10 versions in the list.
"""
import datetime
import json
import os
import sys

REPO = os.environ.get("GITHUB_REPOSITORY", "svatoslavgordon1-create/svitlo-duet")
OWNER, NAME = REPO.split("/")
RAW = f"https://raw.githubusercontent.com/{REPO}/main"
BUNDLE_ID = "io.github.svatoslavgordon1create.svitloduet"

version, build, ipa_path, url = sys.argv[1:5]
size = os.path.getsize(ipa_path)
now = datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0).isoformat()

path = "apps.json"
try:
    with open(path, encoding="utf-8") as f:
        source = json.load(f)
except (OSError, ValueError):
    source = {}

app_template = {
    "name": "Світло Дует",
    "bundleIdentifier": BUNDLE_ID,
    "developerName": OWNER,
    "subtitle": "Пульт для двох LED-палок",
    "localizedDescription": (
        "Керує двома LED-палками MELK-OC21 через Bluetooth: 222 анімації, свій конструктор, "
        "улюблені, режим «під музику». Коли згортаєш додаток, палки переходять на свій вбудований "
        "ефект і продовжують світитися."
    ),
    "iconURL": f"{RAW}/ios/SvitloDuet/Assets.xcassets/AppIcon.appiconset/icon-1024.png",
    "tintColor": "7cf2d6",
    "category": "utilities",
    "screenshotURLs": [],
    "appPermissions": {
        "entitlements": [],
        "privacy": {
            "NSBluetoothAlwaysUsageDescription": "Підключення до LED-палок через Bluetooth."
        },
    },
    "versions": [],
}

apps = source.get("apps") or [app_template]
app = next((a for a in apps if a.get("bundleIdentifier") == BUNDLE_ID), None)
if app is None:
    app = app_template
    apps.append(app)
for key, value in app_template.items():
    if key != "versions":
        app[key] = value

new_version = {
    "version": version,
    "buildVersion": build,
    "date": now,
    "localizedDescription": f"Збірка {build} з гілки main.",
    "downloadURL": url,
    "size": size,
    "minOSVersion": "15.0",
}
versions = [v for v in app.get("versions", []) if v.get("version") != version]
app["versions"] = [new_version] + versions[:9]
# legacy fields for older AltStore / SideStore builds
app["version"] = version
app["versionDate"] = now
app["downloadURL"] = url
app["size"] = size

source.update({
    "name": "Світло Дует",
    "identifier": f"{BUNDLE_ID}.source",
    "subtitle": "Оновлення додатка Світло Дует",
    "sourceURL": f"{RAW}/apps.json",
    "iconURL": app_template["iconURL"],
    "tintColor": "7cf2d6",
    "apps": apps,
    "news": source.get("news", []),
})

with open(path, "w", encoding="utf-8") as f:
    json.dump(source, f, ensure_ascii=False, indent=2)
    f.write("\n")
print(f"apps.json -> {version} ({size} bytes)")
