"""Build a .spmod against the SPW installation that will load it."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import urllib.request
import zipfile

from bundle_runtime import build_runtime, download_verified, sha256

ROOT = Path(__file__).resolve().parents[1]
BUILD_DIR = ROOT / "build"
VERSION = "1.1.2-dev.18"
PLUGIN_ID = "com.jethuit.spw.automix"
SALTUI_VERSION = "3.1.0-alpha02"
PROGUARD_VERSION = "7.9.1"
PROGUARD_ZIP_SHA256 = "159a5c81f7a293520496b5896e3a2b8d56dff9d8d168b893188fb1a12525c4bb"
PROGUARD_JAR_SHA256 = "cf36e761a28b4029b9b950880b0c09004eaae70727840e5c65cdc70d381e379d"

MAVEN_CENTRAL = "https://repo1.maven.org/maven2"
GOOGLE_MAVEN = "https://dl.google.com/dl/android/maven2"
JUMP3R_URL = "https://repo.maven.apache.org/maven2/de/sciss/jump3r/1.0.5"


def mp3_encoder() -> tuple[Path, Path]:
    cache = BUILD_DIR / "build-tools/mp3"
    cache.mkdir(parents=True, exist_ok=True)
    jar = download_verified(cache, "jump3r-1.0.5.jar", f"{JUMP3R_URL}/jump3r-1.0.5.jar",
                            "89a5894eee514f9e86a61f01d59b2665af6eddcc25b01accc86514bae16f0054")
    sources = download_verified(cache, "jump3r-1.0.5-sources.jar", f"{JUMP3R_URL}/jump3r-1.0.5-sources.jar",
                                "bbd353fcb01d6192b7faf00939cbb4f65e31c6911de4972007af0dd9775614e9")
    return jar, sources

SALTUI_ARTIFACTS = (
    (MAVEN_CENTRAL, "io.github.moriafly", "salt-ui-desktop", SALTUI_VERSION),
    (MAVEN_CENTRAL, "io.github.moriafly", "salt-core-desktop", SALTUI_VERSION),
    (MAVEN_CENTRAL, "io.github.moriafly", "salt-adaptive-window-desktop", SALTUI_VERSION),
    (GOOGLE_MAVEN, "androidx.graphics", "graphics-shapes-desktop", "1.0.1"),
    (GOOGLE_MAVEN, "androidx.collection", "collection-jvm", "1.7.0"),
    (MAVEN_CENTRAL, "dev.chrisbanes.haze", "haze-jvm", "2.1.0"),
    (MAVEN_CENTRAL, "dev.chrisbanes.haze", "haze-blur-jvm", "2.1.0"),
    (MAVEN_CENTRAL, "dev.chrisbanes.haze", "haze-blur-materials-jvm", "2.1.0"),
    (MAVEN_CENTRAL, "dev.chrisbanes.haze", "haze-glass-jvm", "2.1.0"),
    (MAVEN_CENTRAL, "dev.chrisbanes.haze", "haze-utils-jvm", "2.1.0"),
)


def ensure_saltui_jars(cache_dir: Path) -> list[Path]:
    cache_dir.mkdir(parents=True, exist_ok=True)
    opener = urllib.request.build_opener()
    opener.addheaders = [("User-Agent", "Mozilla/5.0")]
    jars: list[Path] = []
    for repo, group, artifact, version in SALTUI_ARTIFACTS:
        jar = cache_dir / f"{artifact}-{version}.jar"
        if not jar.exists() or jar.stat().st_size == 0:
            url = f"{repo}/{group.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}.jar"
            print(f"Downloading {url}", flush=True)
            with tempfile.TemporaryDirectory(prefix=f"{artifact}-", dir=cache_dir) as work:
                part = Path(work) / jar.name
                with opener.open(url, timeout=180) as response, part.open("wb") as handle:
                    shutil.copyfileobj(response, handle)
                # Another build can finish the same download while this one is running.
                if not jar.exists() or jar.stat().st_size == 0:
                    part.replace(jar)
        jars.append(jar)
    return jars


def ensure_shaded_jars(java: str | Path, kotlin: Path, raw_jars: list[Path], shaded_dir: Path) -> list[Path]:
    shaded_dir.mkdir(parents=True, exist_ok=True)
    shader = ROOT / "tools/ShadeSaltUi.java"
    shader_mtime = shader.stat().st_mtime
    stale: list[Path] = []
    shaded: list[Path] = []
    for raw in raw_jars:
        target = shaded_dir / raw.name
        shaded.append(target)
        if not target.exists() or target.stat().st_mtime < max(raw.stat().st_mtime, shader_mtime):
            stale.append(raw)
    if stale:
        subprocess.run([str(java), "-Dfile.encoding=UTF-8", "-cp", str(kotlin / "*"),
                        str(shader), "--jars", str(shaded_dir), *map(str, stale)], check=True)
    return shaded


def ensure_proguard() -> Path:
    cache = BUILD_DIR / "build-tools"
    cache.mkdir(parents=True, exist_ok=True)
    name = f"proguard-{PROGUARD_VERSION}"
    jar = cache / f"{name}.jar"
    if not jar.is_file() or sha256(jar) != PROGUARD_JAR_SHA256:
        url = f"https://github.com/Guardsquare/proguard/releases/download/v{PROGUARD_VERSION}/{name}.zip"
        distribution = download_verified(cache, f"{name}.zip", url, PROGUARD_ZIP_SHA256)
        with zipfile.ZipFile(distribution) as archive, tempfile.TemporaryDirectory(dir=cache) as temp:
            part = Path(temp) / jar.name
            with archive.open(f"{name}/lib/proguard.jar") as source, part.open("wb") as output:
                shutil.copyfileobj(source, output)
            if sha256(part) != PROGUARD_JAR_SHA256:
                raise ValueError("ProGuard JAR checksum mismatch")
            part.replace(jar)
    return jar


def shrink_dependencies(java: Path, library_java: Path, work: Path, classes: Path, host: Path, index: Path, encoder: Path,
                        shaded_jars: list[Path]) -> Path:
    """Keep plugin entry points and internal APIs as roots and package reachable shaded bytecode."""
    java_home = library_java.parent.parent
    jmods = sorted((java_home / "jmods").glob("*.jmod"))
    if jmods:
        java_libraries = [f"-libraryjars '{path.as_posix()}'(!**.jar;!module-info.class)" for path in jmods]
    else:
        # Some JDK 25 distributions provide only the modular runtime image.
        jimage = java_home / "bin/jimage.exe"
        modules = java_home / "lib/modules"
        if not jimage.is_file() or not modules.is_file():
            raise SystemExit("ProGuard needs a full JDK 25. Set AUTOMIX_BUILD_JAVA to its java.exe.")
        runtime_classes = work / "jrt"
        subprocess.run([str(jimage), "extract", "--include", "glob:/java.*/**.class,glob:/jdk.unsupported/**.class",
                        f"--dir={runtime_classes}", str(modules)], check=True)
        java_libraries = [f"-libraryjars '{path.as_posix()}'(!module-info.class)"
                          for path in sorted(runtime_classes.iterdir())]
    shrunk = work / "shrunk.jar"
    rules = work / "proguard.pro"
    inputs = [classes, *shaded_jars]
    rules.write_text("\n".join([
        *[f"-injars '{path.as_posix()}'(**.class)" for path in inputs],
        f"-outjars '{shrunk.as_posix()}'",
        *[f"-libraryjars '{path.as_posix()}'" for path in (host, index, encoder)],
        *java_libraries,
        "-dontoptimize",
        "-dontobfuscate",
        "-keepattributes *",
        "-dontnote",
        # The obfuscated host archive omits some optional upstream Compose and desktop integrations.
        "-dontwarn androidx.**,kotlin.**,kotlinx.**,org.jetbrains.**,org.intellij.**,org.jspecify.annotations.**",
        "-keep class !automix.shaded.**,automix.** { *; }",
        "",
    ]), encoding="utf-8")
    subprocess.run([str(java), "-Dfile.encoding=UTF-8", "-jar", str(ensure_proguard()), f"@{rules}"], check=True)

    output = work / "automix-desktop-dependencies.jar"
    with zipfile.ZipFile(shrunk) as source, zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as dest:
        resource_classes = []
        for name in source.namelist():
            if not name.startswith("automix/shaded/") or not name.endswith(".class"):
                continue
            data = source.read(name)
            dest.writestr(name, data)
            if "/generated/resources/" in name:
                resource_classes.append(data)
        for path in shaded_jars:
            with zipfile.ZipFile(path) as archive:
                for name in archive.namelist():
                    if name.startswith("composeResources/") and not name.endswith("/"):
                        if any(name.encode("utf-8") in data for data in resource_classes):
                            dest.writestr(name, archive.read(name))
                    elif name.startswith("META-INF/") and "LICENSE" in name.upper():
                        dest.writestr(name, archive.read(name))
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--toolchain", type=Path, default=ROOT.parent / "spw status/build/tools")
    parser.add_argument("--host", type=Path, default=Path("E:/SteamLibrary/steamapps/common/Salt Player for Windows/app/ffmpeg-x64.dll"))
    parser.add_argument("--output-dir", type=Path, default=BUILD_DIR / "libs", help="Directory for the install package")
    args = parser.parse_args()
    tools = args.toolchain.resolve()
    kotlin = tools / "kotlin/kotlinc/lib"
    bundled_java = next((tools / "jdk25").glob("*/bin/java.exe"), None)
    custom_java = os.environ.get("AUTOMIX_BUILD_JAVA")
    java_path = custom_java or shutil.which("java") or bundled_java
    if not java_path:
        raise SystemExit("Java not found. Set AUTOMIX_BUILD_JAVA to a JDK's java executable.")
    java = Path(java_path).resolve()
    out = args.output_dir.resolve() / f"SPW-AutoMix-v{VERSION}.spmod"
    out.parent.mkdir(parents=True, exist_ok=True)
    if out.exists():
        raise SystemExit(f"Version already built: {out}")
    encoder, encoder_sources = mp3_encoder()
    salt_cache = BUILD_DIR / "saltui-cache" / SALTUI_VERSION
    raw_salt_jars = ensure_saltui_jars(salt_cache)
    shaded_salt_jars = ensure_shaded_jars(java, kotlin, raw_salt_jars, salt_cache / "shaded")
    with tempfile.TemporaryDirectory(prefix="automix-", dir=BUILD_DIR) as work:
        work = Path(work)
        host = work / "host.jar"
        shutil.copyfile(args.host, host)
        classes = work / "classes"
        index = work / "compose-index.jar"
        subprocess.run([str(java), "-Dfile.encoding=UTF-8", "-cp", str(kotlin / "*"), str(ROOT / "tools/RestoreComposeIndex.java"), str(host), str(index)], check=True)
        cp = os.pathsep.join(map(str, [kotlin / "kotlin-stdlib.jar", *raw_salt_jars, encoder, index, host]))
        subprocess.run([str(java), "-cp", str(kotlin / "*"), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-opt-in=com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi", "-no-stdlib", "-classpath", cp, f"-Xplugin={kotlin / 'compose-compiler-plugin.jar'}",
                        "-jvm-target", "25", "-d", str(classes), *map(str, sorted((ROOT / "plugin/src").glob("*.kt")))], check=True)
        subprocess.run([str(java), "-Dfile.encoding=UTF-8", "-cp", str(kotlin / "*"), str(ROOT / "tools/ShadeSaltUi.java"), "--dir", str(classes)], check=True)
        dependencies = shrink_dependencies(java, java if custom_java else bundled_java or java, work, classes, host, index, encoder, shaded_salt_jars)
        shutil.copytree(ROOT / "plugin/resources", classes, dirs_exist_ok=True)
        shutil.copyfile(ROOT / "LICENSE", classes / "META-INF/LICENSE-AutoMix")
        runtime = work / "automix-runtime.zip"
        digest = build_runtime(BUILD_DIR / "runtime-downloads", runtime)
        (classes / "automix-runtime.sha256").write_text(digest + "\n", encoding="ascii")
        manifest = ["Manifest-Version: 1.0", "Plugin-Class: automix.MainPlugin",
                    f"Plugin-Id: {PLUGIN_ID}", f"Plugin-Version: {VERSION}", "Plugin-Name: AutoMix",
                    "Plugin-Provider: Jethuit", "Plugin-Description: Dual-track transition editor for SPW",
                    "Plugin-Has-Config: true", "Plugin-Permissions: library-read,class-transform"]
        with zipfile.ZipFile(work / "plugin.zip", "w", zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n")
            archive.writestr("classes/META-INF/MANIFEST.MF", "\r\n".join(manifest) + "\r\n\r\n")
            for file in classes.rglob("*"):
                if file.is_file():
                    archive.write(file, "classes/" + file.relative_to(classes).as_posix())
            archive.write(dependencies, "lib/" + dependencies.name, compress_type=zipfile.ZIP_STORED)
            # Ship the unmodified LGPL library separately from plugin bytecode.
            archive.write(encoder, "lib/" + encoder.name, compress_type=zipfile.ZIP_STORED)
            archive.write(encoder_sources, "classes/META-INF/jump3r-1.0.5-sources.zip", compress_type=zipfile.ZIP_STORED)
            archive.write(runtime, "classes/automix-runtime.zip", compress_type=zipfile.ZIP_STORED)
        with (work / "plugin.zip").open("rb") as src, out.open("xb") as dest:
            shutil.copyfileobj(src, dest)
    print(out)


if __name__ == "__main__":
    main()
