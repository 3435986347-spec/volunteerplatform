#!/usr/bin/env python3
"""把二进制的需求原件转成 agent 能直接读的 markdown，写到 `volunteerplatform-knowlegebase/需求/`。

    需求表.md   《小程序设想【第十版】.xlsx》的「前端」工作表，一行一节，标题就是表格行号
               （代码注释、迁移、知识库里写的「Row 47」就是这里的「Row 47」）
    原型.md     《志愿平台设想【第十版】.pdf》127 页，一页一节（「原型 P83」就是这里的「P83」）
    原型字体.md  PDF 界面内的逐页字体、字号、片段数和示例
    原型字体明细.csv  界面内每个文字片段的字体、字号和位置

原件留在 `文档/`，这里只是文字版：单元格里的图片、原型的版式与配图都没有转过来，要看版式或图，用 `volunteerplatform-knowlegebase/需求/原型/页面/` 里同一页的渲染图。
**手机号、身份证号一律打码**——原型里有协会联系人的真实号码，知识库会推到单独的仓库里。

依赖：openpyxl、pypdf、PyMuPDF（`pip3 install openpyxl pypdf pymupdf`）。原件很少变，变了重跑一次即可：

    python3 tools/convert_requirements.py
"""

from __future__ import annotations

import csv
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

for _stream in (sys.stdout, sys.stderr):
    if hasattr(_stream, "reconfigure"):
        _stream.reconfigure(encoding="utf-8", errors="replace")

XLSX = "文档/小程序设想【第十版】.xlsx"
PDF = "文档/志愿平台设想【第十版】.pdf"
OUT = "volunteerplatform-knowlegebase/需求"

# 「前端」工作表的列（第 1 行表头；后台段在第 58 行另有一行表头，列含义相同）
COLUMNS = [(3, "前端信息"), (4, "前端备注"), (6, "后端功能要求备注"), (7, "后端功能备注")]
SECTION_COL, FEATURE_COL = 1, 2

_PHONE = re.compile(r"(?<!\d)(1[3-9]\d)\d{4}(\d{4})(?!\d)")
_ID_CARD = re.compile(r"(?<![\dA-Za-z])(\d{6})\d{8}(\d{3}[\dXx])(?![\dA-Za-z])")

HEADER = "<!-- 由 tools/convert_requirements.py 从原件转出，不要手改；原件变了重跑脚本。 -->\n\n"


def mask(text: str) -> str:
    text = _ID_CARD.sub(lambda m: m.group(1) + "********" + m.group(2), text)
    return _PHONE.sub(lambda m: m.group(1) + "****" + m.group(2), text)


def _cell(ws, row: int, col: int) -> str:
    v = ws.cell(row, col).value
    return "" if v is None else mask(str(v).strip())


def _hard_breaks(text: str) -> str:
    return "  \n".join(line.rstrip() for line in text.splitlines())


def convert_xlsx(root: Path) -> str:
    import openpyxl

    wb = openpyxl.load_workbook(root / XLSX, data_only=True)
    ws = wb["前端"]
    out = [HEADER, "# 需求表（《小程序设想【第十版】.xlsx》「前端」工作表）\n\n",
           f"原件：`{XLSX}`。**标题里的行号就是表格行号**——代码注释、迁移、协会答复里写的「Row 47」即本页的「Row 47」。\n"
           "第 2–49 行是小程序（首页 / 社区 / 我的），第 58–79 行是「后台相关要求」，第 82–86 行是「监管后台」（未建）。\n"
           "单元格里的图片没有转过来；`【】` 是原件里的勾选框记号。手机号已打码。\n\n"
           "各行在系统里落在哪个领域、做到什么程度，看 `volunteerplatform-knowlegebase/领域/*.md` 的「需求出处」一节。\n\n"]
    index, body = [], []
    section = ""
    for r in range(2, ws.max_row + 1):
        sec = _cell(ws, r, SECTION_COL)
        feature = _cell(ws, r, FEATURE_COL)
        fields = [(label, _cell(ws, r, c)) for c, label in COLUMNS]
        if sec and sec != section and sec not in ("功能",):
            section = sec
            body.append(f"\n## {section}\n")
        if feature == "功能" or not (feature or any(v for _, v in fields)):
            continue                     # 后台段的第二行表头、空行
        title = feature.splitlines()[0][:40] if feature else "（无标题）"
        index.append(f"| {r} | {section} | {title.replace('|', '/')} |\n")
        body.append(f"\n### Row {r} · {title}\n")
        if feature and (len(feature) > 40 or "\n" in feature):
            body.append(f"\n**功能**  \n{_hard_breaks(feature)}\n")
        for label, value in fields:
            if value:
                body.append(f"\n**{label}**  \n{_hard_breaks(value)}\n")
    out.append("| Row | 板块 | 功能 |\n|---|---|---|\n")
    out.extend(index)
    out.extend(body)
    return "".join(out)


def convert_pdf(root: Path) -> str:
    from pypdf import PdfReader

    reader = PdfReader(str(root / PDF))
    out = [HEADER, "# 原型（《志愿平台设想【第十版】.pdf》）\n\n",
           f"原件：`{PDF}`，共 {len(reader.pages)} 页。**标题里的页码就是 PDF 页码**——材料里写的「原型 P83」即本页的「P83」。\n"
           "这是从版式里抽出来的文字：同一屏的多个状态会挤在一起、左右两栏会交错，配图与箭头都没有；"
           "要确认布局或图里的标注，看 `需求/原型/页面/` 里同一页的渲染图（`P<页码>.jpg`，如 `P083.jpg` 即本页 P83）；"
           "图标与内嵌配图在同目录 `图标/`，出现位置见 `需求/原型/图标清单.md`。手机号已打码。\n\n"
           "按页查[界面字体与字号](原型字体.md)，按文字和位置筛选[界面字体明细](原型字体明细.csv)。\n"]
    for i, page in enumerate(reader.pages, 1):
        text = mask((page.extract_text() or "").strip())
        text = re.sub(r"[ \t]+\n", "\n", text)
        text = re.sub(r"\n{3,}", "\n\n", text)
        out.append(f"\n## P{i}\n\n```text\n{text or '（这一页抽不出文字，多半是整页图片）'}\n```\n")
    return "".join(out)


def _screens(page):
    """第十版界面边界（pt），从左到右。单独标出矢量画框、拼接截图及章节页。"""
    n = page.number + 1
    if n in (66, 76):
        return []
    if n in (4, 5, 6, 7):
        return [(196, 32, 489, 619)]
    if n == 44:
        return [(198, 29, 489, 608)]
    if n == 14:
        return [(258, 0, 558, 596), (568, 10, 887, 597)]
    if n == 15:
        return [(244, 33, 542, 607), (596, 33, 887, 612)]

    # 标准界面以约 290 pt 宽的背景图定位。部分底栏按钮画在背景下方，最远为 P048。
    screens = []
    for image in page.get_image_info():
        left, top, right, bottom = image["bbox"]
        if 285 < right - left < 295 and bottom - top > 480:
            screens.append((left, top, right, min(bottom + 40, page.rect.height)))
    if not 1 <= len(screens) <= 2:
        raise ValueError(f"P{n:03d} 界面数量异常，请核对原图和界面边界")
    return sorted(screens)


def _font_spans(page):
    """去掉行首尾空白，坐标取实际文字。先对整行打码，避免换字体把号码截断。"""
    screens = _screens(page)
    for block in page.get_text("rawdict", flags=0)["blocks"]:
        for line in block["lines"]:
            spans = line["spans"]
            original = "".join(c["c"] for s in spans for c in s["chars"])
            safe = re.sub(r"\d{7,}", lambda m: "*" * len(m[0]), mask(original))
            start = 0
            for span in spans:
                chars = span["chars"]
                part = safe[start:start + len(chars)]
                start += len(chars)
                part = part.replace("\u200c", " ")
                if not part.strip():
                    continue
                chars = chars[len(part) - len(part.lstrip()):len(part.rstrip())]
                boxes = [c["bbox"] for c in chars]
                rect = tuple(fn(b[i] for b in boxes) for i, fn in enumerate((min, min, max, max)))
                x, y = (rect[0] + rect[2]) / 2, (rect[1] + rect[3]) / 2
                for i, (left, top, right, bottom) in enumerate(screens):
                    if left <= x <= right and top <= y <= bottom:
                        screen = "单屏" if len(screens) == 1 else ("左屏", "右屏")[i]
                        yield screen, span["font"], round(span["size"], 2), part.strip(), rect
                        break


def _examples(texts):
    examples = []
    for text in dict.fromkeys(texts):
        sample = " ".join(text.split())
        if len(sample) > 20:
            sample = sample[:20] + "…"
        if sample not in examples:
            examples.append(sample.replace("|", "｜").replace("*", "＊").replace("<", "&lt;"))
        if len(examples) == 6 or sum(map(len, examples)) >= 50:
            break
    return "、".join(examples)


def convert_fonts(root: Path, out_dir: Path) -> None:
    import pymupdf

    sizes, pages, resources = defaultdict(set), defaultdict(set), defaultdict(set)
    counts = Counter()
    rows, sections = [], []
    with pymupdf.open(root / PDF) as doc:
        for page in doc:
            label = f"P{page.number + 1:03d}"
            for _, _, _, name, key, *_ in page.get_fonts():
                resources[re.sub(r"^[A-Z]{6}\+", "", name)].add(key)
            groups = defaultdict(list)
            for screen, font, size, text, rect in _font_spans(page):
                sizes[font].add(size)
                pages[font].add(label)
                counts[font] += 1
                groups[font, size].append(text)
                # 防止表格程序把原型示例当成公式执行。
                cell = "'" + text if text.startswith(("=", "+", "-", "@")) else text
                rows.append((label, screen, font, f"{size:.2f}", cell, *(f"{x:.2f}" for x in rect)))
            sections.append(f"\n## {label}\n\n[查看原图](原型/页面/{label}.jpg) · "
                            f"[文字稿](原型.md#p{page.number + 1})\n\n")
            if not groups:
                sections.append("章节分隔页，无界面文字。\n" if page.number + 1 in (66, 76)
                                else "本页没有可提取的界面文字。\n")
                continue
            sections.append("| 字体 | 字号（pt） | 片段数 | 文字示例 |\n|---|---:|---:|---|\n")
            for (font, size), texts in sorted(groups.items(), key=lambda pair: (-pair[0][1], pair[0][0])):
                sections.append(f"| {font} | {size:.2f} | {len(texts)} | {_examples(texts)} |\n")
        total = len(doc)

    summary = [HEADER, "# 原型界面字体与字号\n\n",
               f"《{Path(PDF).name}》共 {total} 页，其中 {len(set().union(*pages.values()))} 页有可提取的界面文字。"
               f"共 {len(sizes)} 种字体、{len(set().union(*sizes.values()))} 种字号、{len(rows)} 个文字片段。\n\n",
               "按 PDF 页码搜索 P001 等标题。每行对应本页一种字体与字号组合，最多列 6 个示例。"
               "按文字片段中心点归入对应界面，含底部导航、操作按钮和弹层下的原界面文字。排除界面外的标题、旁注和章节说明。"
               "截图像素和转曲文字无法直接读取字体，不作推测。\n\n",
               "[下载逐片段明细（CSV）](原型字体明细.csv)可按页码、左右屏或文字筛选。"
               "坐标以 PDF 页左上角为原点，向右、向下为正，单位均为 pt。"
               "字号保留两位小数，未换算为小程序 rpx。片段按文字层的行内样式拆分，空白不计，重复出现分别计数。"
               "示例与明细已对号码打码。\n\n",
               "## 字体索引\n\n"
               "字体取 PDF 名称，去掉嵌入子集的随机前缀。资源名用于回查原件。纯数字字体名也按原件保留。\n\n"
               "| 字体 | 资源名 | 出现页数 | 片段数 | 字号（pt） |\n|---|---|---:|---:|---|\n"]
    for font in sorted(sizes, key=lambda f: (-len(pages[f]), f)):
        points = "、".join(f"{n:.2f}" for n in sorted(sizes[font]))
        keys = "、".join(sorted(resources[font])) or "—"
        summary.append(f"| {font} | {keys} | {len(pages[font])} | {counts[font]} | {points} |\n")
    summary.append("\n## 页码导航\n\n")
    for start in range(1, total + 1, 10):
        summary.append(" · ".join(f"[P{i:03d}](#p{i:03d})" for i in range(start, min(start + 10, total + 1))) + "\n\n")
    (out_dir / "原型字体.md").write_text("".join(summary + sections), encoding="utf-8")
    with (out_dir / "原型字体明细.csv").open("w", newline="", encoding="utf-8-sig") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(("页码", "界面", "字体", "字号(pt)", "文字", "左(pt)", "上(pt)", "右(pt)", "下(pt)"))
        writer.writerows(rows)


def main() -> int:
    root = Path(".").resolve()
    if not (root / XLSX).exists():
        print(f"找不到 {XLSX}——请在文档仓库根目录运行", file=sys.stderr)
        return 2
    out_dir = root / OUT
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "需求表.md").write_text(convert_xlsx(root), encoding="utf-8")
    (out_dir / "原型.md").write_text(convert_pdf(root), encoding="utf-8")
    convert_fonts(root, out_dir)
    print(f"写了 {OUT} 下的需求表.md、原型.md、原型字体.md、原型字体明细.csv")
    return 0


if __name__ == "__main__":
    sys.exit(main())
