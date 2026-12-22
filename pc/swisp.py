#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""ScriptWisp PC 侧工具链（仅用 Python 标准库）。

命令:
  python swisp.py devices
  python swisp.py caps [--json]
  python swisp.py dump [--json] [--all]
  python swisp.py shot out.png
  python swisp.py snapshot login-page
  python swisp.py validate scripts/login-flow.json
  python swisp.py push scripts/login-flow.json
  python swisp.py status
  python swisp.py run login-flow [--set key=value ...] [--timeout 180] [--json]
  python swisp.py logs [--json]

设备选择: 在任意子命令后加 -s <serial>，只有一台在线设备时可省略。
"""
from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CONTRACT_PATH = ROOT / "contract" / "capabilities.json"
PAGES_DIR = ROOT / "pages"
APP_PACKAGE = "io.github.sylphinford.scriptwisp"
DEVICE_SCRIPTS_DIR = f"/sdcard/Android/data/{APP_PACKAGE}/files/scripts"
REMOTE_UI_XML = "/sdcard/scriptwisp_ui.xml"
DEBUG_PORT = 8765

for _stream in (sys.stdout, sys.stderr):
    try:
        _stream.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

_MISSING = object()


class AdbError(RuntimeError):
    pass


# --------------------------------------------------------------------------- adb


def _adb_cmd(serial, *args):
    return ["adb"] + (["-s", serial] if serial else []) + list(args)


def adb_run(serial, *args, binary=False, timeout=60):
    try:
        proc = subprocess.run(
            _adb_cmd(serial, *args), stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout
        )
    except FileNotFoundError:
        raise AdbError("找不到 adb，请确认 Android platform-tools 已在 PATH 中")
    except subprocess.TimeoutExpired:
        raise AdbError(f"adb {' '.join(args)} 超时")
    if proc.returncode != 0:
        detail = proc.stderr.decode("utf-8", "replace").strip() or proc.stdout.decode("utf-8", "replace").strip()
        raise AdbError(f"adb {' '.join(args)} 失败: {detail}")
    return proc.stdout if binary else proc.stdout.decode("utf-8", "replace")


def list_devices():
    out = adb_run(None, "devices")
    serials = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.append(parts[0])
    return serials


def resolve_serial(serial=None):
    serials = list_devices()
    if serial:
        if serial not in serials:
            raise AdbError(f"设备 {serial} 不在线（在线设备: {', '.join(serials) or '无'}）")
        return serial
    if not serials:
        raise AdbError("没有在线的 ADB 设备：用 USB 连接手机并开启 USB 调试，或先启动模拟器")
    if len(serials) > 1:
        raise AdbError("检测到多台设备，请用 -s 指定：" + ", ".join(serials))
    return serials[0]


def grab_ui_xml(serial):
    last_error = None
    for _ in range(3):
        try:
            adb_run(serial, "shell", "uiautomator", "dump", REMOTE_UI_XML, timeout=30)
            xml = adb_run(serial, "exec-out", "cat", REMOTE_UI_XML, timeout=30)
            if "<hierarchy" in xml:
                return xml
            last_error = "uiautomator 没有返回 XML"
        except AdbError as exc:
            last_error = str(exc)
            time.sleep(1.0)
    raise AdbError(f"抓取界面失败: {last_error}")


# ---------------------------------------------------------------------- ui parse

BOUNDS_RE = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")
ID_VALUE_RE = re.compile(r"^(?:[A-Za-z0-9_.]+)?:id/\S+$")
SELECTOR_BY = ("id", "idContains", "text", "textContains", "desc", "descContains", "clickableDesc", "className")


def _suggest_selector(node):
    if node["id"]:
        # 优先建议省略包名的短写 :id/name：跨版本/分身/前缀变化时仍可命中
        rid = node["id"]
        idx = rid.find(":id/")
        return {"by": "id", "value": rid[idx:] if idx >= 0 else rid}
    if node["text"]:
        return {"by": "text", "value": node["text"]}
    if node["desc"]:
        return {"by": "desc", "value": node["desc"]}
    if node["clickable"] and node["cls"]:
        return {"by": "className", "value": node["cls"]}
    return None


def parse_ui(xml_text, include_all=False):
    root = ET.fromstring(xml_text)
    nodes = []
    state = {"package": "", "width": 0, "height": 0}

    def walk(elem, depth):
        for child in elem:
            if child.tag != "node":
                continue
            attr = child.attrib
            match = BOUNDS_RE.match(attr.get("bounds", ""))
            x1, y1, x2, y2 = (map(int, match.groups()) if match else (0, 0, 0, 0))
            state["width"] = max(state["width"], x2)
            state["height"] = max(state["height"], y2)
            if not state["package"] and attr.get("package"):
                state["package"] = attr["package"]

            rid = attr.get("resource-id", "")
            text = attr.get("text", "")
            desc = attr.get("content-desc", "")
            cls = attr.get("class", "")
            clickable = attr.get("clickable") == "true"
            scrollable = attr.get("scrollable") == "true"
            editable = "EditText" in cls or attr.get("editable") == "true"

            interesting = bool(text or rid or desc or clickable or editable)
            if include_all or interesting:
                node = {
                    "text": text,
                    "id": rid,
                    "desc": desc,
                    "cls": cls,
                    "clickable": clickable,
                    "scrollable": scrollable,
                    "editable": editable,
                    "bounds": [x1, y1, x2, y2],
                    "center": [(x1 + x2) // 2, (y1 + y2) // 2],
                    "depth": depth,
                }
                node["selector"] = _suggest_selector(node) if interesting else None
                nodes.append(node)
            walk(child, depth + 1)

    walk(root, 0)
    meta = {
        "package": state["package"],
        "rotation": root.get("rotation", "0"),
        "width": state["width"],
        "height": state["height"],
    }
    return meta, nodes


def _cell(text, limit=32):
    value = (text or "").replace("|", "\\|").replace("\r", " ").replace("\n", " ").strip()
    if not value:
        return ""
    return value if len(value) <= limit else value[: limit - 1] + "…"


def render_md(name, meta, nodes):
    lines = [
        f"## 页面快照: {name}",
        f"- 前台包名: {meta.get('package') or '(未知)'}",
        f"- 屏幕坐标范围: {meta.get('width', 0)}x{meta.get('height', 0)} (rotation={meta.get('rotation', '0')})",
        f"- 有效节点: {len(nodes)}（坐标原点在左上角，x 向右、y 向下）",
        "- 使用选择器时优先 id，其次 text / desc；className 或坐标只作兜底",
        "",
        "| # | 文本 | resource-id | desc | 类 | 中心点 | 可点 | 建议选择器 |",
        "|---|------|-------------|------|----|--------|------|------------|",
    ]
    for i, n in enumerate(nodes):
        sel = json.dumps(n["selector"], ensure_ascii=False) if n.get("selector") else ""
        lines.append(
            "| {} | {} | {} | {} | {} | {},{} | {} | {} |".format(
                i,
                _cell(n["text"]),
                _cell(n["id"], 44),
                _cell(n["desc"], 24),
                _cell(n["cls"].rsplit(".", 1)[-1], 18),
                n["center"][0],
                n["center"][1],
                "Y" if n["clickable"] else "",
                _cell(sel, 64),
            )
        )
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------- contract


def load_caps():
    return json.loads(CONTRACT_PATH.read_text(encoding="utf-8"))


TEMPLATE_RE = re.compile(r"\{\{\s*(.*?)\s*\}\}")
IDENT_RE = re.compile(r"^[a-z_][a-z0-9_]*$")
SCRIPT_ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]*$")
PACKAGE_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$")


def check_scalar(value, ptype):
    if ptype == "string":
        return isinstance(value, str), "字符串"
    if ptype == "boolean":
        return isinstance(value, bool), "true/false"
    if ptype == "integer":
        return isinstance(value, int) and not isinstance(value, bool), "整数"
    if ptype == "number":
        return isinstance(value, (int, float)) and not isinstance(value, bool), "数字"
    return True, ""


class Validator:
    def __init__(self, caps, script):
        self.caps = caps
        self.ops = {op["name"]: op for op in caps["ops"]}
        self.script = script
        self.errors = []
        self.warnings = []
        self.setting_keys = {}
        self.runtime_vars = set()

    def _collect_runtime_vars(self, obj):
        """收集 counter/read 声明的运行时变量名，供模板与条件引用校验放行。"""
        if isinstance(obj, dict):
            op = obj.get("op")
            if op == "counter" and isinstance(obj.get("name"), str):
                self.runtime_vars.add(obj["name"])
            if op == "read" and isinstance(obj.get("var"), str):
                self.runtime_vars.add(obj["var"])
            for v in obj.values():
                self._collect_runtime_vars(v)
        elif isinstance(obj, list):
            for v in obj:
                self._collect_runtime_vars(v)

    def err(self, path, msg):
        self.errors.append(f"{path}: {msg}")

    def warn(self, path, msg):
        self.warnings.append(f"{path}: {msg}")

    # -- entry

    def run(self):
        script = self.script
        if not isinstance(script, dict):
            self.err("$", "脚本顶层必须是 JSON 对象")
            return
        if script.get("schemaVersion") != 1:
            self.err("schemaVersion", "必须为 1（当前契约版本）")
        sid = script.get("id")
        if not isinstance(sid, str) or not SCRIPT_ID_RE.match(sid):
            self.err("id", "必填，小写字母/数字/-/_，如 login-flow")
        if not isinstance(script.get("name"), str) or not script.get("name"):
            self.err("name", "必填，非空字符串")
        for key in ("category", "description", "targetPackage"):
            if key in script and not isinstance(script[key], str):
                self.err(key, "必须是字符串")
        target = script.get("targetPackage")
        if isinstance(target, str) and target and not PACKAGE_RE.match(target):
            self.err("targetPackage", "不是合法包名，如 com.example.app")
        known = {"schemaVersion", "id", "name", "category", "description", "targetPackage", "settings", "recovery", "steps"}
        for key in script:
            if key not in known:
                self.warn(key, "未知的顶层字段，引擎会忽略")
        self._collect_runtime_vars(script)
        self._validate_settings(script.get("settings", []))
        if "recovery" in script:
            self._validate_recovery(script["recovery"])
        steps = script.get("steps")
        if not isinstance(steps, list) or not steps:
            self.err("steps", "必填，非空步骤数组")
        else:
            self._validate_steps(steps, "steps")

    # -- settings

    def _validate_settings(self, settings):
        if settings is None:
            return
        if not isinstance(settings, list):
            self.err("settings", "必须是数组")
            return
        allowed_types = set(self.caps.get("settingTypes", []))
        for i, item in enumerate(settings):
            path = f"settings[{i}]"
            if not isinstance(item, dict):
                self.err(path, "必须是对象")
                continue
            key = item.get("key")
            if not isinstance(key, str) or not IDENT_RE.match(key):
                self.err(f"{path}.key", "必填，小写字母/下划线开头，如 phone")
            elif key in self.setting_keys:
                self.err(f"{path}.key", f"key 重复: {key}")
            else:
                self.setting_keys[key] = item
            if not isinstance(item.get("label"), str) or not item.get("label"):
                self.err(f"{path}.label", "必填，显示给用户的名称")
            stype = item.get("type")
            if stype not in allowed_types:
                self.err(f"{path}.type", f"必须是 {'/'.join(sorted(allowed_types))} 之一")
                continue
            for flag in ("required", "advanced"):
                if flag in item and not isinstance(item[flag], bool):
                    self.err(f"{path}.{flag}", "必须是 true/false")
            default = item.get("default", _MISSING)
            if stype == "switch":
                if default is not _MISSING and not isinstance(default, bool):
                    self.err(f"{path}.default", "switch 的默认值必须是 true/false")
            elif stype == "number":
                for field in ("default", "min", "max"):
                    val = item.get(field, _MISSING)
                    if val is not _MISSING and (isinstance(val, bool) or not isinstance(val, (int, float))):
                        self.err(f"{path}.{field}", "必须是数字")
                low, high = item.get("min", _MISSING), item.get("max", _MISSING)
                if isinstance(low, (int, float)) and isinstance(high, (int, float)) and low > high:
                    self.err(f"{path}.min", "min 不能大于 max")
                if isinstance(default, (int, float)) and not isinstance(default, bool):
                    if isinstance(low, (int, float)) and default < low:
                        self.err(f"{path}.default", "小于 min")
                    if isinstance(high, (int, float)) and default > high:
                        self.err(f"{path}.default", "大于 max")
            elif stype in ("text", "secret"):
                if default is not _MISSING and not isinstance(default, str):
                    self.err(f"{path}.default", "默认值必须是字符串")
            elif stype == "select":
                options = item.get("options")
                values = []
                if not isinstance(options, list) or not options:
                    self.err(f"{path}.options", "select 必须提供非空 options 数组")
                else:
                    for j, opt in enumerate(options):
                        if not isinstance(opt, dict) or "value" not in opt or "label" not in opt:
                            self.err(f"{path}.options[{j}]", '每项形如 {"value": ..., "label": "..."}')
                        else:
                            values.append(opt["value"])
                    if default is not _MISSING and values and default not in values:
                        self.err(f"{path}.default", f"默认值 {default!r} 不在 options 的 value 中")

    def _validate_recovery(self, rec):
        if not isinstance(rec, dict):
            self.err("recovery", "必须是对象 {maxAttempts?, settleMs?, handlers?, fallback?}")
            return
        allowed = {"maxAttempts", "settleMs", "handlers", "fallback"}
        for key in rec:
            if key not in allowed:
                self.warn(f"recovery.{key}", "recovery 不认识的字段，会被忽略")
        max_attempts = rec.get("maxAttempts", 2)
        if isinstance(max_attempts, bool) or not isinstance(max_attempts, int) or not (0 <= max_attempts <= 5):
            self.err("recovery.maxAttempts", "必须是 0~5 的整数")
        settle = rec.get("settleMs", 600)
        if isinstance(settle, bool) or not isinstance(settle, int) or not (0 <= settle <= 5000):
            self.err("recovery.settleMs", "必须是 0~5000 的整数（毫秒）")
        has_rule = False
        if "handlers" in rec:
            handlers = rec["handlers"]
            if not isinstance(handlers, list):
                self.err("recovery.handlers", "必须是数组 [{screen, steps}]")
            else:
                for i, h in enumerate(handlers):
                    hp = f"recovery.handlers[{i}]"
                    if not isinstance(h, dict):
                        self.err(hp, "必须是对象 {screen, steps}")
                        continue
                    has_rule = True
                    if "screen" not in h:
                        self.err(f"{hp}.screen", "必填，界面识别选择器")
                    else:
                        self._validate_selector(h["screen"], f"{hp}.screen")
                    if "steps" not in h:
                        self.err(f"{hp}.steps", "必填，命中后执行的恢复步骤")
                    elif not isinstance(h["steps"], list) or not h["steps"]:
                        self.err(f"{hp}.steps", "必须是非空步骤数组")
                    else:
                        self._validate_steps(h["steps"], f"{hp}.steps")
                    for key in h:
                        if key not in ("screen", "steps"):
                            self.warn(f"{hp}.{key}", "handler 不认识的字段，会被忽略")
        if "fallback" in rec:
            fb = rec["fallback"]
            if not isinstance(fb, list) or not fb:
                self.err("recovery.fallback", "必须是非空步骤数组")
            else:
                has_rule = True
                self._validate_steps(fb, "recovery.fallback")
        if not has_rule:
            self.err("recovery", "至少要有一个 handler 或 fallback，否则无法恢复")

    # -- steps

    def _validate_steps(self, steps, path):
        if not isinstance(steps, list):
            self.err(path, "必须是步骤数组")
            return
        for i, step in enumerate(steps):
            self._validate_step(step, f"{path}[{i}]")

    def _validate_step(self, step, path):
        if not isinstance(step, dict):
            self.err(path, "步骤必须是对象")
            return
        op_name = step.get("op")
        if not isinstance(op_name, str) or not op_name:
            self.err(path, "缺少 op")
            return
        spec = self.ops.get(op_name)
        if not spec:
            self.err(f"{path}.op", f"引擎不支持的操作: {op_name}")
            return
        declared = {p["name"]: p for p in spec.get("params", [])}
        for pname, pspec in declared.items():
            if pname not in step:
                if pspec.get("required"):
                    self.err(f"{path}.{pname}", f"op={op_name} 缺少必填参数 {pname}")
                continue
            self._validate_param(step[pname], pspec, f"{path}.{pname}")
        for key in step:
            if key != "op" and key not in declared:
                self.warn(f"{path}.{key}", f"op={op_name} 不认识参数 {key}，会被忽略")
        if op_name == "tap":
            has_selector = "selector" in step
            has_x, has_y = "x" in step, "y" in step
            if not has_selector and not (has_x and has_y):
                self.err(path, "tap 需要 selector，或同时给出 x 和 y")
            if has_x != has_y:
                self.err(path, "tap 的 x 和 y 必须成对出现")
        if op_name == "counter":
            if "add" not in step and "set" not in step:
                self.err(path, "counter 需要 add 或 set 至少一个")
            name = step.get("name")
            if isinstance(name, str) and "{{" not in name and not IDENT_RE.match(name):
                self.err(f"{path}.name", "变量名需小写字母/下划线开头（如 search_pts）")
        if op_name == "read":
            var = step.get("var")
            if isinstance(var, str) and "{{" not in var and not IDENT_RE.match(var):
                self.err(f"{path}.var", "变量名需小写字母/下划线开头（如 search_ui）")

    def _validate_param(self, value, spec, path):
        ptype = spec.get("type")
        if ptype == "condition":
            if not isinstance(value, str) or not value.strip():
                self.err(path, "条件必须是非空字符串")
            else:
                self._check_condition(value, path)
            return
        if ptype == "steps":
            if not isinstance(value, list) or not value:
                self.err(path, "必须是非空步骤数组")
            else:
                self._validate_steps(value, path)
            return
        if ptype == "selector":
            self._validate_selector(value, path)
            return
        if ptype == "cases":
            if not isinstance(value, list) or not value:
                self.err(path, "必须是非空数组，每项 {selector, steps}")
                return
            for ci, case in enumerate(value):
                cpath = f"{path}[{ci}]"
                if not isinstance(case, dict):
                    self.err(cpath, "必须是对象 {selector, steps}")
                    continue
                if "selector" not in case:
                    self.err(f"{cpath}.selector", "必填")
                else:
                    self._validate_selector(case["selector"], f"{cpath}.selector")
                if "steps" not in case:
                    self.err(f"{cpath}.steps", "必填")
                else:
                    self._validate_steps(case["steps"], f"{cpath}.steps")
                for key in case:
                    if key not in ("selector", "steps"):
                        self.warn(f"{cpath}.{key}", "case 不认识的字段，会被忽略")
            return
        if isinstance(value, str) and "{{" in value:
            self._check_refs(value, path)
            return
        ok, expect = check_scalar(value, ptype)
        if not ok:
            self.err(path, f"类型不对，应为 {expect}")
            return
        if spec.get("enum") and value not in spec["enum"]:
            self.err(path, f"只能是 {' / '.join(map(str, spec['enum']))} 之一")
        if isinstance(value, (int, float)) and not isinstance(value, bool):
            if "min" in spec and value < spec["min"]:
                self.err(path, f"不能小于 {spec['min']}")
            if "max" in spec and value > spec["max"]:
                self.err(path, f"不能大于 {spec['max']}")

    def _validate_selector(self, value, path):
        if not isinstance(value, dict):
            self.err(path, "selector 必须是对象 {by, value, index?}")
            return
        allowed_by = self.caps.get("selector", {}).get("by", list(SELECTOR_BY))
        if value.get("by") not in allowed_by:
            self.err(f"{path}.by", f"必须是 {'/'.join(allowed_by)} 之一")
        by = value.get("by")
        val = value.get("value")
        if not isinstance(val, str) or (not val and by != "clickableDesc"):
            self.err(f"{path}.value", "必须是非空字符串（clickableDesc 可为空串）")
        else:
            if "{{" in val:
                self._check_refs(val, f"{path}.value")
            if by == "id" and "{{" not in val and not ID_VALUE_RE.match(val):
                self.err(f"{path}.value", 'id 选择器需为完整 "包名:id/name"，或省略包名的短写 ":id/name"（跨包/跨分身匹配）')
            if by == "idContains" and not val.strip():
                self.err(f"{path}.value", "idContains 的 value 不能为空白")
        index = value.get("index", _MISSING)
        if index is not _MISSING:
            if isinstance(index, str) and "{{" in index:
                self._check_refs(index, f"{path}.index")
            elif isinstance(index, bool) or not isinstance(index, int) or index < 0:
                self.err(f"{path}.index", "必须是非负整数，或 {{var}} 模板")
        region = value.get("region", _MISSING)
        if region is not _MISSING:
            ok = (
                isinstance(region, list) and len(region) == 4
                and all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in region)
                and region[0] < region[2] and region[1] < region[3]
            )
            if not ok:
                self.err(f"{path}.region", "必须是 [x1, y1, x2, y2] 且 x1<x2、y1<y2")
        pkg = value.get("package", _MISSING)
        if pkg is not _MISSING:
            if not isinstance(pkg, str) or not pkg.strip():
                self.err(f"{path}.package", "必须是非空字符串（包名，如 com.demo.app）")
            elif "{{" in pkg:
                self._check_refs(pkg, f"{path}.package")
            elif not PACKAGE_RE.match(pkg):
                self.err(f"{path}.package", "不是合法包名，如 com.demo.app")
        for key in value:
            if key not in ("by", "value", "index", "region", "package"):
                self.warn(f"{path}.{key}", "selector 不认识的字段，会被忽略")

    # -- templates & conditions

    def _check_refs(self, text, path):
        if text.count("{{") != text.count("}}"):
            self.err(path, "模板占位符 {{ }} 未配对")
        for match in TEMPLATE_RE.finditer(text):
            expr = match.group(1).strip()
            if not expr:
                self.err(path, "空的占位符 {{}}")
            elif expr.startswith("pick:"):
                words = [w.strip() for w in expr[5:].split("|") if w.strip()]
                if not words:
                    self.err(path, "pick 词库为空（形如 {{pick:词1|词2}}）")
            elif expr not in self.setting_keys and expr not in self.runtime_vars:
                self.err(path, f"引用了未定义的设置项/变量 {{{{{expr}}}}}")

    def _check_condition(self, cond, path):
        expr = cond.strip()
        wrapped = re.fullmatch(r"\{\{(.*)\}\}", expr, re.S)
        if wrapped:
            expr = wrapped.group(1).strip()
        if expr.count("'") % 2 or expr.count('"') % 2:
            self.err(path, "条件里的引号未配对")
        stripped = re.sub(r"'[^']*'|\"[^\"]*\"", "0", expr)
        for ident in re.findall(r"[A-Za-z_][A-Za-z0-9_]*", stripped):
            if ident in ("true", "false", "null"):
                continue
            if ident not in self.setting_keys and ident not in self.runtime_vars:
                self.err(path, f"条件引用了未定义的设置项/变量: {ident}")
        if stripped.count("(") != stripped.count(")"):
            self.err(path, "条件里的括号不配对")


# ------------------------------------------------------------------ app debug http

_HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def ensure_forward(serial):
    adb_run(serial, "forward", f"tcp:{DEBUG_PORT}", f"tcp:{DEBUG_PORT}")


def http_json(method, path, payload=None, timeout=20):
    url = f"http://127.0.0.1:{DEBUG_PORT}{path}"
    data = None
    headers = {}
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with _HTTP.open(request, timeout=timeout) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", "replace")
        try:
            return exc.code, json.loads(raw)
        except ValueError:
            return exc.code, {"error": raw}
    except Exception as exc:
        raise SystemExit(
            f"连接 App 调试端口失败（{exc}）。请确认手机已打开 ScriptWisp App，且 "
            f"`adb forward tcp:{DEBUG_PORT} tcp:{DEBUG_PORT}` 成功"
        )


def cmd_status(ns):
    serial = resolve_serial(ns.serial)
    ensure_forward(serial)
    code, data = http_json("GET", "/status")
    if code != 200:
        raise SystemExit(f"status 失败: {data}")
    if ns.json:
        print(json.dumps(data, ensure_ascii=False, indent=2))
        return
    print(f"app={data.get('app')} v{data.get('version')}  debugPort={data.get('debugPort')}")
    print(f"无障碍服务: {'已开启' if data.get('accessibilityEnabled') else '未开启'}")
    print(f"运行状态: {data.get('state')}  running={data.get('running')}  script={data.get('script')}")
    print(f"脚本目录: {data.get('scriptsDir')}")


def cmd_run(ns):
    serial = resolve_serial(ns.serial)
    ensure_forward(serial)
    settings = {}
    for item in ns.set or []:
        if "=" not in item:
            raise SystemExit(f"--set 需要 key=value 形式: {item}")
        key, value = item.split("=", 1)
        settings[key.strip()] = value

    code, data = http_json("POST", "/run", {"script": ns.script, "settings": settings})
    if code != 200 or not data.get("ok"):
        raise SystemExit(f"启动失败: {data.get('error', data)}")
    if not ns.json:
        print(f"已启动 {ns.script}（{data.get('steps', '?')} 步），等待执行结束…")

    deadline = time.time() + ns.timeout
    printed = 0
    snap = {}
    while True:
        code, snap = http_json("GET", "/logs")
        if code != 200:
            raise SystemExit(f"读取日志失败: {snap}")
        logs = snap.get("logs", [])
        if not ns.json:
            for entry in logs[printed:]:
                print(f"  [{entry['level']:<5}] {entry['step']:<14} {entry['message']}")
        printed = len(logs)
        if snap.get("state") in ("SUCCESS", "FAILED", "CANCELLED") and not snap.get("running"):
            break
        if time.time() > deadline:
            print(f"等待超时（{ns.timeout}s），脚本可能仍在运行；用 `swisp logs` 查看，POST /cancel 可停止", file=sys.stderr)
            break
        time.sleep(0.4)

    if ns.json:
        print(json.dumps(snap, ensure_ascii=False, indent=2))
    state = snap.get("state")
    if state == "RUNNING":
        sys.exit(2)
    print(f"结果: {state}")
    sys.exit(0 if state == "SUCCESS" else 1)


def cmd_logs(ns):
    serial = resolve_serial(ns.serial)
    ensure_forward(serial)
    code, snap = http_json("GET", "/logs")
    if code != 200:
        raise SystemExit(f"读取日志失败: {snap}")
    if ns.json:
        print(json.dumps(snap, ensure_ascii=False, indent=2))
        return
    print(f"状态: {snap.get('state')}  运行中: {snap.get('running')}  脚本: {snap.get('script')}")
    for entry in snap.get("logs", []):
        stamp = time.strftime("%H:%M:%S", time.localtime(entry["time"] / 1000))
        print(f"  {stamp} [{entry['level']:<5}] {entry['step']:<14} {entry['message']}")


# ------------------------------------------------------------------------ commands


def cmd_devices(ns):
    serials = list_devices()
    if not serials:
        print("没有在线的 ADB 设备")
        return
    for serial in serials:
        print(serial)


def cmd_caps(ns):
    caps = load_caps()
    if ns.json:
        print(json.dumps(caps, ensure_ascii=False, indent=2))
        return
    print(f"engine={caps['engine']} v{caps['engineVersion']}  schemaVersion={caps['schemaVersion']}")
    print(f"settingTypes: {', '.join(caps['settingTypes'])}")
    print(f"selector.by:  {', '.join(caps['selector']['by'])}")
    print(f"ops ({len(caps['ops'])}):")
    for op in caps["ops"]:
        params = ", ".join(
            f"{p['name']}{'*' if p.get('required') else ''}:{p['type']}" for p in op.get("params", [])
        ) or "-"
        print(f"  {op['name']:<10} {params:<58} {op['summary']}")
    print("(* = 必填参数)")


def cmd_dump(ns):
    serial = resolve_serial(ns.serial)
    meta, nodes = parse_ui(grab_ui_xml(serial), include_all=ns.all)
    if ns.json:
        print(json.dumps({"meta": meta, "nodes": nodes}, ensure_ascii=False, indent=2))
    else:
        print(render_md("当前界面", meta, nodes))


def cmd_shot(ns):
    serial = resolve_serial(ns.serial)
    out = Path(ns.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_bytes(adb_run(serial, "exec-out", "screencap", "-p", binary=True, timeout=30))
    print(f"截图已保存: {out}")


def cmd_snapshot(ns):
    name = ns.name
    if not name or Path(name).name != name or name in (".", "..") or "/" in name or "\\" in name:
        raise SystemExit("快照名不合法：只能是一段名称，不能带路径分隔符")
    serial = resolve_serial(ns.serial)
    meta, nodes = parse_ui(grab_ui_xml(serial))
    out_dir = PAGES_DIR / name
    out_dir.mkdir(parents=True, exist_ok=True)
    out_dir.joinpath("ui.png").write_bytes(adb_run(serial, "exec-out", "screencap", "-p", binary=True, timeout=30))
    out_dir.joinpath("ui.json").write_text(
        json.dumps({"name": name, "meta": meta, "nodes": nodes}, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    md = render_md(name, meta, nodes)
    out_dir.joinpath("ui.md").write_text(md, encoding="utf-8")
    print(f"页面快照已保存: {out_dir}")
    print("  ui.png  截图（给人和视觉模型）")
    print("  ui.json 精简节点树（给程序）")
    print("  ui.md   节点表 + 建议选择器（喂给 AI 写脚本）")
    print()
    print(md)


def _load_script(raw):
    path = Path(raw)
    if not path.exists():
        raise SystemExit(f"文件不存在: {raw}")
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        raise SystemExit(f"{raw}: JSON 解析失败: {exc}")


def cmd_validate(ns):
    caps = load_caps()
    failed = 0
    for raw in ns.scripts:
        script = _load_script(raw)
        validator = Validator(caps, script)
        validator.run()
        title = script.get("name") if isinstance(script, dict) else None
        if validator.errors:
            failed += 1
            print(f"[FAIL] {raw} ({title or '?'})  错误 {len(validator.errors)}，警告 {len(validator.warnings)}")
        else:
            print(f"[ OK ] {raw} ({title or '?'})  警告 {len(validator.warnings)}")
        for line in validator.warnings:
            print(f"   warn  {line}")
        for line in validator.errors:
            print(f"   error {line}")
    if failed:
        sys.exit(1)


def cmd_push(ns):
    serial = resolve_serial(ns.serial)
    caps = load_caps()
    for raw in ns.scripts:
        script = _load_script(raw)
        validator = Validator(caps, script)
        validator.run()
        if validator.errors:
            for line in validator.errors:
                print(f"   error {line}", file=sys.stderr)
            raise SystemExit(f"校验未通过，不推送: {raw}")
        target = f"{DEVICE_SCRIPTS_DIR}/{script['id']}.json"
        adb_run(serial, "shell", "mkdir", "-p", DEVICE_SCRIPTS_DIR)
        adb_run(serial, "push", str(Path(raw).resolve()), target)
        print(f"pushed {raw} -> {target}")


# --------------------------------------------------------------------------- main


def build_parser():
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("-s", "--serial", default=argparse.SUPPRESS, help="ADB 设备序列号")

    parser = argparse.ArgumentParser(prog="swisp", description="ScriptWisp PC 侧工具链")
    parser.add_argument("-s", "--serial", default=argparse.SUPPRESS, help="ADB 设备序列号")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("devices", parents=[common], help="列出在线设备")
    p.set_defaults(func=cmd_devices)

    p = sub.add_parser("caps", parents=[common], help="打印引擎能力清单")
    p.add_argument("--json", action="store_true", help="输出完整 JSON")
    p.set_defaults(func=cmd_caps)

    p = sub.add_parser("dump", parents=[common], help="抓取当前界面结构")
    p.add_argument("--json", action="store_true", help="输出 JSON")
    p.add_argument("--all", action="store_true", help="包含没有文本/交互的节点")
    p.set_defaults(func=cmd_dump)

    p = sub.add_parser("shot", parents=[common], help="截屏保存为 PNG")
    p.add_argument("out", help="输出文件路径")
    p.set_defaults(func=cmd_shot)

    p = sub.add_parser("snapshot", parents=[common], help="保存页面快照到 pages/<name>/")
    p.add_argument("name", help="页面名，如 login")
    p.set_defaults(func=cmd_snapshot)

    p = sub.add_parser("status", parents=[common], help="查看 App 调试端口状态")
    p.add_argument("--json", action="store_true")
    p.set_defaults(func=cmd_status)

    p = sub.add_parser("run", parents=[common], help="在 App 里运行脚本并等待结束")
    p.add_argument("script", help="脚本 id，如 login-flow")
    p.add_argument("--set", action="append", metavar="KEY=VALUE", help="覆盖设置项，可重复")
    p.add_argument("--timeout", type=float, default=180.0, help="等待秒数，默认 180")
    p.add_argument("--json", action="store_true", help="结束时输出完整 JSON（含日志）")
    p.set_defaults(func=cmd_run)

    p = sub.add_parser("logs", parents=[common], help="查看最近一次运行日志")
    p.add_argument("--json", action="store_true")
    p.set_defaults(func=cmd_logs)

    p = sub.add_parser("validate", parents=[common], help="校验脚本（契约 + 语义）")
    p.add_argument("scripts", nargs="+")
    p.set_defaults(func=cmd_validate)

    p = sub.add_parser("push", parents=[common], help="校验后把脚本推到设备")
    p.add_argument("scripts", nargs="+")
    p.set_defaults(func=cmd_push)
    return parser


def main(argv=None):
    ns = build_parser().parse_args(argv)
    if not hasattr(ns, "serial"):
        ns.serial = None
    try:
        ns.func(ns)
    except AdbError as exc:
        print(f"错误: {exc}", file=sys.stderr)
        sys.exit(2)


if __name__ == "__main__":
    main()
