# modeling-3d 包蓝图

人工维护的唯一源头。产物（pack.json、PACK.md、skills、scripts、references、evals）依据本蓝图生成；重建时保留 `<!-- pack:keep -->` 人工修订块。

## 领域范围

- 目标场景：用 Three.js 的 JavaScript 脚本创建或修改可复现的三维模型，服务交互展示、游戏资产和 3D 打印；检查网格并输出多角度预览。
- 典型输入：尺寸与用途、参考图、现有 OBJ/STL/glTF/FBX 文件、面数预算和导出格式。
- 不在范围内：二维修图、纯视频剪辑、仅询问建模概念、不交付模型的泛化讨论；打印机硬件故障也不属于本包。

## 必须复用的工具与技能

- 工具：exec、write_file、read_file、view_image、generate_image。参考概念图只有在现有生图确认流程允许时才生成。
- 包内技能：threejs-workflow，指导可复现建模、检查和预览的调用顺序。
- 脚本：scripts/mesh_check.mjs 只读检查网格；scripts/render_preview.mjs 用 Three.js 无头渲染至少三个角度。两者均通过 Node.js 执行，并限制在工作空间内。

## 外部依赖

- Node.js 22 LTS（可执行名 node，已验证 22.21.1）为硬依赖；包使用 Three.js ESM，不调用 Blender、bpy 或 Python。
- 用户在任务项目目录经批准后安装 three@0.160.1；无头预览另需 @napi-rs/canvas@0.1.80 和 gl@8.1.6，全部固定版本。不得全局安装或写入内置包资源目录；包脚本通过 createRequire 从指定工作空间解析依赖。r160 与 gl 的 WebGL1 后端已验证，不升级 Three。
- 无头预览使用 gl 提供 WebGL，@napi-rs/canvas 用于纹理解码及像素读回后的 PNG 编码；不可用时明确报告缺少图形后端，不用文字描述冒充预览。
- 辅助加载器已验证 STL、内嵌 PNG 纹理 GLB，以及工作空间内外链 buffer/PNG 的 glTF；glTF 外链资源必须在工作空间，内嵌 buffer 需先转 GLB，不读取远程资源。FBX 仅受限导入且无官方导出器，必须说明并提供 GLB/STL 替代。
- 缺少依赖时先报告安装建议，不自动下载或执行安装。辅助脚本不访问网络。

## 质量标准要点

- 先明确尺寸、用途、参考与交付格式；从基础几何到倒角、组合、材质、检查、预览、自评和导出。
- 所有建模操作保存成工作空间内可复现的 JavaScript 脚本，使用 Node.js 执行。
- 检查非流形、法线、三角面数预算和尺寸；导入模型已三角化，不宣称能逐项识别原始 n-gon。打印用途另外核查壁厚、悬垂和水密性。
- 至少三个角度预览并用 view_image 对照参考自评，至少两轮有依据的迭代；不修改用户原件。

## 触发词种子

- zh：3D 建模、三维建模、建个模型、三维模型、网格检查、拓扑、渲染模型、可打印模型、Three.js 建模。
- en：three.js、mesh modeling、3d model、stl model、render this model。
- patterns：stl、obj、fbx、gltf、glb 文件扩展名，建模和网格动作组合。
- negative：打印机硬件故障、二维海报、纯视频、编程教学。

## 评测用例种子

- 正例：按尺寸用 Three.js 建可打印零件；给角色模型添加材质并导出 glTF；检查现有 STL 并渲染多角度预览。
- 反例：修 3D 打印机；画二维海报；用 CSS 写 3D 翻牌动画。
