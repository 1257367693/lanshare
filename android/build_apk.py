# -*- coding: utf-8 -*-
"""
无需 Android Studio / Gradle 的 APK 构建脚本。

依赖（下载一次即可）：
  JDK 17、Android SDK build-tools 34.0.0、platforms/android-34

用法：
  python build_apk.py                 # 自动在 _tools/ 或环境变量里找 SDK
  python build_apk.py --sdk D:/sdk    # 指定 SDK 根目录
"""
import argparse
import glob
import os
import shutil
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
APP = os.path.join(HERE, "app", "src", "main")
BUILD = os.path.join(HERE, "build")

BT_VERSION = "34.0.0"
PLATFORM = "android-34"


def log(msg):
    print(msg, flush=True)


def run(cmd, **kw):
    log("  $ " + " ".join(os.path.basename(c) if i == 0 else c for i, c in enumerate(cmd)))
    p = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", **kw)
    if p.returncode != 0:
        log(p.stdout[-4000:] if p.stdout else "")
        log(p.stderr[-4000:] if p.stderr else "")
        raise SystemExit("命令失败：%s" % cmd[0])
    if p.stderr.strip() and "warning" not in p.stderr.lower():
        log("    " + p.stderr.strip()[:800])
    return p


def find_sdk(explicit):
    cands = []
    if explicit:
        cands.append(explicit)
    if os.environ.get("ANDROID_SDK_ROOT"):
        cands.append(os.environ["ANDROID_SDK_ROOT"])
    if os.environ.get("ANDROID_HOME"):
        cands.append(os.environ["ANDROID_HOME"])
    cands.append(os.path.join(HERE, "..", "..", "_tools", "sdk"))
    cands.append(os.path.join(os.path.expanduser("~"), "AppData", "Local", "Android", "Sdk"))
    for c in cands:
        c = os.path.abspath(c)
        if os.path.isdir(os.path.join(c, "platforms", PLATFORM)):
            return c
    raise SystemExit("未找到 Android SDK（需要 platforms/%s），请用 --sdk 指定" % PLATFORM)


def find_java(sdk):
    for c in [os.environ.get("JAVA_HOME"), os.path.join(HERE, "..", "..", "_tools")]:
        if not c:
            continue
        c = os.path.abspath(c)
        if os.path.isfile(os.path.join(c, "bin", "java.exe")):
            return c
        for sub in sorted(glob.glob(os.path.join(c, "jdk*"))):
            if os.path.isfile(os.path.join(sub, "bin", "java.exe")):
                return sub
    raise SystemExit("未找到 JDK，请设置 JAVA_HOME")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sdk")
    ap.add_argument("--out", default=os.path.join(HERE, "dist"))
    args = ap.parse_args()

    sdk = find_sdk(args.sdk)
    java_home = find_java(sdk)
    bt = os.path.join(sdk, "build-tools", BT_VERSION)
    android_jar = os.path.join(sdk, "platforms", PLATFORM, "android.jar")
    env = dict(os.environ, JAVA_HOME=java_home, PATH=os.path.join(java_home, "bin") + os.pathsep + os.environ.get("PATH", ""))

    log("SDK      %s" % sdk)
    log("JDK      %s" % java_home)

    # 0) 把网页装进 APK：本机当主机时由内置服务端直接提供这些文件
    assets_web = os.path.join(APP, "assets", "web")
    shutil.rmtree(assets_web, ignore_errors=True)
    shutil.copytree(os.path.join(HERE, "..", "web"), assets_web)
    log("网页资源   %s" % assets_web)

    shutil.rmtree(BUILD, ignore_errors=True)
    res_out = os.path.join(BUILD, "res")
    gen = os.path.join(BUILD, "gen")
    classes = os.path.join(BUILD, "classes")
    dex = os.path.join(BUILD, "dex")
    for d in (res_out, gen, classes, dex):
        os.makedirs(d, exist_ok=True)

    # 1) 编译资源
    log("[1/6] aapt2 compile")
    run([os.path.join(bt, "aapt2.exe"), "compile", "--dir", os.path.join(APP, "res"), "-o", res_out], env=env)

    # 2) 链接资源 + 生成 R.java；assets 直接打进 APK
    log("[2/6] aapt2 link")
    # aapt2 要求 manifest 带 package，AGP 则要求不能带（由 namespace 注入），
    # 因此这里生成一份临时副本，保持 Gradle 工程可原样导入 Android Studio。
    manifest = os.path.join(BUILD, "AndroidManifest.xml")
    with open(os.path.join(APP, "AndroidManifest.xml"), "r", encoding="utf-8") as f:
        raw = f.read()
    raw = raw.replace('<manifest xmlns:android="http://schemas.android.com/apk/res/android"',
                      '<manifest xmlns:android="http://schemas.android.com/apk/res/android"\n    package="com.lanshare.app"', 1)
    with open(manifest, "w", encoding="utf-8") as f:
        f.write(raw)
    flats = []
    for root, _, files in os.walk(res_out):
        for f in files:
            if f.endswith(".flat"):
                flats.append(os.path.join(root, f))
    assets = os.path.join(APP, "assets")
    link = [
        os.path.join(bt, "aapt2.exe"), "link",
        "-o", os.path.join(BUILD, "base.apk"),
        "-I", android_jar,
        "--manifest", manifest,
        "--java", gen,
        "--min-sdk-version", "23",
        "--target-sdk-version", "34",
        "--version-code", "1",
        "--version-name", "1.0",
        "--auto-add-overlay",
    ]
    if os.path.isdir(assets):
        link += ["-A", assets]
    run(link + flats, env=env)

    # 3) 编译 Java
    log("[3/6] javac")
    srcs = sorted(glob.glob(os.path.join(APP, "java", "**", "*.java"), recursive=True))
    srcs += sorted(glob.glob(os.path.join(gen, "**", "*.java"), recursive=True))
    # core-lambda-stubs 提供 java.lang.invoke.LambdaMetafactory，否则 lambda 无法编译
    lambda_stubs = os.path.join(bt, "core-lambda-stubs.jar")
    boot_cp = android_jar + (os.pathsep + lambda_stubs if os.path.isfile(lambda_stubs) else "")
    run([os.path.join(java_home, "bin", "javac.exe"),
         "-encoding", "UTF-8", "-nowarn",
         "-source", "8", "-target", "8",
         "-bootclasspath", boot_cp,
         "-d", classes] + srcs, env=env)

    # 4) 转 dex
    log("[4/6] d8")
    class_files = sorted(glob.glob(os.path.join(classes, "**", "*.class"), recursive=True))
    run([os.path.join(bt, "d8.bat"), "--min-api", "23", "--lib", android_jar,
         "--output", dex] + class_files, env=env)

    # 5) 把 classes.dex 塞进 APK
    log("[5/6] 打包 dex")
    unaligned = os.path.join(BUILD, "unaligned.apk")
    shutil.copyfile(os.path.join(BUILD, "base.apk"), unaligned)
    dex_file = os.path.join(dex, "classes.dex")
    with zipfile.ZipFile(unaligned, "a", zipfile.ZIP_DEFLATED) as z:
        z.write(dex_file, "classes.dex")
    aligned = os.path.join(BUILD, "aligned.apk")
    run([os.path.join(bt, "zipalign.exe"), "-p", "-f", "4", unaligned, aligned], env=env)

    # 6) 签名（自带 debug 证书，首次自动生成，可直接安装）
    log("[6/6] apksigner")
    ks = os.path.join(HERE, "debug.keystore")
    if not os.path.isfile(ks):
        run([os.path.join(java_home, "bin", "keytool.exe"), "-genkeypair",
             "-keystore", ks, "-alias", "androiddebugkey",
             "-storepass", "android", "-keypass", "android",
             "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
             "-dname", "CN=LAN Share, O=LANShare, C=CN"], env=env)
    os.makedirs(args.out, exist_ok=True)
    apk = os.path.join(args.out, "LanShare.apk")
    run([os.path.join(bt, "apksigner.bat"), "sign",
         "--ks", ks, "--ks-key-alias", "androiddebugkey",
         "--ks-pass", "pass:android", "--key-pass", "pass:android",
         "--min-sdk-version", "23",
         "--out", apk, aligned], env=env)
    run([os.path.join(bt, "apksigner.bat"), "verify", "--verbose", apk], env=env)

    size = os.path.getsize(apk) / 1024.0
    log("")
    log("构建完成：%s  (%.0f KB)" % (apk, size))
    return 0


if __name__ == "__main__":
    sys.exit(main())
