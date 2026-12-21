#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""安装 APK 到 MIUI 手机：自动点掉「USB安装提示」里的“继续安装”。

用法:
  python install_miui.py <apk> [-s <serial>]

说明:
  MIUI 在 USB 安装时会弹出约 12 秒的确认框（package com.miui.securitycenter /
  AdbInstallActivity）。本脚本后台启动 adb install，检测到该弹窗后
  用 uiautomator 抓控件并点击“继续安装”，最后输出安装结果。
  仅依赖 adb 与 Python 标准库；会临时写 /sdcard/sw_ui.xml。
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

for _stream in (sys.stdout, sys.stderr):
    try:
        _stream.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

REMOTE_XML = "/sdcard/sw_ui.xml"


def make_adb(serial):
    return ["adb"] + (["-s", serial] if serial else [])


def run(adb, args, timeout=20):
    proc = subprocess.run(adb + args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=timeout)
    return proc.stdout.decode("utf-8", "replace")


def main():
    parser = argparse.ArgumentParser(description="安装 APK 并自动确认 MIUI 的 USB 安装弹窗")
    parser.add_argument("apk")
    parser.add_argument("-s", "--serial", default=None)
    parser.add_argument("--timeout", type=float, default=90.0, help="总等待秒数，默认 90")
    ns = parser.parse_args()
    adb = make_adb(ns.serial)

    proc = subprocess.Popen(
        adb + ["install", "-r", ns.apk],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    started = time.time()

    # 1) 等确认页出现
    while proc.poll() is None and time.time() - started < 25:
        try:
            if "AdbInstallActivity" in run(adb, ["shell", "dumpsys", "window"]):
                print(f"检测到 MIUI 安装确认弹窗（{time.time() - started:.1f}s）")
                break
        except subprocess.TimeoutExpired:
            pass
        time.sleep(0.12)

    # 2) 抓弹窗控件并点「继续安装」
    tapped = False
    while proc.poll() is None and time.time() - started < ns.timeout and not tapped:
        try:
            run(adb, ["shell", "uiautomator", "dump", REMOTE_XML], timeout=20)
            xml = run(adb, ["exec-out", "cat", REMOTE_XML], timeout=20)
        except subprocess.TimeoutExpired:
            continue
        start = xml.find("<?xml")
        if start < 0:
            continue
        try:
            root = ET.fromstring(xml[start:])
        except ET.ParseError:
            continue
        for node in root.iter("node"):
            text = (node.get("text") or "") + (node.get("content-desc") or "")
            if "继续安装" in text:
                match = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
                if match:
                    x1, y1, x2, y2 = map(int, match.groups())
                    cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
                    subprocess.run(adb + ["shell", "input", "tap", str(cx), str(cy)])
                    print(f"已点击「继续安装」 @ ({cx}, {cy})，用时 {time.time() - started:.1f}s")
                    tapped = True
                    break

    try:
        output = proc.communicate(timeout=ns.timeout)[0] or ""
    except subprocess.TimeoutExpired:
        proc.kill()
        output = "安装超时"
    tail = output.strip().splitlines()[-1] if output.strip() else ""
    print(f"安装结果: {tail}")
    if not tapped and "Success" not in output:
        print("提示: 若失败，请确认开发者选项里「USB安装」已开启；或直接看手机屏幕手动点「继续安装」", file=sys.stderr)
        sys.exit(1)
    if "Success" not in output:
        sys.exit(1)


if __name__ == "__main__":
    main()
