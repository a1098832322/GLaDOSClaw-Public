---
name: threejs-workflow
description: 用 Three.js JavaScript 脚本完成可复现的三维建模，并调用包内网格检查和多角度预览脚本。创建、修改、检查或导出三维模型时使用。
---

# Three.js 可复现工作流

## 执行约定

- Node.js 缺失时先说明需要安装 Node.js 22 LTS 并加入 PATH，不伪称已执行。
- 在用户任务项目目录写入 package.json，经用户批准后执行 `npm install --save-exact three@0.160.1`；预览及纹理解码另需 `npm install --save-exact @napi-rs/canvas@0.1.80 gl@8.1.6`。不得全局安装，不得写入内置包目录，不自动下载安装。固定 r160 是因为新版 Three 与 gl 的 WebGL1 后端不兼容；本环境用 Node.js 22.21.1 验证。
- 建模脚本从任务项目目录运行，用 `createRequire(path.join(工作空间, 'package.json'))` 解析项目依赖。包内辅助脚本可直接以绝对路径调用，并显式传 `--workspace`；不要假设项目根目录或全局目录存在 three。
- 把建模步骤写入工作空间内的 `.mjs` 脚本，以 `node <script> <args>` 执行；输入原件不覆盖，输出另存。
- 所有输入和输出必须位于真实解析后的工作空间内。不要信任未解析路径的字符串前缀。

## 建模顺序

1. 记录用途、单位、尺寸、参考、面数预算和导出格式。未明确的关键参数先询问或写出假设。
2. 使用 BufferGeometry、ExtrudeGeometry、LatheGeometry 等建立低成本 blockout，先验证轮廓与比例，再细化材质和组合。
3. 确认顶点索引、法线、对象尺度和坐标约定；不要通过隐藏对象掩盖问题。需要导入现有模型时使用对应 loaders。
4. 网格检查：

```bash
node <包目录>/scripts/mesh_check.mjs --workspace <绝对工作空间> --input <模型文件> --max-faces 300000
```

报告字段与限制见 references/mesh-quality.md。缺少 three 时必须报告失败，不得把路径自检冒充网格通过。

5. 多角度预览：

```bash
node <包目录>/scripts/render_preview.mjs --workspace <绝对工作空间> --input <模型文件> --output-dir previews --angles 30,150,270 --width 1024 --height 1024
```

`--angles` 是至少三个互不相同的英文逗号分隔方位角；可选 `--elevation -85..85` 和 `--width/--height 64..4096`，默认 1024 正方形。输出只能是工作空间内的 PNG 文件，失败返回 JSON 和退出码 2。
6. 用 view_image 逐张自评，记录问题和修改，再重复检查与预览至少两轮。最终导出后重新打开验证。

## 导出与后端限制

- GLB 用 GLTFExporter 的 binary 模式；STL 用 STLExporter。Three.js 没有官方 FBX 导出器，不能把改名或 JSON 当作 FBX；用户坚持 FBX 时明确说明未支持并提供 GLB/STL 替代。
- 预览使用 gl 创建无头 WebGL1 上下文，传给 Three.js WebGLRenderer；@napi-rs/canvas 用于纹理解码及像素编码 PNG。已实测 STL、内嵌 PNG 纹理 GLB 及工作空间内外链 buffer/PNG 的 glTF；glTF 外链 `.bin`/纹理必须在同一工作空间，内嵌 buffer 请转换为 GLB，远程 URL 一律拒绝。FBX 仅提供受限导入，含特殊纹理/材质时必须实测；Three.js 不支持其导出。
- STL 无材质时使用默认实体材质，并在焊接后计算平滑法线；这只是预览约定，不代表原 STL 自带材质。OBJ 的 `.mtl` 不在辅助加载器范围内。
- 渲染后必须读回像素并编码 PNG，确认图片非空且不是纯色，再用 view_image 判断几何、材质是否可辨，不把“非纯色”当作视觉验收通过。

## 安全与验收

- 两个辅助脚本的路径检查失败、模型为空、渲染失败或图片缺失都必须报告失败。
- mesh_check 是只读启发式检查，不替代打印壁厚/悬垂检查，也不替代多角度视觉验收。
- 交付模型、Three.js 脚本、依赖版本、检查报告、预览路径、面数和未覆盖限制。
