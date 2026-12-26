"""离线核对项目维护的 Markdown。只把 Git 索引中可随仓库交付的路径当作目标。"""

from pathlib import Path
import posixpath
import re
import subprocess
import unittest
from urllib.parse import unquote, urlsplit


ROOT = Path(__file__).resolve().parents[2]
UPSTREAM = tuple(f"libcore/{name}/" for name in ("sing-box", "gomobile", "stun", "libneko"))
INLINE_CODE = re.compile(r"(`+).*?\1")


def maintained(path):
    return path.lower().endswith(".md") and (
        not path.startswith(UPSTREAM) or path.endswith(("/NEKO.md", "/PATCHES.md"))
    )


def prose(text):
    fence = None
    for number, line in enumerate(text.splitlines(), 1):
        if fence:
            if re.fullmatch(r" {0,3}" + fence[0] + "{%d,}" % len(fence) + r"\s*", line):
                fence = None
        elif opener := re.match(r" {0,3}(`{3,}|~{3,})", line):
            fence = opener[1]
        elif not line.startswith(("    ", "\t")):
            yield number, line


def anchors(lines):
    result = set()
    for _, line in lines:
        if heading := re.match(r"^ {0,3}#{1,6}\s+(.+)", line):
            title = re.sub(r"<[^>]+>", "", heading[1]).strip().lower()
            result.add(re.sub(r"[^\w -]", "", title).replace(" ", "-"))
        result.update(re.findall(r"""<a\s+(?:id|name)=["']([^"']+)["']""", INLINE_CODE.sub("", line)))
    return result


def links(lines):
    # 现有手册使用行内链接、图片和具名引用。忽略示例中的链接语法。
    refs = {}
    uses = []
    for number, line in lines:
        line = INLINE_CODE.sub("", line)
        if ref := re.match(r"^ {0,3}\[([^\]]+)\]:\s+(<[^>]+>|\S+)", line):
            refs[ref[1].casefold()] = ref[2]
        for link in re.finditer(r"\]\(\s*(<[^>]+>|(?:[^()\s]|\([^()\s]*\))+)", line):
            yield number, link[1]
        for name in re.findall(r"\]\[([^\]]+)\]", line):
            uses.append((number, name))
    for number, name in uses:
        yield number, refs.get(name.casefold())


def broken_links(files, docs):
    targets = set(files)
    for path in files:
        targets.update(parent.as_posix() for parent in Path(path).parents)
    pages = {path: list(prose(text)) for path, text in docs.items()}
    headings = {path: anchors(lines) for path, lines in pages.items()}
    for path, lines in pages.items():
        for number, link in links(lines):
            if link is None:
                yield f"{path}:{number} 缺少链接定义"
                continue
            url = urlsplit(link.strip("<>"))
            if url.scheme == "file":
                yield f"{path}:{number} 不能引用本机文件"
                continue
            if url.scheme or url.netloc:
                continue
            relative = unquote(url.path)
            target = posixpath.normpath(posixpath.join(posixpath.dirname(path), relative)) if relative else path
            if target not in targets or target in ("AGENTS.md", "CLAUDE.md", "doc/agent") or target.startswith("doc/agent/"):
                yield f"{path}:{number} 非公开仓库路径 {target}"
            elif url.fragment and target in headings and unquote(url.fragment) not in headings[target]:
                yield f"{path}:{number} 未找到锚点 {target}#{url.fragment}"


class DocumentationTest(unittest.TestCase):
    def test_public_links(self):
        def paths(*args):
            raw = subprocess.check_output(["git", "ls-files", "-z", *args], cwd=ROOT)
            return set(raw.decode().split("\0")) - {""}

        files = paths("--cached") - paths("--deleted")
        self.assertIn("README.md", files)
        docs = {path: (ROOT / path).read_text(encoding="utf-8") for path in sorted(files) if maintained(path)}
        self.assertEqual([], list(broken_links(files, docs)))

    def test_only_published_paths_and_real_headings_count(self):
        pages = {
            "README.md": """[手册](doc/guide.md#使用-说明) [章节][part] [目录](doc/)
[part]: doc/guide.md#start
[外站](https://example.org/) `[示例](absent)`
```md
[示例](absent)
```
""",
            "doc/guide.md": '## 使用 说明\n<a id="start"></a>\n[返回](../README.md)\n~~~\n## Example\n~~~',
        }
        files = set(pages) | {"libcore/sing-box/docs/index.md", "doc/agent/local.md"}
        self.assertFalse(maintained("libcore/sing-box/docs/index.md"))
        self.assertTrue(maintained("libcore/sing-box/NEKO.md"))
        self.assertEqual([], list(broken_links(files, pages)))
        for target in ("doc/Guide.md", "doc/guide.md#example", "doc/guide.md#gone",
                       "doc/%61gent/local.md", "missing/", "file:///local.md"):
            with self.subTest(target=target):
                broken = {**pages, "README.md": f"[错误]({target})"}
                self.assertEqual(1, len(list(broken_links(files, broken))))
