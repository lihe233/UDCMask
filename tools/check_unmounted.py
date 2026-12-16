#!/usr/bin/env python3
"""检查「构造了控件却没挂到视图树上」——也就是卡片凭空消失的那类 bug。

背景：这个项目里已经发生过两次同一类事故，症状都是"某个功能整块不见了"：
  · 1.19.0  删掉 col.addFull(compareCard(...))，18 档底色 + ΔE 读数整张卡消失
  · 1.19.23 漏掉 col.addFull(colorCard, 12f)，校色页只剩底色色块，
            α 滑条 / R/G/B / 色值 / 记录按钮全部不见

原理：在 app/src/main/java/.../ui 下收集所有 `val X = SomeView(` 的声明，
然后看 X 有没有以下任一"出口"：
  addFull / addView / .add / addAll / setContentView / setView / scrollWrap
  return X
  listOf(X, ...) 且同一段代码里有 addFull/addView（循环挂载，如四条滑杆）
没有出口的，就是孤儿。

用法：python tools/check_unmounted.py      # 无输出 = 通过
"""
import os
import re
import sys

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                    "..", "app", "src", "main", "java", "com", "udcmask", "app", "ui")

VIEW_TYPES = (
    "Card|LinearLayout|FrameLayout|RelativeLayout|ScrollView|FineRow|ParamRow|"
    "MiniSlider|Segmented|EdgePanel|DiamondPad|DualCurveChartView|TextView|"
    "ImageView|Switch|ImageButton|Space"
)
DECL = re.compile(r"val\s+(\w+)\s*(?::\s*[\w.]+)?\s*=\s*(" + VIEW_TYPES + r")\s*\(")

# 挂载出口：函数名后第一个参数就是该变量（允许换行，addView 常写成多行）
MOUNT_CALL = re.compile(
    r"(?:addFull|addView|addAll|setContentView|setView|scrollWrap)\s*\(\s*(\w+)", re.S
)
ADD_CALL = re.compile(r"\.add\s*\(\s*(\w+)")
RETURN = re.compile(r"return\s+(\w+)\s*$")
LOOP_MOUNT = re.compile(r"(?:listOf|arrayOf|mutableListOf)\(")


def scan(path):
    src = open(path, encoding="utf-8").read()
    lines = src.split("\n")

    outlets = set()
    for m in MOUNT_CALL.finditer(src):
        outlets.add(m.group(1))
    for m in ADD_CALL.finditer(src):
        outlets.add(m.group(1))
    for line in lines:
        m = RETURN.search(line.strip())
        if m:
            outlets.add(m.group(1))

    problems = []
    # 循环挂载：变量出现在 listOf(...) / arrayOf(...) 里（多行也算）
    loop_groups = []
    for m in re.finditer(r"(?:listOf|arrayOf|mutableListOf)\(", src):
        end = src.find(")", m.end())
        if end > 0:
            loop_groups.append(src[m.end():end])
    loop_text = "\n".join(loop_groups)

    for i, line in enumerate(lines, 1):
        for m in DECL.finditer(line):
            name, typ = m.group(1), m.group(2)
            if name in outlets:
                continue
            if re.search(r"\b" + name + r"\b", loop_text):
                continue
            problems.append((os.path.basename(path), i, name, typ))
    return problems


def main():
    if not os.path.isdir(ROOT):
        print("找不到源码目录: " + ROOT)
        return 2
    all_problems = []
    for fn in sorted(os.listdir(ROOT)):
        if fn.endswith(".kt"):
            all_problems += scan(os.path.join(ROOT, fn))
    for fn, line, name, typ in all_problems:
        print("%s:%d  %s = %s  —— 构造后没有 add/return，页面上会凭空消失" %
              (fn, line, name, typ))
    if all_problems:
        print("\n共 %d 处未挂载。" % len(all_problems))
        return 1
    print("OK：所有构造出来的控件都有挂载出口。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
