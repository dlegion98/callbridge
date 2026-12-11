"""Writes sidestore-source.json: a SideStore/AltStore source listing the latest Tandem build.

Add this URL in SideStore (Sources → +) once, and new builds show up as updates:
  https://github.com/<owner>/<repo>/releases/download/tandem-ios/sidestore-source.json
"""
import datetime
import json
import os
import sys

ipa, version, build = sys.argv[1], sys.argv[2], sys.argv[3]
repo = os.environ["GITHUB_REPOSITORY"]
base = f"https://github.com/{repo}/releases/download/tandem-ios"
branch = os.environ.get("BRANCH", "main")
icon = f"https://raw.githubusercontent.com/{repo}/{branch}/ios/Tandem/Assets.xcassets/AppIcon.appiconset/icon.png"

source = {
    "name": "Tandem",
    "identifier": "com.dlegion.tandem.source",
    "sourceURL": f"{base}/sidestore-source.json",
    "iconURL": icon,
    "apps": [{
        "name": "Tandem",
        "bundleIdentifier": "com.dlegion.tandem",
        "developerName": "Dayo",
        "subtitle": "Share your RingConn data with your Fold",
        "localizedDescription": "iPhone companion for Tandem ring sync: mirrors RingConn data "
                                "between Apple Health and Health Connect on your Fold.",
        "iconURL": icon,
        "tintColor": "3DDC97",
        "versions": [{
            "version": version,
            "buildVersion": build,
            "date": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
            "size": os.path.getsize(ipa),
            "downloadURL": f"{base}/Tandem.ipa",
            "minOSVersion": "17.0",
        }],
        "appPermissions": {
            "entitlements": ["com.apple.developer.healthkit", "com.apple.developer.healthkit.background-delivery"],
            "privacy": {
                "NSCameraUsageDescription": "Scans the pairing code shown on your Fold.",
                "NSHealthShareUsageDescription": "Reads your RingConn data to share it with your Fold.",
                "NSHealthUpdateUsageDescription": "Saves RingConn data recorded on your Fold.",
            },
        },
    }],
    "news": [],
}
with open("sidestore-source.json", "w") as f:
    json.dump(source, f, indent=2)
print(json.dumps(source["apps"][0]["versions"][0], indent=2))
