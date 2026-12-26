from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[2]
ANDROID = "{http://schemas.android.com/apk/res/android}"


def target_packages(properties, helpers):
    packages = re.findall(r"(?m)^[ \t]*PACKAGE_NAME[ \t]*=[ \t]*([\w.]+)[ \t]*$", properties)
    # 只取 debug 块内的字面量，写法改变时要求复核，避免误用其他构建类型的后缀。
    blocks = re.findall(r'(?m)^[ \t]*getByName\(\s*"debug"\s*\)\s*\{([^{}]*)}', helpers)
    suffixes = [
        value for block in blocks
        for value in re.findall(r'(?m)^[ \t]*applicationIdSuffix\s*=\s*"\.?(\w+(?:\.\w+)*)"[ \t]*(?://.*)?$', block)
    ]
    if len(packages) != 1 or len(suffixes) != 1:
        raise ValueError("无法确定唯一的 PACKAGE_NAME 或 debug applicationIdSuffix")
    return packages[0], f"{packages[0]}.{suffixes[0]}"


def shortcuts(xml, package):
    root = ET.fromstring(xml)
    if root.tag != "shortcuts" or not root.findall("shortcut"):
        raise ValueError(f"{package} 缺少快捷方式")
    result = {}
    for shortcut in root.findall("shortcut"):
        key = shortcut.get(ANDROID + "shortcutId", "").strip()
        if not key or key in result:
            raise ValueError(f"{package} 的 shortcutId 缺失或重复（{key}）")
        intents = shortcut.findall("intent")
        if not intents:
            raise ValueError(f"{package} 的 {key} 缺少 intent")
        for index, intent in enumerate(intents):
            where = f"{package} 的 {key} intent[{index}]"
            if intent.attrib.pop(ANDROID + "targetPackage", None) != package:
                raise ValueError(f"{where} 的 targetPackage 与构建配置不符")
            for name in ("action", "targetClass"):
                if not intent.get(ANDROID + name, "").strip():
                    raise ValueError(f"{where} 缺少 {name}")
        # 按 ID 对照整项。忽略排版和属性顺序，保留同一快捷方式的 intent 顺序。
        result[key] = ET.canonicalize(ET.tostring(shortcut, encoding="unicode"), strip_text=True)
    return result


class ShortcutsTest(unittest.TestCase):
    def test_main_and_debug_match_build_settings(self):
        main, debug = target_packages(
            (ROOT / "gradle/nb4a.properties").read_text(encoding="utf-8"),
            (ROOT / "buildSrc/src/main/kotlin/Helpers.kt").read_text(encoding="utf-8"),
        )
        source = shortcuts((ROOT / "app/src/main/res/xml/shortcuts.xml").read_bytes(), main)
        override = shortcuts((ROOT / "app/src/debug/res/xml/shortcuts.xml").read_bytes(), debug)
        self.assertSetEqual(set(source), set(override), "main 与 debug 的快捷方式 ID 不一致")
        for key in source:
            self.assertEqual(source[key], override[key], f"快捷方式 {key} 除目标包外应一致")

    def test_package_and_suffix_come_from_their_own_settings(self):
        helpers = '''
            getByName("release") { applicationIdSuffix = "other" }
            getByName("debug") {
                // applicationIdSuffix = "old"
                applicationIdSuffix = ".dev"
            }
        '''
        self.assertEqual(("org.example", "org.example.dev"), target_packages("PACKAGE_NAME=org.example", helpers))
        for invalid in (helpers.replace('"debug"', '"other"'), helpers.replace('".dev"', '".dev" + variant')):
            with self.assertRaises(ValueError):
                target_packages("PACKAGE_NAME=org.example", invalid)

    def test_every_intent_and_shortcut_is_checked(self):
        def xml(items):
            return f'<shortcuts xmlns:a="{ANDROID[1:-1]}">{items}</shortcuts>'

        intent = '<intent a:action="open" a:targetPackage="org.example.dev" a:targetClass="Page"/>'
        first = f'<shortcut a:shortcutId="one">{intent}{intent}</shortcut>'
        second = f'<shortcut a:shortcutId="two">{intent}</shortcut>'
        expected = shortcuts(xml(first + second), "org.example.dev")
        reordered = second.replace('a:action="open" ', '').replace('/>', ' a:action="open"/>')
        self.assertEqual(expected, shortcuts(xml(reordered + "\n  <!-- 注释 -->\n" + first), "org.example.dev"))
        for changed in (first, first.replace("Page", "Other") + second, first + second.replace("open", "edit")):
            self.assertNotEqual(expected, shortcuts(xml(changed), "org.example.dev"))
        for invalid in (
            "", first + first, first.replace(intent, ""),
            second.replace('a:shortcutId="two"', ''), second.replace('a:targetClass="Page"', ''),
            second.replace('a:action="open"', ''), second.replace('a:targetPackage="org.example.dev"', ''),
            first.replace(intent + intent, intent + intent.replace("org.example.dev", "org.example")),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                shortcuts(xml(invalid), "org.example.dev")
