---
name: rendering-check
description: 用 LibreOffice 把 Word/Excel/PPT 转成 PDF 并逐页导出图片，配合 view_image 做版式视觉检查（溢出、错位、缺字体）。当需要验证 office 文档最终呈现效果时使用。
---

# 文档渲染检查

## 何时使用

生成或修改 docx/xlsx/pptx 后，交付前需要确认"用户打开看到的样子"时使用。LibreOffice 未安装时先报告安装方式（macOS: `brew install --cask libreoffice`；Windows: 官网安装包；Linux: 包管理器安装 `libreoffice`），不要空转。

## 流程

1. 转 PDF（不改动原文件）：

```bash
soffice --headless --convert-to pdf --outdir <输出目录> <输入文件>
```

macOS 若 `soffice` 不在 PATH，可执行文件位于
`/Applications/LibreOffice.app/Contents/MacOS/soffice`。

2. PDF 转图片逐页检查（用系统可用工具，如 `pdftoppm`）：

```bash
pdftoppm -png -r 100 输出.pdf 页面前缀
```

3. 用 view_image 逐页查看，重点检查：
   - 文字溢出单元格/文本框/幻灯片边界。
   - 元素重叠、错位、截断。
   - 字体缺失（中文显示为方框或乱码）。
   - 表格跨页断行是否合理。
   - 页眉页脚页码是否正确。

4. 发现问题回到文档修改，再走一遍 1-3，直至通过。

## 注意

- 输出目录用工作空间内的临时目录，检查完可清理。
- LibreOffice 与 Microsoft Office 渲染存在细微差异，结论中注明"基于 LibreOffice 渲染"。
- xlsx 转换前确认打印区域设置，否则分页可能不符合预期。
