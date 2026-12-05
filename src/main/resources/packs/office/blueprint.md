# office 包蓝图

人工维护的唯一源头。产物由生成器依据本蓝图产出，重建时保留 `<!-- pack:keep -->` 人工修订。

## 领域范围

- 目标用户场景：生成/编辑 Word、Excel、PPT、PDF 文档；表格整理与报表；文档格式转换与合并拆分；排版检查。
- 典型输入：原始数据、模板文件、格式要求。
- 不在范围内：成文写作（归 writing）、3D/图像/视频生成、纯代码任务。

## 必须复用的工具与技能

- 工具：read_file、write_file、exec、view_image。
- 全局技能：docx/xlsx/pptx/pdf 若已安装则优先复用；未安装按现有工具及脚本完成。requires.skills 留空，不声明不存在的技能。
- 包内技能：rendering-check——用 LibreOffice 做 PDF 渲染预览与视觉检查。

## 外部依赖

- python3（文档处理脚本）；LibreOffice（可选，用于渲染预览），缺失时报告安装方式不空转。

## 质量标准要点

- 不覆盖原件，另存新文件；公式保留公式。
- 关键单元格生成后重新打开核对；版式经 PDF/截图目检。

## 触发词种子

- zh：做 PPT、改 Word、合并 PDF、Excel、报表、排版、汇总到表格。
- en：spreadsheet、convert to pdf、vlookup。
- patterns：.docx/.xlsx/.pptx/.pdf/.csv 文件名、"动作+格式"组合。
- negative：写作、3D、视频、代码类请求。

## 评测用例种子

- 正例：把月度数据做成 Excel 报表带公式；合并多个 PDF；调整 PPT 排版。
- 反例：写一篇公众号文章；渲染 3D 模型；修代码。
