"""Check every install4j download before making the release visible to updaters."""

import argparse
import hashlib
import json
import os
import re
import xml.etree.ElementTree as ET
from pathlib import Path


def prepare(descriptor: Path, media: Path | None, github_assets: Path | None):
    tree = ET.parse(descriptor)
    root = tree.getroot()
    entries = root.findall("entry")
    if root.tag != "updateDescriptor" or not entries:
        raise ValueError("Expected a non-empty install4j update descriptor")

    if github_assets:
        pages = json.loads(github_assets.read_text(encoding="utf-8"))
        assets = {item["name"]: item for page in pages for item in page if item["state"] == "uploaded"}
        # latest/download can change between checking for updates and clicking Download.
        base_url = f"https://github.com/{os.environ['GITHUB_REPOSITORY']}/releases/download/{os.environ['GITHUB_REF_NAME']}/"
    else:
        base_url = ""

    for entry in entries:
        name = entry.attrib["fileName"]
        size = int(entry.attrib["fileSize"])
        sha256 = entry.attrib["sha256Sum"].lower()
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._+-]*", name) or size <= 0:
            raise ValueError(f"Invalid installer entry: {name}")
        if not re.fullmatch(r"[a-f0-9]{64}", sha256):
            raise ValueError(f"Invalid SHA-256 for {name}")
        if github_assets:
            asset = assets[name]
            if asset["browser_download_url"] != base_url + name:
                raise ValueError(f"Unexpected GitHub download URL for {name}")
            actual_size, digest = asset["size"], asset["digest"]
        else:
            file = media / name
            actual_size = file.stat().st_size
            with file.open("rb") as stream:
                digest = "sha256:" + hashlib.file_digest(stream, "sha256").hexdigest()
        if actual_size != size or digest != "sha256:" + sha256:
            raise ValueError(f"Size or SHA-256 mismatch for {name}")

    root.set("baseUrl", base_url)
    tree.write(descriptor, encoding="utf-8", xml_declaration=True)
    print(f"Verified {len(entries)} installers")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("descriptor", type=Path)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--media", type=Path)
    source.add_argument("--github-assets", type=Path)
    args = parser.parse_args()
    prepare(args.descriptor, args.media, args.github_assets)
