#!/usr/bin/env python3
"""Render a system design write-up into the repo's standard files.

For each design folder given (e.g. system-design/rate-limiter):

1. If README.md still has ```mermaid blocks under "### Step N" headings, each block
   is moved to diagrams/step-N.mmd and replaced by ![...](diagrams/step-N.png).
   The header gets the "PDF: [...]" line and Part 2 gets the colour legend.
2. Every diagrams/step-N.mmd is drawn as diagrams/step-N.png with Graphviz,
   in the whiteboard style: blue = our services, white = external,
   ellipse = storage, orange outline / orange arrow = new or changed in that step.
3. README.md is laid out as <folder-name>.pdf (landscape letter, ReportLab):
   Part 1 flows on one column, then each step gets a diagram page followed by
   its deep-dive card in two columns.

Diagram source (.mmd) uses a small Mermaid subset:
  flowchart LR
  A[Title: detail] -- "edge label" --> B[(Storage: detail)]
  classDef new stroke:#f60,stroke-width:3px
  classDef ext fill:#fff
  class B new
  class A ext
Text before the first ": " in a label becomes the bold title, the rest the subtitle.
If a diagram has no "class ... ext" line, nodes whose title looks like a user, client
or outside party are drawn white.

Needs: python3, graphviz (`dot`), reportlab, Pillow, DejaVu fonts, Inter font.
Usage: python3 tools/render_design.py system-design/<name> [more folders...]
"""
import html
import os
import re
import subprocess
import sys
import tempfile
import textwrap

from PIL import Image as PILImage
from reportlab.lib import colors
from reportlab.lib.enums import TA_RIGHT
from reportlab.lib.pagesizes import landscape, letter
from reportlab.lib.styles import ParagraphStyle
from reportlab.lib.units import inch
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab.platypus import (BaseDocTemplate, Frame, Image, KeepTogether, NextPageTemplate,
                                PageBreak, PageTemplate, Paragraph, Preformatted, Spacer)
from reportlab.platypus.flowables import Flowable

LEGEND = ("Each step redraws the whole diagram. Blue = our services, white = external, "
          "circle = storage, orange outline or orange arrow = new or changed in that step.")

# ---------------------------------------------------------------- colours
BLUE_FILL = "#dce8f8"
BLUE_LINE = "#4a7bd0"
EXT_LINE = "#8c8c8c"
ORANGE = "#c8623a"
EDGE = "#5b6577"
TEXT = "#1f2937"

EXTERNAL_WORDS = re.compile(
    r"^(users?|clients?|customers?|apps?\b|web and mobile|mobile|browser|developers?|admins?|"
    r"operators?|ops\b|researchers?|labelers?|reviewers?|analysts?|lawyers?|players?|riders?|"
    r"drivers?|couriers?|homeowners?|devices?|sellers?|partners?|carriers?|banks?|"
    r"third[- ]party|external|providers?|payment (provider|processor|service)|processor|"
    r"stripe|github|slack|email provider|apns|fcm|sms|idp|identity provider|cdn|"
    r"source apps?|saas|vendor|tenants?'? (apis?|systems?)|customer'?s? |editors?|viewers?|"
    r"sources?\b|publishers?|sensors?|vehicles?|ground sites?|grid operators?|"
    r"hotel|channel manager|ota|model providers?|llm providers?|task code)",
    re.I)


# ---------------------------------------------------------------- mermaid parsing
def _mask(line):
    """Return the line with [...] and "..." contents masked, so edge arrows inside labels are ignored."""
    out, depth, inq = [], 0, False
    for ch in line:
        if inq:
            out.append("\x00" if ch != '"' else ch)
            if ch == '"':
                inq = False
            continue
        if depth:
            out.append("\x00" if ch not in "[]" else ch)
            if ch == "[":
                depth += 1
            elif ch == "]":
                depth -= 1
            continue
        if ch == '"':
            inq = True
        elif ch == "[":
            depth = 1
        out.append(ch)
    return "".join(out)


EDGE_RE = re.compile(
    r'(-\.\s*"[^"]*"\s*\.->|-\.\s+[^.]*?\s+\.->|<--\s*"[^"]*"\s*-->|--\s*"[^"]*"\s*-->|-->\s*\|[^|]*\||--\s+[^-"\s][^>]*?\s+-->|<-->|-\.->|==>|-->|---)')
NODE_RE = re.compile(r'^\s*([A-Za-z0-9_]+)\s*(\[\((.*)\)\]|\[(.*)\])?\s*(:::\s*(\w+))?\s*$')


def parse_mermaid(src):
    nodes, order, edges, classes = {}, [], [], {}
    marked = set()

    def node(tok):
        m = NODE_RE.match(tok)
        if not m:
            raise ValueError("cannot parse node: %r" % tok)
        nid = m.group(1)
        if nid not in nodes:
            nodes[nid] = {"label": nid, "storage": False}
            order.append(nid)
        if m.group(2):
            lab = m.group(3) if m.group(3) is not None else m.group(4)
            nodes[nid]["storage"] = m.group(3) is not None
            lab = lab.strip()
            if len(lab) >= 2 and lab[0] == '"' and lab[-1] == '"':
                lab = lab[1:-1]
            nodes[nid]["label"] = lab
        if m.group(6):
            classes.setdefault(nid, set()).add(m.group(6))
        return nid

    for raw in src.splitlines():
        line = raw.strip()
        if not line or line.startswith("%%") or line.startswith("flowchart") or line.startswith("graph"):
            continue
        if line.startswith("classDef"):
            continue
        if line.startswith("linkStyle "):  # linkStyle 1,2 stroke:#f60 -> mark those edges changed
            _, ids, _style = (line.split(None, 2) + [""])[:3]
            for i in ids.split(","):
                if i.strip().isdigit():
                    marked.add(int(i))
            continue
        if line.startswith("class "):
            _, ids, cls = line.split(None, 2)
            for i in ids.split(","):
                classes.setdefault(i.strip(), set()).add(cls.strip().rstrip(";"))
            continue
        masked = _mask(line)
        parts, pos = [], 0
        for m in EDGE_RE.finditer(masked):
            parts.append(line[pos:m.start()])
            parts.append(line[m.start():m.end()])
            pos = m.end()
        parts.append(line[pos:])
        prev = node(parts[0])
        for i in range(1, len(parts), 2):
            op, tok = parts[i], parts[i + 1]
            cur = node(tok)
            label, both = "", False
            mq = re.search(r'"([^"]*)"', op)
            mp = re.search(r"\|([^|]*)\|", op)
            mu = re.match(r"--\s+(.*?)\s+-->", op) or re.match(r"-\.\s+(.*?)\s+\.->", op)
            if mq:
                label = mq.group(1)
            elif mp:
                label = mp.group(1)
            elif mu:
                label = mu.group(1)
            if op.startswith("<"):
                both = True
            edges.append({"a": prev, "b": cur, "label": label.strip(), "both": both,
                          "dashed": op.startswith("-."), "plain": op == "---"})
            prev = cur
    for i in marked:
        if i < len(edges):
            edges[i]["marked"] = True
    return nodes, order, edges, classes


# ---------------------------------------------------------------- drawing
def _split_label(lab):
    lab = lab.replace("<br>", "\n").replace("<br/>", "\n").replace("\\n", "\n")
    if "\n" in lab:
        title, detail = lab.split("\n", 1)
    elif ": " in lab:
        title, detail = lab.split(": ", 1)
    else:
        title, detail = lab, ""
    return title.strip(), detail.replace("\n", " ").strip()


def _wrap(s, width):
    return textwrap.wrap(s, width=width, break_long_words=False) or [""]


def _html(s):
    return html.escape(s, quote=True)


def is_external(nid, info, cls, explicit=False):
    if "ext" in cls:
        return True
    if explicit:  # the diagram lists its external nodes itself
        return False
    if "ours" in cls:
        return False
    title, _ = _split_label(info["label"])
    return bool(EXTERNAL_WORDS.match(title)) and not info["storage"]


def to_dot(nodes, order, edges, classes, prev_edges):
    out = ['digraph G {',
           '  graph [rankdir=TB, bgcolor="white", pad="0.45", nodesep="0.7", ranksep="0.75", '
           'splines=spline, outputorder=edgesfirst];',
           '  node [fontname="Inter", fontsize=13, fontcolor="%s", margin="0.25,0.18"];' % TEXT,
           '  edge [fontname="Inter", fontsize=10.5, color="%s", fontcolor="%s", penwidth=1.6, '
           'arrowsize=0.7];' % (EDGE, EDGE)]
    explicit = any("ext" in v for v in classes.values())
    for nid in order:
        info = nodes[nid]
        cls = classes.get(nid, set())
        new = "new" in cls
        ext = is_external(nid, info, cls, explicit)
        title, detail = _split_label(info["label"])
        rows = ["<B>%s</B>" % "<BR/>".join(_html(x) for x in _wrap(title, 26))]
        if detail:
            rows.append('<FONT POINT-SIZE="11.5">%s</FONT>' %
                        "<BR/>".join(_html(x) for x in _wrap(detail, 32)))
        label = "<" + "<BR/>".join(rows) + ">"
        line = ORANGE if new else (EXT_LINE if ext else BLUE_LINE)
        fill = "white" if ext else BLUE_FILL
        pen = 3.2 if new else 1.6
        if info["storage"]:
            shape = 'shape=ellipse, width="2.9", height="1.25"'
        else:
            shape = 'shape=box, style="rounded,filled", width="2.9", height="1.05"'
        style = '' if not info["storage"] else ', style="filled"'
        out.append('  %s [label=%s, %s%s, fillcolor="%s", color="%s", penwidth=%s];'
                   % (nid, label, shape, style, fill, line, pen))
    for e in edges:
        key = (e["a"], e["b"])
        new = prev_edges is not None and key not in prev_edges and (
            "new" in classes.get(e["a"], set()) or "new" in classes.get(e["b"], set()))
        new = new or e.get("marked", False)
        attrs = []
        if e["label"]:
            attrs.append('label=< %s >' % "<BR/>".join(_html(x) for x in _wrap(e["label"], 30)))
        if new:
            attrs += ['color="%s"' % ORANGE, 'fontcolor="%s"' % ORANGE, 'penwidth=2.2']
        if e["both"]:
            attrs.append("dir=both")
        if e["dashed"]:
            attrs.append("style=dashed")
        if e["plain"]:
            attrs.append("arrowhead=none")
        if e["a"] == e["b"]:
            attrs.append("headport=e, tailport=e")
        out.append('  %s -> %s [%s];' % (e["a"], e["b"], ", ".join(attrs)))
    out.append("}")
    return "\n".join(out)


def render_png(mmd_path, png_path, prev_edges):
    nodes, order, edges, classes = parse_mermaid(open(mmd_path, encoding="utf-8").read())
    dot = to_dot(nodes, order, edges, classes, prev_edges)
    subprocess.run(["dot", "-Tpng", "-Gdpi=110", "-o", png_path], input=dot.encode("utf-8"),
                   check=True)
    return {(e["a"], e["b"]) for e in edges}


# ---------------------------------------------------------------- README conversion
STEP_RE = re.compile(r"^### Step (\d+) · (.*)$")


def convert_readme(folder):
    path = os.path.join(folder, "README.md")
    text = open(path, encoding="utf-8").read()
    name = os.path.basename(os.path.normpath(folder))
    ddir = os.path.join(folder, "diagrams")
    lines = text.split("\n")
    out, i, step, step_title, changed = [], 0, None, None, False
    while i < len(lines):
        ln = lines[i]
        m = STEP_RE.match(ln)
        if m:
            step, step_title = int(m.group(1)), ln[4:]
        if ln.strip() == "```mermaid" and step is not None:
            j = i + 1
            body = []
            while lines[j].strip() != "```":
                body.append(lines[j])
                j += 1
            os.makedirs(ddir, exist_ok=True)
            with open(os.path.join(ddir, "step-%d.mmd" % step), "w", encoding="utf-8") as f:
                f.write("\n".join(b[2:] if b.startswith("  ") else b for b in body).strip() + "\n")
            out.append("![%s](diagrams/step-%d.png)" % (step_title, step))
            i = j + 1
            changed = True
            continue
        out.append(ln)
        i += 1
    text = "\n".join(out)
    # header: drop the "Diagrams are Mermaid..." sentence(s), keep the related-designs links
    text = re.sub(r"Diagrams are Mermaid[^.]*\.\s*(Orange = new or changed in that step\.\s*)?", "", text)
    text = re.sub(r"\n\n\n+", "\n\n", text)
    pdf_line = "PDF: [%s.pdf](%s.pdf)" % (name, name)
    if pdf_line not in text and "Whiteboard (Claude artifact)" not in text:
        text = re.sub(r"(\*\*Company tags:\*\*[^\n]*\n)", r"\1\n" + pdf_line + "\n", text, count=1)
    if LEGEND not in text and "Each step redraws the whole diagram" not in text:
        text = text.replace("## Part 2 · Design, step by step\n",
                            "## Part 2 · Design, step by step\n\n" + LEGEND + "\n", 1)
    text = re.sub(r"\n\n\n+", "\n\n", text)
    if changed or text != open(path, encoding="utf-8").read():
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
    return text


# ---------------------------------------------------------------- PDF
def _fonts():
    base = "/usr/share/fonts/truetype/dejavu/"
    pdfmetrics.registerFont(TTFont("DV", base + "DejaVuSans.ttf"))
    pdfmetrics.registerFont(TTFont("DVB", base + "DejaVuSans-Bold.ttf"))
    pdfmetrics.registerFont(TTFont("DVM", base + "DejaVuSansMono.ttf"))
    from reportlab.lib.fonts import addMapping
    addMapping("DV", 0, 0, "DV")
    addMapping("DV", 1, 0, "DVB")
    addMapping("DV", 0, 1, "DV")
    addMapping("DV", 1, 1, "DVB")


HEAD_BLUE = colors.HexColor("#2b4a7a")
S = {}


def _styles():
    S["title"] = ParagraphStyle("title", fontName="DVB", fontSize=20, leading=25,
                                textColor=colors.HexColor(TEXT), spaceAfter=6)
    S["h2"] = ParagraphStyle("h2", fontName="DVB", fontSize=14.5, leading=19,
                             textColor=colors.HexColor(TEXT), spaceBefore=10, spaceAfter=6)
    S["h3"] = ParagraphStyle("h3", fontName="DVB", fontSize=11.5, leading=15, textColor=HEAD_BLUE,
                             spaceBefore=8, spaceAfter=3)
    S["step"] = ParagraphStyle("step", fontName="DVB", fontSize=14.5, leading=19,
                               textColor=colors.HexColor(TEXT), spaceAfter=10)
    S["h4"] = ParagraphStyle("h4", fontName="DVB", fontSize=13.5, leading=17,
                             textColor=colors.HexColor(TEXT), spaceAfter=6)
    S["h5"] = ParagraphStyle("h5", fontName="DVB", fontSize=8.5, leading=11,
                             textColor=colors.HexColor(TEXT), spaceBefore=3, spaceAfter=1)
    S["body"] = ParagraphStyle("body", fontName="DV", fontSize=8.5, leading=11.4,
                               textColor=colors.HexColor(TEXT), spaceAfter=2.5)
    S["link"] = ParagraphStyle("link", parent=S["body"], textColor=HEAD_BLUE, spaceAfter=8)
    S["quote"] = ParagraphStyle("quote", parent=S["body"], textColor=colors.HexColor("#4b5563"),
                                leftIndent=8, spaceAfter=6)
    S["bullet"] = ParagraphStyle("bullet", parent=S["body"], leftIndent=14, bulletIndent=4,
                                 spaceAfter=1.5)
    S["num"] = ParagraphStyle("num", parent=S["body"], leftIndent=16, bulletIndent=4, spaceAfter=1.5)
    S["code"] = ParagraphStyle("code", fontName="DVM", fontSize=6.6, leading=8.2,
                               textColor=colors.HexColor(TEXT), backColor=colors.HexColor("#f4f6f9"),
                               borderPadding=4, spaceBefore=3, spaceAfter=6)
    S["foot"] = ParagraphStyle("foot", fontName="DV", fontSize=6.5, textColor=colors.HexColor("#8a8f98"),
                               alignment=TA_RIGHT)


def _inline(s):
    s = s.replace("\\~", "~").replace("\\*", "*").replace("\\_", "_").replace("\\$", "$")
    s = html.escape(s, quote=False)
    s = re.sub(r"\[([^\]]+)\]\(([^)]+)\)", r"\1", s)
    s = re.sub(r"\*\*(.+?)\*\*", r"<b>\1</b>", s)
    s = re.sub(r"`([^`]+)`", r'<font name="DVM">\1</font>', s)
    return s


class Footer:
    def __init__(self, title):
        self.title = title

    def __call__(self, canv, doc):
        canv.saveState()
        canv.setFont("DV", 6.5)
        canv.setFillColor(colors.HexColor("#8a8f98"))
        w, _ = landscape(letter)
        canv.drawRightString(w - 0.5 * inch, 0.32 * inch,
                             "%s · page %d" % (self.title, doc.page))
        canv.restoreState()


def build_pdf(folder, text):
    name = os.path.basename(os.path.normpath(folder))
    pdf_path = os.path.join(folder, name + ".pdf")
    W, H = landscape(letter)
    m = 0.5 * inch
    title = re.search(r"^# (.*)$", text, re.M).group(1).strip()
    doc = BaseDocTemplate(pdf_path, pagesize=(W, H), leftMargin=m, rightMargin=m, topMargin=m,
                          bottomMargin=m, title=title, author="")
    fw = W - 2 * m
    fh = H - 2 * m - 0.1 * inch
    gap = 0.35 * inch
    single = Frame(m, m + 0.1 * inch, fw, fh, id="one", leftPadding=0, rightPadding=0,
                   topPadding=0, bottomPadding=0)
    col = (fw - gap) / 2
    left = Frame(m, m + 0.1 * inch, col, fh, id="L", leftPadding=0, rightPadding=0,
                 topPadding=0, bottomPadding=0)
    right = Frame(m + col + gap, m + 0.1 * inch, col, fh, id="R", leftPadding=0, rightPadding=0,
                  topPadding=0, bottomPadding=0)
    foot = Footer(title)
    doc.addPageTemplates([PageTemplate("single", [single], onPage=foot),
                          PageTemplate("twocol", [left, right], onPage=foot)])

    story = []
    lines = text.split("\n")
    i = 0
    in_steps = False
    para = []
    num_counter = [0]

    def flush():
        if para:
            story.append(Paragraph(_inline(" ".join(para)), S["body"]))
            para.clear()

    while i < len(lines):
        ln = lines[i]
        st = ln.strip()
        if st.startswith("```"):
            flush()
            j = i + 1
            code = []
            while not lines[j].strip().startswith("```"):
                code.append(lines[j])
                j += 1
            story.append(Preformatted("\n".join(code), S["code"], maxLineLength=82, newLineChars="  "))
            i = j + 1
            continue
        if not st:
            flush()
            num_counter[0] = 0
            i += 1
            continue
        if st.startswith("# "):
            flush()
            story.append(Paragraph(_inline(st[2:]), S["title"]))
        elif st.startswith("Whiteboard (Claude artifact):"):
            flush()
            url = re.search(r"https://\S+", st)
            if url:
                story.append(Paragraph("Live whiteboard: " + url.group(0), S["link"]))
        elif st.startswith("PDF: ["):
            pass
        elif st.startswith("> "):
            flush()
            story.append(Paragraph(_inline(st[2:]), S["quote"]))
        elif st.startswith("## "):
            flush()
            if in_steps:
                story += [NextPageTemplate("twocol"), PageBreak()]
            story.append(Paragraph(_inline(st[3:]), S["h2"]))
        elif STEP_RE.match(st):
            flush()
            in_steps = True
            story += [NextPageTemplate("single"), PageBreak(),
                      Paragraph(_inline(st[4:]), S["step"])]
        elif st.startswith("### Evals"):  # the evals section has no diagram: its own two-column page
            flush()
            story += [NextPageTemplate("twocol"), PageBreak(), Paragraph(_inline(st[4:]), S["h4"])]
        elif st.startswith("### "):
            flush()
            story.append(Paragraph(_inline(st[4:]), S["h3"]))
        elif st.startswith("#### "):
            flush()
            if in_steps:
                story += [NextPageTemplate("twocol"), PageBreak()]
            story.append(Paragraph(_inline(st[5:]), S["h4"]))
        elif re.match(r"!\[[^\]]*\]\(([^)]+)\)", st):
            flush()
            src = re.match(r"!\[[^\]]*\]\(([^)]+)\)", st).group(1)
            p = os.path.join(folder, src)
            iw, ih = PILImage.open(p).size
            maxw, maxh = fw, fh - 0.55 * inch
            sc = min(maxw / iw, maxh / ih, 0.62)
            story.append(Image(p, width=iw * sc, height=ih * sc))
        elif st.startswith("- "):
            flush()
            story.append(Paragraph(_inline(st[2:]), S["bullet"], bulletText="•"))
        elif re.match(r"^\d+\. ", st):
            flush()
            n, rest = st.split(". ", 1)
            story.append(Paragraph(_inline(rest), S["num"], bulletText=n + "."))
        elif re.match(r"^\*\*[^*]+\*\*$", st):
            flush()
            story.append(Paragraph(_inline(st[2:-2]), S["h5"]))
        else:
            para.append(st)
        i += 1
    flush()
    doc.build(story)
    return pdf_path


# ---------------------------------------------------------------- main
def process(folder):
    text = convert_readme(folder)
    ddir = os.path.join(folder, "diagrams")
    steps = sorted(int(m.group(1)) for f in (os.listdir(ddir) if os.path.isdir(ddir) else [])
                   for m in [re.match(r"step-(\d+)\.mmd$", f)] if m)
    prev = None
    for n in steps:
        prev = render_png(os.path.join(ddir, "step-%d.mmd" % n),
                          os.path.join(ddir, "step-%d.png" % n), prev)
    pdf = build_pdf(folder, text)
    print("%s: %d diagrams, %s" % (folder, len(steps), os.path.basename(pdf)))


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)
    _fonts()
    _styles()
    failed = []
    for d in sys.argv[1:]:
        try:
            process(d)
        except Exception as e:  # keep going, report at the end
            failed.append(d)
            print("FAILED %s: %s" % (d, e))
    if failed:
        sys.exit(1)
