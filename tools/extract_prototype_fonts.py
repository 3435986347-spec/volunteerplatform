"""从第十版 PDF 界面生成小程序内嵌字形。依赖 PyMuPDF、fonttools[woff]。"""

import base64
import io
from collections import defaultdict
from pathlib import Path

from convert_requirements import PDF, _screens


def read_fonts(source):
    import pymupdf

    maps = defaultdict(dict)
    fonts = {}
    with pymupdf.open(source) as doc:
        for page in doc:
            boxes = _screens(page)
            for ref, _, _, name, *_ in page.get_fonts():
                fonts[name.split("+")[-1]] = ref
            for span in page.get_texttrace():
                if span["type"] != 0:
                    continue
                for code, glyph, _, (x, y, u, v) in span["chars"]:
                    if not chr(code).isprintable() or chr(code).isspace():
                        continue
                    if any(a <= (x+u)/2 <= b and c <= (y+v)/2 <= d for a, c, b, d in boxes):
                        cmap = maps[span["font"]]
                        if cmap.setdefault(code, glyph) != glyph:
                            raise ValueError(f"字形冲突 {span['font']} U+{code:04X}")
        return {k: (doc.extract_font(fonts[k])[3], v) for k, v in maps.items()}


def webfont(name, data, glyphs):
    from fontTools import subset
    from fontTools.fontBuilder import FontBuilder
    from fontTools.ttLib import TTFont

    # PDF 通过字形索引绘制，原子集没有可直接用于浏览器的 Unicode 映射。
    font = TTFont(io.BytesIO(data), recalcTimestamp=False)
    builder = FontBuilder(font=font)
    builder.setupCharacterMap({c: font.getGlyphName(g) for c, g in glyphs.items()})
    builder.setupNameTable(dict(familyName=name, styleName="Regular",
                                fullName=name, psName=name, version="Version 1.0"))
    asc, desc = font["hhea"].ascent, font["hhea"].descent
    builder.setupOS2(sTypoAscender=asc, sTypoDescender=desc, usWinAscent=asc, usWinDescent=-desc)
    builder.setupPost(keepGlyphNames=False)
    options = subset.Options()
    options.hinting = False
    subsetter = subset.Subsetter(options=options)
    subsetter.populate(unicodes=glyphs)
    subsetter.subset(font)
    font.flavor = "woff2"
    output = io.BytesIO()
    font.save(output)
    output.seek(0)
    result = TTFont(output)
    if set(result.getBestCmap()) != set(glyphs):
        raise ValueError(f"{name} 字形覆盖不完整")
    return base64.b64encode(output.getvalue()).decode("ascii")


def write_fonts(fonts, target):
    rules = ["/* 由 tools/extract_prototype_fonts.py 从第十版界面文字生成。 */\n"]
    for name, (data, glyphs) in sorted(fonts.items()):
        encoded = webfont(name, data, glyphs)
        rules.append(f'@font-face {{\n  font-family: "{name}";\n'
                     f'  src: url("data:font/woff2;base64,{encoded}") format("woff2");\n'
                     '  font-weight: normal;\n  font-style: normal;\n}\n')
        print(name, len(glyphs), len(encoded))
    target.write_text("".join(rules), encoding="utf-8")


if __name__ == "__main__":
    root = Path(__file__).resolve().parents[1]
    mini = root / "volunteerplatform-miniprogram"
    if not mini.is_dir():
        mini = root.parent / mini.name
    write_fonts(read_fonts(root / PDF), mini / "styles/prototype-fonts.wxss")
