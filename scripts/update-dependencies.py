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
import time
import tomllib
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET


@functools.cache
def read(url):
    request = urllib.request.Request(url, headers={"User-Agent": "VireoLumaTV-maintenance"})
    for attempt in range(4):
        try:
            with urllib.request.urlopen(request, timeout=45) as response:
                return response.read()
        except urllib.error.HTTPError as exc:
            if exc.code not in (429, 500, 502, 503, 504) or attempt == 3:
                raise
            retry_after = exc.headers.get("Retry-After") if exc.headers else None
            delay = int(retry_after) if retry_after and retry_after.isdigit() else 2 ** (attempt + 1)
            time.sleep(min(delay, 30))
        except (urllib.error.URLError, TimeoutError):
            if attempt == 3:
                raise
            time.sleep(2 ** (attempt + 1))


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


def maven_latest(url):
    return latest(e.text for e in ET.fromstring(read(url)).findall("./versioning/versions/version"))


def plugin_metadata_url(plugin_id):
    if plugin_id.startswith("androidx."):
        base = "https://dl.google.com/dl/android/maven2"
    else:
        base = "https://plugins.gradle.org/m2"
    path = plugin_id.replace(".", "/")
    return f"{base}/{path}/{plugin_id}.gradle.plugin/maven-metadata.xml"


def android_versions(changes):
    index = ET.fromstring(read("https://dl.google.com/android/repository/repository2-3.xml"))
    paths = [p.attrib["path"] for p in index.findall("remotePackage")
             if p.find("channelRef") is None or p.find("channelRef").get("ref") == "channel-0"]
    tools = latest(p.split(";")[1] for p in paths if p.startswith("cmdline-tools;"))
    ci = Path(".github/workflows/ci.yml")
    workflow = ci.read_text()
    old = re.search(r"--install 'cmdline-tools;([\d.]+)'", workflow)[1]
    if numbers(tools) < numbers(old):
        raise ValueError(f"Older Android command-line tools: {tools}")
    if tools != old:
        ci.write_text(workflow.replace(f"cmdline-tools;{old}'", f"cmdline-tools;{tools}'")
                      .replace(f"ln -s {old} ", f"ln -s {tools} "))
        changes.append(f"Android cmdline-tools: {old} -> {tools}")
    ndk = latest(p.split(";")[1] for p in paths if p.startswith("ndk;"))
    platform = latest(p.removeprefix("platforms;android-") for p in paths if p.startswith("platforms;android-"))
    major, _, minor = platform.partition(".")
    return {"android-ndk": ndk, "android-compileSdk": major,
            "android-compileSdkMinor": minor or "0", "android-targetSdk": major}


def update_catalog(changes):
    path = Path("gradle/libs.versions.toml")
    text = path.read_text()
    catalog = tomllib.loads(text)
    found = android_versions(changes)
    coords = [("agp", "com.android.tools.build", "gradle"),
              ("ksp", "com.google.devtools.ksp", "symbol-processing-gradle-plugin")]
    coords.extend((lib["version"]["ref"], lib["group"], lib["name"])
                  for lib in catalog["libraries"].values() if "version" in lib)
    for key, group, name in coords:
        base = ("https://dl.google.com/dl/android/maven2"
                if group.startswith(("androidx.", "com.android.", "com.google.android."))
                else "https://repo.maven.apache.org/maven2")
        url = f"{base}/{group.replace('.', '/')}/{name}/maven-metadata.xml"
        version = maven_latest(url)
        if key in found and found[key] != version:
            raise ValueError(f"Inconsistent versions for shared pin {key}")
        found[key] = version
    for plugin in catalog.get("plugins", {}).values():
        if "version" not in plugin or not isinstance(plugin["version"], dict) or "ref" not in plugin["version"]:
            continue
        key = plugin["version"]["ref"]
        if key in found:
            continue
        found[key] = maven_latest(plugin_metadata_url(plugin["id"]))
    for key, old in catalog["versions"].items():
        if key == "android-minSdk":
            continue
        new = found[key]
        if key == "android-compileSdkMinor" and found["android-compileSdk"] != catalog["versions"]["android-compileSdk"]:
            # Minor API levels restart at zero for each new major SDK.
            text = text.replace(f'{key} = "{old}"', f'{key} = "{new}"')
        else:
            text = replace_pin(text, key, old, new)
        if new != old:
            changes.append(f"{key}: {old} -> {new}")
    path.write_text(text)


def update_settings_plugins(changes):
    path = Path("settings.gradle.kts")
    if not path.exists():
        return
    text = path.read_text()
    pattern = r'(id\("([\w.-]+)"\)\s+version\s+")(\d+(?:\.\d+)*)(")'

    def substitute(match):
        plugin_id, old = match[2], match[3]
        new = maven_latest(plugin_metadata_url(plugin_id))
        if numbers(new) < numbers(old):
            raise ValueError(f"Registry offered older {plugin_id}: {new} < {old}")
        if new != old:
            changes.append(f"{plugin_id}: {old} -> {new}")
        return f"{match[1]}{new}{match[4]}"

    path.write_text(re.sub(pattern, substitute, text))


def update_rust(changes):
    stable = tomllib.loads(read("https://static.rust-lang.org/dist/channel-rust-stable.toml").decode())
    path = Path("rust-toolchain.toml")
    text = path.read_text()
    old_rust = tomllib.loads(text)["toolchain"]["channel"]
    new_rust = stable["pkg"]["rust"]["version"].split()[0]
    path.write_text(replace_pin(text, "channel", old_rust, new_rust))
    if new_rust != old_rust:
        changes.append(f"Rust: {old_rust} -> {new_rust}")
    path = Path("native/adblock-jni/Cargo.toml")
    text = path.read_text()
    manifest = tomllib.loads(text)
    for section in ("dependencies", "dev-dependencies", "build-dependencies"):
        for name, spec in manifest.get(section, {}).items():
            crate = name.lower()
            prefix = ("1" if len(crate) == 1 else "2" if len(crate) == 2 else
                      f"3/{crate[0]}" if len(crate) == 3 else f"{crate[:2]}/{crate[2:4]}")
            entries = map(json.loads, read(f"https://index.crates.io/{prefix}/{crate}").splitlines())
            version = latest(e["vers"] for e in entries if not e["yanked"])
            old_ver = spec if isinstance(spec, str) else spec["version"]
            text = replace_pin(text, name, old_ver, version)
            if version != old_ver:
                changes.append(f"crate {name}: {old_ver} -> {version}")
    path.write_text(text)
    lock_path = path.parent / "Cargo.lock"
    before_lock = lock_path.read_text() if lock_path.exists() else ""
    subprocess.run(["cargo", "update", "--manifest-path", str(path)], check=True)
    after_lock = lock_path.read_text() if lock_path.exists() else ""
    if after_lock != before_lock and not any(c.startswith("crate ") for c in changes):
        changes.append("Cargo.lock: dependencias transitivas de Rust actualizadas")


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


def update_actions(changes):
    pattern = r'(uses:\s+)([\w.-]+/[\w.-]+)(/[\w./-]+)?@([a-f0-9]{40})\s+# (v[\d.]+)'
    updated = {}

    def substitute(m):
        tag, sha = action_release(m[2])
        if numbers(tag[1:]) < numbers(m[5][1:]):
            raise ValueError(f"Older release for {m[2]}")
        if tag != m[5] or sha != m[4]:
            updated[m[2]] = (m[5], tag)
        return f"{m[1]}{m[2]}{m[3] or ''}@{sha} # {tag}"

    for path in sorted(Path(".github/workflows").glob("*.y*ml")):
        path.write_text(re.sub(pattern, substitute, path.read_text()))
    for repo, (old_tag, new_tag) in updated.items():
        changes.append(f"GitHub Action {repo}: {old_tag} -> {new_tag}")


def update_wrapper(changes):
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
        changes.append(f"Gradle wrapper: {old} -> {version}")


def prepare_release(summary_file=None):
    gradle_path = Path("app/build.gradle.kts")
    gradle_text = gradle_path.read_text()
    code_match = re.search(r"(?m)^(\s*versionCode\s*=\s*)(\d+)\s*$", gradle_text)
    name_match = re.search(r'(?m)^(\s*versionName\s*=\s*")(\d+)\.(\d+)\.(\d+)("\s*)$', gradle_text)
    if not code_match or not name_match:
        raise ValueError("Could not locate versionCode/versionName in app/build.gradle.kts")
    new_code = int(code_match[2]) + 1
    new_version = f"{name_match[2]}.{name_match[3]}.{int(name_match[4]) + 1}"
    gradle_text, code_count = re.subn(
        r"(?m)^(\s*versionCode\s*=\s*)\d+(\s*)$",
        lambda m: f"{m[1]}{new_code}{m[2]}",
        gradle_text,
    )
    gradle_text, name_count = re.subn(
        r'(?m)^(\s*versionName\s*=\s*")\d+\.\d+\.\d+("\s*)$',
        lambda m: f"{m[1]}{new_version}{m[2]}",
        gradle_text,
    )
    if code_count != 1 or name_count != 1:
        raise ValueError("Expected unique versionCode and versionName declarations")
    gradle_path.write_text(gradle_text)

    notes_path = Path("RELEASE_NOTES.md")
    notes_text = notes_path.read_text() if notes_path.exists() else ""
    summary_lines = []
    if summary_file and Path(summary_file).is_file():
        summary_lines = [line.strip() for line in Path(summary_file).read_text().splitlines() if line.strip()]
    bullets = "\n".join(f"- {line}" for line in summary_lines) if summary_lines else "- Actualiza dependencias y herramientas de compilación a sus últimas versiones estables."
    header = (
        f"# VireoLumaTV {new_version}\n\n"
        "Actualiza dependencias y herramientas de compilación a sus últimas versiones estables.\n\n"
        f"{bullets}\n\n"
        "Compatible con Android 7.0 o superior. El modo incógnito requiere Android 9 o superior. Instala el APK de tu arquitectura sobre la versión existente para conservar los datos.\n\n"
    )
    notes_path.write_text(header + notes_text.lstrip("\n"))
    print(new_version)
    return new_version


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--integrate", action="store_true", help="resolve from the remote default branch, run CI and integrate")
    mode.add_argument("--apply", action="store_true", help="apply updates to the current checkout")
    mode.add_argument("--prepare-release", action="store_true", help="bump patch version and prepend RELEASE_NOTES.md")
    parser.add_argument("--summary-file", help="optional path to read or write the human-readable update summary")
    args = parser.parse_args()
    if args.prepare_release:
        prepare_release(args.summary_file)
        return
    root = Path(subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip())
    changes = []
    with tempfile.TemporaryDirectory() as tmp:
        tree = Path(tmp) / "repo"
        if args.integrate:
            repo = subprocess.check_output(["gh", "repo", "view", "--json", "nameWithOwner",
                                            "--jq", ".nameWithOwner"], text=True).strip()
            subprocess.run(["gh", "repo", "clone", repo, str(tree), "--", "--depth", "1"], check=True)
        else:
            subprocess.run(["git", "clone", "--quiet", "--no-local", str(root), str(tree)], check=True)
        os.chdir(tree)
        update_catalog(changes)
        update_settings_plugins(changes)
        update_rust(changes)
        update_actions(changes)
        update_wrapper(changes)
        subprocess.run(["git", "diff", "--check"], check=True)
        if args.summary_file:
            Path(args.summary_file).write_text("\n".join(changes) + ("\n" if changes else ""))
        if args.integrate:
            env = os.environ.copy()
            if args.summary_file:
                env["DEPENDENCY_SUMMARY_FILE"] = args.summary_file
            subprocess.run(["bash", str(root / "scripts/integrate-dependencies.sh")], check=True, env=env)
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
