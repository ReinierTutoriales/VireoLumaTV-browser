#!/usr/bin/env python3
"""Resolve stable dependency updates in isolation and optionally apply their patch."""
import argparse
import functools
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import tomllib
import urllib.request
import xml.etree.ElementTree as ET


def read(url):
    request = urllib.request.Request(url, headers={"User-Agent": "VireoLumaTV-maintenance"})
    with urllib.request.urlopen(request, timeout=45) as response:
        return response.read()


def numbers(version):
    if not re.fullmatch(r"\d+(?:\.\d+)*", version):
        raise ValueError(f"Expected stable numeric version: {version}")
    return tuple(map(int, version.split(".")))


def latest(versions):
    return max((v for v in versions if re.fullmatch(r"\d+(?:\.\d+)*", v)), key=numbers)


def replace_pin(text, key, old, new):
    if numbers(new) < numbers(old):
        raise ValueError(f"Registry offered older {key}: {new} < {old}")
    pattern = rf'(?m)^({re.escape(key)}\s*=\s*(?:\{{\s*version\s*=\s*)?"){re.escape(old)}"'
    text, count = re.subn(pattern, lambda m: m[1] + new + '"', text)
    if count != 1:
        raise ValueError(f"Could not locate unique pin for {key}")
    return text


def android_versions():
    index = ET.fromstring(read("https://dl.google.com/android/repository/repository2-3.xml"))
    paths = [p.attrib["path"] for p in index.findall("remotePackage")
             if p.find("channelRef") is None or p.find("channelRef").get("ref") == "channel-0"]
    tools = latest(p.split(";")[1] for p in paths if p.startswith("cmdline-tools;"))
    ci = Path(".github/workflows/ci.yml")
    workflow = ci.read_text()
    old = re.search(r"--install 'cmdline-tools;([\d.]+)'", workflow)[1]
    if numbers(tools) < numbers(old):
        raise ValueError(f"Older Android command-line tools: {tools}")
    ci.write_text(workflow.replace(f"cmdline-tools;{old}'", f"cmdline-tools;{tools}'")
                  .replace(f"ln -s {old} ", f"ln -s {tools} "))
    ndk = latest(p.split(";")[1] for p in paths if p.startswith("ndk;"))
    platform = latest(p.removeprefix("platforms;android-") for p in paths if p.startswith("platforms;android-"))
    major, _, minor = platform.partition(".")
    return {"android-ndk": ndk, "android-compileSdk": major,
            "android-compileSdkMinor": minor or "0", "android-targetSdk": major}


def update_catalog():
    path = Path("gradle/libs.versions.toml")
    text = path.read_text()
    catalog = tomllib.loads(text)
    found = android_versions()
    coords = [("agp", "com.android.tools.build", "gradle"),
              ("ksp", "com.google.devtools.ksp", "symbol-processing-gradle-plugin")]
    coords.extend((lib["version"]["ref"], lib["group"], lib["name"])
                  for lib in catalog["libraries"].values() if "version" in lib)
    for key, group, name in coords:
        base = ("https://dl.google.com/dl/android/maven2" if group.startswith(("androidx.", "com.android."))
                else "https://repo.maven.apache.org/maven2")
        url = f"{base}/{group.replace('.', '/')}/{name}/maven-metadata.xml"
        version = latest(e.text for e in ET.fromstring(read(url)).findall("./versioning/versions/version"))
        if key in found and found[key] != version:
            raise ValueError(f"Inconsistent versions for shared pin {key}")
        found[key] = version
    for key, old in catalog["versions"].items():
        if key == "android-minSdk":
            continue
        if key == "android-compileSdkMinor" and found["android-compileSdk"] != catalog["versions"]["android-compileSdk"]:
            # Minor API levels restart at zero for each new major SDK.
            text = text.replace(f'{key} = "{old}"', f'{key} = "{found[key]}"')
        else:
            text = replace_pin(text, key, old, found[key])
    path.write_text(text)


def update_rust():
    stable = tomllib.loads(read("https://static.rust-lang.org/dist/channel-rust-stable.toml").decode())
    path = Path("rust-toolchain.toml")
    text = path.read_text()
    path.write_text(replace_pin(text, "channel", tomllib.loads(text)["toolchain"]["channel"],
                                stable["pkg"]["rust"]["version"].split()[0]))
    path = Path("native/adblock-jni/Cargo.toml")
    text = path.read_text()
    for name, spec in tomllib.loads(text)["dependencies"].items():
        prefix = ("1" if len(name) == 1 else "2" if len(name) == 2 else
                  f"3/{name[0]}" if len(name) == 3 else f"{name[:2]}/{name[2:4]}")
        entries = map(json.loads, read(f"https://index.crates.io/{prefix}/{name}").splitlines())
        version = latest(e["vers"] for e in entries if not e["yanked"])
        text = replace_pin(text, name, spec if isinstance(spec, str) else spec["version"], version)
    path.write_text(text)
    subprocess.run(["cargo", "update", "--manifest-path", str(path)], check=True)


@functools.cache
def action_release(repo):
    endpoint = f"repos/{repo}/releases/latest"
    if os.environ.get("GH_TOKEN"):
        tag = subprocess.check_output(["gh", "api", "--hostname", "github.com", endpoint,
                                       "--jq", ".tag_name"], text=True).strip()
    else:
        tag = json.loads(read(f"https://api.github.com/{endpoint}"))["tag_name"]
    numbers(tag.removeprefix("v"))
    ref = f"refs/tags/{tag}"
    output = subprocess.check_output(["git", "ls-remote", f"https://github.com/{repo}.git",
                                      ref, ref + "^{}"], text=True)
    refs = dict(line.split()[::-1] for line in output.splitlines())
    return tag, refs.get(ref + "^{}") or refs[ref]


def update_actions():
    pattern = r'(uses:\s+)([\w.-]+/[\w.-]+)(/[\w./-]+)?@([a-f0-9]{40})\s+# (v[\d.]+)'
    def substitute(m):
        tag, sha = action_release(m[2])
        if numbers(tag[1:]) < numbers(m[5][1:]):
            raise ValueError(f"Older release for {m[2]}")
        return f"{m[1]}{m[2]}{m[3] or ''}@{sha} # {tag}"
    for path in Path(".github/workflows").glob("*.y*ml"):
        path.write_text(re.sub(pattern, substitute, path.read_text()))


def update_wrapper():
    release = json.loads(read("https://services.gradle.org/versions/current"))
    version = release["version"]
    path = Path("gradle/wrapper/gradle-wrapper.properties")
    text = path.read_text()
    old = re.search(r"gradle-([\d.]+)-bin\.zip", text)[1]
    if numbers(version) < numbers(old):
        raise ValueError(f"Older Gradle distribution: {version}")
    if version != old:
        checksum = read(release["checksumUrl"]).decode().strip()
        if not re.fullmatch("[0-9a-f]{64}", checksum):
            raise ValueError("Invalid Gradle distribution checksum")
        text = text.replace(f"gradle-{old}-bin.zip", f"gradle-{version}-bin.zip")
        path.write_text(re.sub(r"distributionSha256Sum=[0-9a-f]{64}", "distributionSha256Sum=" + checksum, text))
        # Regenerate launchers and wrapper JAR with the verified new distribution.
        # Use an empty build so Android plugin migrations cannot block regeneration.
        with tempfile.TemporaryDirectory() as build:
            project = Path(build)
            (project / "settings.gradle.kts").touch()
            subprocess.run(["./gradlew", "-p", build, "wrapper", "--gradle-version", version,
                            "--gradle-distribution-sha256-sum", checksum], check=True, stdout=sys.stderr)
            for file in ("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar"):
                Path(file).write_bytes((project / file).read_bytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--integrate", action="store_true", help="resolve from the remote default branch, run CI and integrate")
    mode.add_argument("--apply", action="store_true", help="apply updates to the current checkout")
    args = parser.parse_args()
    root = Path(subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip())
    with tempfile.TemporaryDirectory() as tmp:
        tree = Path(tmp) / "repo"
        if args.integrate:
            repo = subprocess.check_output(["gh", "repo", "view", "--json", "nameWithOwner",
                                            "--jq", ".nameWithOwner"], text=True).strip()
            subprocess.run(["gh", "repo", "clone", repo, str(tree), "--", "--depth", "1"], check=True)
        else:
            subprocess.run(["git", "clone", "--quiet", "--no-local", str(root), str(tree)], check=True)
        os.chdir(tree)
        update_catalog()
        update_rust()
        update_actions()
        update_wrapper()
        subprocess.run(["git", "diff", "--check"], check=True)
        if args.integrate:
            subprocess.run(["bash", str(root / "scripts/integrate-dependencies.sh")], check=True)
            return
        patch = subprocess.check_output(["git", "diff", "--binary"])
        os.chdir(root)
        if patch and args.apply:
            subprocess.run(["git", "apply", "--binary", "-"], input=patch, check=True)
        elif patch:
            sys.stdout.buffer.write(patch)
        else:
            print("All checked dependencies are current.", file=sys.stderr)


if __name__ == "__main__":
    main()
